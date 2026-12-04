package dev.somnia.skyblock;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.Bukkit;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.scheduler.BukkitTask;
import org.bukkit.entity.Player;
import org.web3j.abi.FunctionEncoder;
import org.web3j.abi.FunctionReturnDecoder;
import org.web3j.abi.TypeReference;
import org.web3j.abi.datatypes.Address;
import org.web3j.abi.datatypes.DynamicArray;
import org.web3j.abi.datatypes.Function;
import org.web3j.abi.datatypes.Type;
import org.web3j.abi.datatypes.Utf8String;
import org.web3j.abi.datatypes.generated.Uint16;
import org.web3j.abi.datatypes.generated.Uint256;
import org.web3j.abi.datatypes.generated.Uint32;
import org.web3j.abi.datatypes.generated.Bytes32;
import org.web3j.abi.datatypes.generated.Uint8;
import org.web3j.crypto.Credentials;
import org.web3j.crypto.ECKeyPair;
import org.web3j.crypto.Keys;
import org.web3j.crypto.RawTransaction;
import org.web3j.crypto.TransactionEncoder;
import org.web3j.protocol.Web3j;
import org.web3j.protocol.core.DefaultBlockParameterName;
import org.web3j.protocol.core.methods.request.Transaction;
import org.web3j.protocol.core.methods.response.EthEstimateGas;
import org.web3j.protocol.core.methods.response.EthSendTransaction;
import org.web3j.protocol.core.methods.response.TransactionReceipt;
import org.web3j.protocol.http.HttpService;
import org.web3j.utils.Convert;
import org.web3j.utils.Numeric;

import java.io.File;
import java.io.IOException;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.function.BiConsumer;

final class WalletService {
    private static final BigInteger GAS_LIMIT = BigInteger.valueOf(21_000L);
    private static final BigInteger GAS_CAP = BigInteger.valueOf(3_000_000L);
    /** SkyWord3.writeGear that mints a new gear NFT (serial 0). Somnia cold SSTORE needs a higher ceiling. */
    private static final BigInteger GEAR_MINT_GAS_CAP = BigInteger.valueOf(7_000_000L);
    static final String GEAR_MINT_OVER_CAP =
            "This item needs more gas than the bag can sign in one write. Your bag is unchanged.";
    private static final String WRITE_GEAR_SELECTOR = "0xd5199042";

    private final SomniaSkyblockPlugin plugin;
    private final Web3j web3;
    private final RpcFailover rpc;
    private static final BigInteger GWEI = BigInteger.valueOf(1_000_000_000L);
    private static final BigInteger PRIORITY = GWEI;
    /** Somnia's base fee has been 6 gwei; never sign below it. */
    private static final BigInteger FEE_FLOOR = BigInteger.valueOf(6L).multiply(GWEI);
    private volatile BigInteger gasPriceCache;
    private volatile long gasPriceAt;
    private final long chainId;
    private final File secretsFile;
    private final String deployerAddress;
    private final Attestor attestor;
    private final Object sendLock = new Object();
    private final Map<String, Lane> lanes = new ConcurrentHashMap<>();
    private final Map<String, BigInteger> castGas = new ConcurrentHashMap<>();
    /** Last Shannon purse balances, keyed by lower-case address. Filled on every Shannon balance read. */
    private final Map<String, BigInteger> balanceCache = new ConcurrentHashMap<>();
    /** Last computed Shannon gas fee cap (estimate * maxFee) from a write attempt. */
    private volatile BigInteger lastFeeWei;
    /** Conservative gas units used only when no write has computed a fee yet (main-thread, no RPC). */
    private static final BigInteger DEFAULT_GAS_UNITS = BigInteger.valueOf(450_000L);
    /** Hot-path caches (same for every player, sponsored or not): balance 2 s, gas estimate 2 min. */
    private static final long BALANCE_TTL_MS = 2_000L;
    private static final long GAS_TTL_MS = 120_000L;
    private static final long NONCE_TTL_MS = 20_000L;
    private final Map<String, BalanceSnap> balanceFast = new ConcurrentHashMap<>();
    private final Map<String, GasSnap> gasCache = new ConcurrentHashMap<>();
    private record BalanceSnap(BigInteger wei, long at) {
    }

    private record GasSnap(BigInteger gas, long at, BigInteger used) {
    }

    /** An accepted but unconfirmed player tx, so a vanished hash can be rebroadcast and reserved gas can be counted. */
    private static final class OpenTx {
        final String hash;
        final String raw;
        final String from;
        final String to;
        final String data;
        final BigInteger nonce;
        final BigInteger gasLimit;
        final BigInteger maxFee;
        final BigInteger value;
        final String gasKey;
        final long at = System.currentTimeMillis();

        OpenTx(String hash, String raw, String from, String to, String data, BigInteger nonce,
               BigInteger gasLimit, BigInteger maxFee, BigInteger value, String gasKey) {
            this.hash = hash;
            this.raw = raw;
            this.from = from == null ? "" : from.toLowerCase(Locale.ROOT);
            this.to = to;
            this.data = data;
            this.nonce = nonce;
            this.gasLimit = gasLimit;
            this.maxFee = maxFee;
            this.value = value == null ? BigInteger.ZERO : value;
            this.gasKey = gasKey;
        }

        BigInteger fee() {
            return gasLimit.multiply(maxFee).add(value);
        }
    }

    /** Sponsored (Booster) STT sitting in a purse. It pays gas freely and can never be withdrawn or spent as value. */
    private final File sponsorFile;
    private final Object sponsorLock = new Object();
    private final Map<String, BigInteger> sponsorLocked = new ConcurrentHashMap<>();
    private final Map<String, Object> topUpLocks = new ConcurrentHashMap<>();
    /** Raw signed payloads for in-flight hashes, so a dropped mempool view can be rebroadcast unchanged. */
    private final Map<String, String> rawByHash = new ConcurrentHashMap<>();
    /** In-flight player txs (bag, skill, and other purse writes), keyed by hash. */
    private final Map<String, OpenTx> openByHash = new ConcurrentHashMap<>();
    /** Last confirmed gasUsed for a gas cache key (not TTL-limited), so estimates cannot stay 10x too high. */
    private final Map<String, BigInteger> lastGasUsed = new ConcurrentHashMap<>();
    /** Last confirmed gasUsed for from|to, used to clamp a first estimate of a new calldata shape. */
    private final Map<String, BigInteger> lastGasUsedByContract = new ConcurrentHashMap<>();
    private final Map<String, Long> lastGapCheck = new ConcurrentHashMap<>();
    private final Map<String, ReceiptWatch> receiptWatches = new ConcurrentHashMap<>();
    private final java.util.concurrent.atomic.AtomicBoolean receiptPump = new java.util.concurrent.atomic.AtomicBoolean();
    private volatile BukkitTask receiptPumpTask;
    private volatile boolean closing;

    WalletService(SomniaSkyblockPlugin plugin) {
        this.plugin = plugin;
        String rpcUrl = plugin.getConfig().getString("chain.rpc", "https://api.infra.testnet.somnia.network");
        this.chainId = plugin.getConfig().getLong("chain.chain-id", 50312L);
        List<String> endpoints = new ArrayList<>();
        endpoints.add(rpcUrl);
        for (String extra : plugin.getConfig().getStringList("chain.rpc-fallbacks")) {
            if (extra != null && !extra.isBlank() && !endpoints.contains(extra.trim())) {
                endpoints.add(extra.trim());
            }
        }
        this.rpc = new RpcFailover(endpoints, plugin.getLogger());
        this.web3 = Web3j.build(rpc);
        plugin.getLogger().info("Shannon RPC " + String.join(", ", endpoints));
        this.secretsFile = new File(plugin.getDataFolder(), "secrets.yml");
        this.sponsorFile = new File(plugin.getDataFolder(), "sponsor-locked.json");
        loadSponsorLog();
        YamlConfiguration yaml = YamlConfiguration.loadConfiguration(secretsFile);
        this.deployerAddress = yaml.getString("deployer-address", "");
        String signerKey = yaml.getString("signer-key", "");
        Attestor made = null;
        if (signerKey == null || signerKey.isBlank()) {
            plugin.getLogger().severe("secrets.yml has no signer-key: hardened contracts will reject every write.");
        } else {
            try {
                made = new Attestor(signerKey.trim(), chainId, plugin.getLogger());
                plugin.getLogger().info("Server attestation signer " + made.address());
                made.benchmark(50);
                plugin.getLogger().info(String.format(Locale.ROOT, "Attest self-test: %.3f ms per signature (local, no RPC)", made.benchmark(500)));
            } catch (Exception exception) {
                plugin.getLogger().severe("signer-key in secrets.yml is not a valid key.");
            }
        }
        this.attestor = made;
        if (deployerAddress == null || deployerAddress.isBlank()) {
            plugin.getLogger().warning("secrets.yml has no deployer address.");
        } else {
            plugin.getLogger().info("Deployer purse " + deployerAddress);
        }
    }

    String deployerAddress() {
        return deployerAddress == null ? "" : deployerAddress;
    }

    /** Purses are made at /register (Auth); nothing is created here any more. */
    void ensure(Profile profile) {
    }

    /** A fresh purse key (32 bytes) for every new player. The deployer key is never handed out. */
    byte[] newPurseKey() {
        try {
            ECKeyPair pair = Keys.createEcKeyPair();
            return Numeric.toBytesPadded(pair.getPrivateKey(), 32);
        } catch (Exception exception) {
            throw new IllegalStateException("Could not create a purse", exception);
        }
    }

    /** Signing credentials for a logged-in player, or an error: no onchain call for players who are not logged in. */
    private Credentials credentials(Profile profile) {
        byte[] key = plugin.auth().key(profile);
        if (key == null) {
            throw new IllegalStateException("This player is not logged in.");
        }
        return Credentials.create(ECKeyPair.create(key));
    }

    boolean canSign(Profile profile) {
        return plugin.auth().key(profile) != null;
    }

    String balance(String address) throws IOException {
        return format(readBalance(address));
    }

    /** Sends STT and waits for the receipt; returns the hash only when status is 1, throws otherwise. */
    String withdraw(Profile profile, String to, BigDecimal amount) throws IOException {
        if (!canSign(profile)) {
            throw new IllegalStateException("This player is not logged in.");
        }
        if (to == null || !to.matches("(?i)0x[0-9a-f]{40}")) {
            throw new IllegalArgumentException("That is not an address.");
        }
        if (amount.signum() <= 0) {
            throw new IllegalArgumentException("Amount must be greater than zero.");
        }
        BigInteger value = Convert.toWei(amount, Convert.Unit.ETHER).toBigIntegerExact();
        Credentials credentials = credentials(profile);
        BigInteger balance = readBalance(credentials.getAddress());
        BigInteger maxFee = maxFee();
        BigInteger priority = PRIORITY;
        // Somnia prices a plain transfer to a never-funded address far above 21000 (about 631k gas), so the limit
        // always comes from eth_estimateGas + 20%; a hardcoded 21000 made those withdraws revert out of gas.
        BigInteger gas = transferGas(credentials.getAddress(), to, value);
        BigInteger fee = gas.multiply(maxFee);
        noteFee(fee);
        if (balance.compareTo(value.add(fee)) < 0) {
            throw new IllegalStateException("Purse has " + format(balance) + " STT. This needs " + format(value) + " plus " + format(fee) + " STT for gas.");
        }
        BigInteger locked = lockedSponsored(credentials.getAddress(), balance);
        if (locked.signum() > 0 && balance.subtract(value).subtract(fee).compareTo(locked) < 0) {
            BigInteger free = balance.subtract(locked).subtract(fee);
            throw new IllegalStateException("Booster gas STT cannot be withdrawn. You can withdraw up to "
                    + format(free.signum() > 0 ? free : BigInteger.ZERO) + " STT of your own deposits.");
        }
        // Same per-purse nonce lane as every contract write, so a withdraw never collides with bag, skill, or island txs.
        Lane lane = lanes.computeIfAbsent(credentials.getAddress().toLowerCase(Locale.ROOT), ignored -> new Lane());
        String hash;
        synchronized (lane.lock) {
            BigInteger nonce = nextNonce(lane, credentials.getAddress());
            RawTransaction transaction = RawTransaction.createEtherTransaction(chainId, nonce, gas, to, value, priority, maxFee);
            byte[] signed = TransactionEncoder.signMessage(transaction, chainId, credentials);
            EthSendTransaction sent = web3.ethSendRawTransaction(Numeric.toHexString(signed)).send();
            if (sent.hasError()) {
                if (isNonceError(sent.getError().getMessage())) {
                    lane.next = null;
                }
                throw new IllegalStateException(sent.getError().getMessage());
            }
            lane.next = nonce.add(BigInteger.ONE);
            hash = sent.getTransactionHash();
        }
        EventTally.tx(profile, to, "withdraw");
        plugin.getLogger().info("Withdraw sent " + hash + " gas limit " + gas + " from " + credentials.getAddress());
        TransactionReceipt receipt;
        try {
            receipt = waitReceipt(hash, 240);
        } catch (Exception exception) {
            throw new IllegalStateException("Withdraw " + hash + " was sent, but its receipt could not be read (" + exception.getMessage() + "). Check the explorer before trying again.");
        }
        if (receipt == null) {
            throw new IllegalStateException("Withdraw " + hash + " has no receipt after 60 s. Check the explorer before trying again.");
        }
        BigInteger used = receipt.getGasUsed();
        plugin.getLogger().info("Withdraw " + hash + " status " + receipt.getStatus() + " gas used " + used + " of " + gas);
        if (!receipt.isStatusOK()) {
            String why = used != null && used.compareTo(gas) >= 0 ? "it ran out of gas" : "Shannon reverted it";
            throw new IllegalStateException("Withdraw failed: " + why + " (" + hash + "). Your STT was not sent; only the gas fee was spent.");
        }
        return hash;
    }

    /** eth_estimateGas for a plain STT transfer, +20%, at least 21000 and at most GAS_CAP. Never guesses: no estimate, no send. */
    private BigInteger transferGas(String from, String to, BigInteger value) throws IOException {
        EthEstimateGas estimated = web3.ethEstimateGas(new Transaction(from, null, null, null, to, value, null)).send();
        if (estimated.hasError() || estimated.getAmountUsed() == null || estimated.getAmountUsed().signum() <= 0) {
            String why = estimated.hasError() ? trim(estimated.getError().getMessage()) : "no estimate";
            throw new IllegalStateException("Shannon could not estimate this transfer (" + why + "). Nothing was sent.");
        }
        BigInteger gas = estimated.getAmountUsed().multiply(BigInteger.valueOf(12)).divide(BigInteger.TEN);
        if (gas.compareTo(GAS_LIMIT) < 0) {
            gas = GAS_LIMIT;
        }
        if (gas.compareTo(GAS_CAP) > 0) {
            throw new IllegalStateException("This transfer needs " + gas + " gas, above the " + GAS_CAP + " cap. Nothing was sent.");
        }
        return gas;
    }

    void close() {
        closing = true;
        BukkitTask pump = receiptPumpTask;
        receiptPumpTask = null;
        if (pump != null) {
            pump.cancel();
        }
        receiptWatches.clear();
        rawByHash.clear();
        openByHash.clear();
        lastGapCheck.clear();
        saveSponsorLocked();
        web3.shutdown();
    }

    String contract() {
        return plugin.getConfig().getString("chain.profile-contract", "");
    }

    String holdContract() {
        String value = plugin.getConfig().getString("chain.hold-contract", "");
        return value == null ? "" : value.trim();
    }

    boolean holdEnabled() {
        return plugin.getConfig().getBoolean("chain.enabled") && !holdContract().isBlank();
    }

    String wordContract() {
        String value = plugin.getConfig().getString("chain.word-contract", "");
        return value == null ? "" : value.trim();
    }

    String aotvContract() {
        String value = plugin.getConfig().getString("chain.aotv-contract", "");
        return value == null ? "" : value.trim();
    }

    String gearContract() {
        String value = plugin.getConfig().getString("chain.gear-contract", "");
        return value == null ? "" : value.trim();
    }

    String itemsContract() {
        String value = plugin.getConfig().getString("chain.items-contract", "");
        return value == null ? "" : value.trim();
    }

    boolean wordEnabled() {
        return plugin.getConfig().getBoolean("chain.enabled") && !wordContract().isBlank() && !aotvContract().isBlank();
    }

    String syncHold(
            Profile profile,
            int[] bagSlots,
            int[] bagItems,
            int[] bagCounts,
            int[] bagDamages,
            long[] bagGear,
            String[] bagKeys,
            String[] bagLabels,
            String[] bagReforges,
            String[] bagEnchants,
            long chestId,
            int[] chestSlots,
            int[] chestItems,
            int[] chestCounts,
            int[] chestDamages,
            long[] chestGear,
            String[] chestKeys,
            String[] chestLabels,
            String[] chestReforges,
            String[] chestEnchants
    ) throws Exception {
        Function function = new Function(
                "sync",
                List.of(
                        words8(bagSlots),
                        words32(bagItems),
                        words16(bagCounts),
                        words16(bagDamages),
                        words256(bagGear),
                        wordsText(bagKeys),
                        wordsText(bagLabels),
                        wordsText(bagReforges),
                        wordsText(bagEnchants),
                        new Uint256(BigInteger.valueOf(chestId)),
                        words8(chestSlots),
                        words32(chestItems),
                        words16(chestCounts),
                        words16(chestDamages),
                        words256(chestGear),
                        wordsText(chestKeys),
                        wordsText(chestLabels),
                        wordsText(chestReforges),
                        wordsText(chestEnchants)
                ),
                Collections.emptyList()
        );
        return sendData(profile, holdContract(), FunctionEncoder.encode(function), 12_000_000L);
    }

    String transfer(Profile profile, String to, int item, int amount) throws Exception {
        Function function = new Function(
                "transfer",
                List.of(
                        new Address(to),
                        new Uint32(BigInteger.valueOf(item)),
                        new Uint256(BigInteger.valueOf(amount))
                ),
                Collections.emptyList()
        );
        return sendData(profile, holdContract(), FunctionEncoder.encode(function), 6_000_000L);
    }

    HoldItems.View bagOf(String player) throws IOException {
        Function function = new Function("bagOf", List.of(new Address(player)), Collections.emptyList());
        return readSlots(player, function, HoldItems.BAG);
    }

    HoldItems.View chestOf(long chestId) throws IOException {
        Function function = new Function(
                "chestOf",
                List.of(new Uint256(BigInteger.valueOf(chestId))),
                Collections.emptyList()
        );
        return readSlots(holdContract(), function, HoldItems.CHEST);
    }

    BigInteger memberIsland(String player) throws IOException {
        Function function = new Function(
                "memberIsland",
                List.of(new Address(player)),
                List.of(new TypeReference<Uint256>() {
                })
        );
        String data = FunctionEncoder.encode(function);
        String raw = web3.ethCall(
                Transaction.createEthCallTransaction(player, contract(), data),
                DefaultBlockParameterName.LATEST
        ).send().getValue();
        if (raw == null || raw.equals("0x")) {
            return BigInteger.ZERO;
        }
        @SuppressWarnings("rawtypes")
        List<Type> decoded = FunctionReturnDecoder.decode(raw, function.getOutputParameters());
        if (decoded.isEmpty()) {
            return BigInteger.ZERO;
        }
        return (BigInteger) decoded.get(0).getValue();
    }

    String createIsland(Profile profile) throws Exception {
        Function function = new Function("createIsland", Collections.emptyList(), Collections.emptyList());
        return sendData(profile, contract(), FunctionEncoder.encode(function), 8_000_000L);
    }

    /** SkyIsland4.holderOf(deed) (ownerOf without the ERC-721 revert), or null when the deed does not exist. */
    String islandOwner(BigInteger deed) throws IOException {
        if (deed == null || deed.signum() <= 0) {
            return null;
        }
        Function function = new Function("holderOf", List.of(new Uint256(deed)), List.of(new TypeReference<Address>() {
        }));
        String raw = call("0x0000000000000000000000000000000000000000", contract(), function);
        if (raw == null || raw.equals("0x")) {
            return null;
        }
        @SuppressWarnings("rawtypes")
        List<Type> decoded = FunctionReturnDecoder.decode(raw, function.getOutputParameters());
        if (decoded.isEmpty()) {
            return null;
        }
        String owner = decoded.get(0).getValue().toString();
        return owner.equalsIgnoreCase("0x0000000000000000000000000000000000000000") ? null : owner;
    }

    /** SkyIsland4.invite(member) from the island owner's purse (attested; the owner pays the gas). */
    String inviteToIsland(Profile owner, String member) throws Exception {
        Function function = new Function("invite", List.of(new Address(member)), Collections.emptyList());
        return sendData(owner, contract(), FunctionEncoder.encode(function), 8_000_000L);
    }

    /** SkyIsland4.accept(deed) from the joiner's purse (attested; the joiner pays). Burns the joiner's solo deed. */
    String acceptIsland(Profile joiner, BigInteger deed) throws Exception {
        Function function = new Function("accept", List.of(new Uint256(deed)), Collections.emptyList());
        return sendData(joiner, contract(), FunctionEncoder.encode(function), 12_000_000L);
    }

    /** SkyIsland4.leave() from the leaving member's purse (attested; the member pays). */
    String leaveIsland(Profile member) throws Exception {
        Function function = new Function("leave", Collections.emptyList(), Collections.emptyList());
        return sendData(member, contract(), FunctionEncoder.encode(function), 8_000_000L);
    }

    /** SkyIsland4.kick(member) from the purse of the co-op member who completed the kick (attested). */
    String kickFromIsland(Profile by, String member) throws Exception {
        Function function = new Function("kick", List.of(new Address(member)), Collections.emptyList());
        return sendData(by, contract(), FunctionEncoder.encode(function), 8_000_000L);
    }

    /** SkyIsland4.coopOf(deed): the deed owner first, then the co-op members. Empty when the deed does not exist. */
    List<String> islandCoop(BigInteger deed) throws IOException {
        List<String> out = new ArrayList<>();
        if (deed == null || deed.signum() <= 0) {
            return out;
        }
        Function function = new Function("coopOf", List.of(new Uint256(deed)), List.of(new TypeReference<Address>() {
        }, new TypeReference<DynamicArray<Address>>() {
        }));
        String raw = call("0x0000000000000000000000000000000000000000", contract(), function);
        @SuppressWarnings("rawtypes")
        List<Type> decoded = FunctionReturnDecoder.decode(raw, function.getOutputParameters());
        if (decoded.size() < 2) {
            return out;
        }
        String owner = decoded.get(0).getValue().toString();
        if (owner.equalsIgnoreCase("0x0000000000000000000000000000000000000000")) {
            return out;
        }
        out.add(owner);
        @SuppressWarnings("unchecked")
        List<Address> members = (List<Address>) decoded.get(1).getValue();
        for (Address a : members) {
            out.add(a.getValue());
        }
        return out;
    }

    /** SkyIsland4.inviteOf(deed, member): seconds-since-epoch expiry of a live invite from the current owner, else 0. */
    long islandInviteUntil(BigInteger deed, String member) throws IOException {
        Function function = new Function("inviteOf", List.of(new Uint256(deed), new Address(member)), List.of(new TypeReference<Address>() {
        }, new TypeReference<org.web3j.abi.datatypes.generated.Uint64>() {
        }));
        String raw = call("0x0000000000000000000000000000000000000000", contract(), function);
        @SuppressWarnings("rawtypes")
        List<Type> decoded = FunctionReturnDecoder.decode(raw, function.getOutputParameters());
        if (decoded.size() < 2) {
            return 0;
        }
        String by = decoded.get(0).getValue().toString();
        String owner = islandOwner(deed);
        long until = ((BigInteger) decoded.get(1).getValue()).longValue();
        if (owner == null || !owner.equalsIgnoreCase(by) || until <= System.currentTimeMillis() / 1000) {
            return 0;
        }
        return until;
    }



    /** SkyIsland4.nextId(): deeds 1 .. nextId-1 have been minted (some may be burned). */
    long islandNextId() throws IOException {
        Function function = new Function("nextId", Collections.emptyList(), List.of(new TypeReference<Uint256>() {
        }));
        @SuppressWarnings("rawtypes")
        List<Type> decoded = FunctionReturnDecoder.decode(call("0x0000000000000000000000000000000000000000", contract(), function), function.getOutputParameters());
        return decoded.isEmpty() ? 1 : ((BigInteger) decoded.get(0).getValue()).longValue();
    }

    /** SkyIsland4.sales(deed): seller, end (s), kind (1 BIN, 2 auction), price, bid, bidder. Null when not listed. */
    IslandDeeds.Sale islandSale(long deed) throws IOException {
        Function function = new Function("sales", List.of(new Uint256(BigInteger.valueOf(deed))), List.of(
                new TypeReference<Address>() {
                }, new TypeReference<org.web3j.abi.datatypes.generated.Uint64>() {
                }, new TypeReference<Uint8>() {
                }, new TypeReference<org.web3j.abi.datatypes.generated.Uint128>() {
                }, new TypeReference<org.web3j.abi.datatypes.generated.Uint128>() {
                }, new TypeReference<Address>() {
                }));
        @SuppressWarnings("rawtypes")
        List<Type> d = FunctionReturnDecoder.decode(call("0x0000000000000000000000000000000000000000", contract(), function), function.getOutputParameters());
        if (d.size() < 6) {
            return null;
        }
        String seller = d.get(0).getValue().toString();
        if (seller.equalsIgnoreCase("0x0000000000000000000000000000000000000000")) {
            return null;
        }
        String bidder = d.get(5).getValue().toString();
        return new IslandDeeds.Sale(deed, seller, ((BigInteger) d.get(1).getValue()).longValue() * 1000L,
                ((BigInteger) d.get(2).getValue()).intValue(), (BigInteger) d.get(3).getValue(), (BigInteger) d.get(4).getValue(),
                bidder.equalsIgnoreCase("0x0000000000000000000000000000000000000000") ? null : bidder);
    }

    /** SkyIsland4.pending(player): outbid refunds and failed payouts waiting for withdrawPending(). */
    BigInteger islandPending(String player) throws IOException {
        Function function = new Function("pending", List.of(new Address(player)), List.of(new TypeReference<Uint256>() {
        }));
        @SuppressWarnings("rawtypes")
        List<Type> decoded = FunctionReturnDecoder.decode(call("0x0000000000000000000000000000000000000000", contract(), function), function.getOutputParameters());
        return decoded.isEmpty() ? BigInteger.ZERO : (BigInteger) decoded.get(0).getValue();
    }

    BigInteger blockNumber() throws IOException {
        return web3.ethBlockNumber().send().getBlockNumber();
    }

    /** Every SkyIsland4 log in [from, to] (inclusive). */
    List<org.web3j.protocol.core.methods.response.Log> islandLogs(BigInteger from, BigInteger to) throws IOException {
        org.web3j.protocol.core.methods.request.EthFilter filter = new org.web3j.protocol.core.methods.request.EthFilter(
                org.web3j.protocol.core.DefaultBlockParameter.valueOf(from), org.web3j.protocol.core.DefaultBlockParameter.valueOf(to), contract());
        org.web3j.protocol.core.methods.response.EthLog result = web3.ethGetLogs(filter).send();
        if (result.hasError()) {
            throw new IOException(trim(result.getError().getMessage()));
        }
        List<org.web3j.protocol.core.methods.response.Log> out = new ArrayList<>();
        for (org.web3j.protocol.core.methods.response.EthLog.LogResult<?> r : result.getLogs()) {
            if (r.get() instanceof org.web3j.protocol.core.methods.response.Log log) {
                out.add(log);
            }
        }
        return out;
    }

    BigInteger[] wordsOf(String player) throws IOException {
        Function function = new Function("wordsOf", List.of(new Address(player)), Collections.emptyList());
        return decodeWords(call(player, wordContract(), function));
    }

    BigInteger combatOf(String player) throws IOException {
        Function function = new Function("combat", List.of(new Address(player)), Collections.emptyList());
        String raw = call(player, wordContract(), function);
        return new BigInteger(1, Numeric.hexStringToByteArray(raw));
    }

    TransactionReceipt writeWords(Profile profile, int[] slots, BigInteger[] words) throws Exception {
        return writeWords(profile, slots, words, null, null, null, null);
    }

    TransactionReceipt writeWords(
            Profile profile,
            int[] slots,
            BigInteger[] words,
            String[] keys,
            String[] labels,
            String[] reforges,
            String[] enchants
    ) throws Exception {
        // write()/writePacked/writeGear set slots to absolute values, so a resend is safe: retry with a fresh nonce before the caller rolls back.
        return sendPackedRetry(profile, wordContract(), encodeBagWrite(slots, words, keys, labels, reforges, enchants));
    }

    /**
     * Pipelined bag write: signs and broadcasts SkyWord2.write or writePacked and returns the hash without waiting.
     * Nothing is retried once the node has accepted the tx; a send the node refused (nonce, underpriced, timeout)
     * is repeated up to 3 times, which is safe because those functions set absolute values and the caller serialises sends.
     */
    String submitWords(Profile profile, int[] slots, BigInteger[] words) throws Exception {
        String data = encodeBagWrite(slots, words, null, null, null, null);
        Exception last = null;
        for (int attempt = 1; attempt <= 3; attempt++) {
            try {
                return submitPacked(profile, wordContract(), data, false);
            } catch (Exception exception) {
                last = exception;
                String reason = exception.getMessage() == null ? "" : exception.getMessage().toLowerCase(Locale.ROOT);
                boolean retry = reason.contains("nonce") || reason.contains("underpriced") || reason.contains("already known") || reason.contains("timeout") || reason.contains("timed out");
                if (!retry) {
                    throw exception;
                }
                String fromKey = credentials(profile).getAddress().toLowerCase(Locale.ROOT);
                dropGasFor(fromKey);
                Lane lane = lanes.get(fromKey);
                if (lane != null) {
                    synchronized (lane.lock) {
                        lane.next = null;
                    }
                }
                Thread.sleep(150L * attempt);
            }
        }
        throw last;
    }

    /** Waits for the receipt of a submitWords hash; throws when it reverts or the tx is dropped. A late status 1 is success. */
    TransactionReceipt confirmWrite(String hash) throws Exception {
        TransactionReceipt receipt = waitForReceipt(hash);
        plugin.getLogger().info("Word gas " + receipt.getGasUsed());
        return receipt;
    }

    TransactionReceipt craftVoid(Profile profile, int from, int to) throws Exception {
        Function function = new Function(
                "craft",
                List.of(new Uint8(BigInteger.valueOf(from)), new Uint8(BigInteger.valueOf(to))),
                Collections.emptyList()
        );
        return sendPacked(profile, wordContract(), FunctionEncoder.encode(function));
    }

    /** SkyWord2.withdrawNft(slot, to): the blade leaves the bag for the player's main wallet. */
    TransactionReceipt withdrawNft(Profile profile, int slot, String to) throws Exception {
        if (to == null || !to.matches("(?i)0x[0-9a-f]{40}")) {
            throw new IllegalArgumentException("That is not an address.");
        }
        Function function = new Function(
                "withdrawNft",
                List.of(new Uint8(BigInteger.valueOf(slot)), new Address(to)),
                Collections.emptyList()
        );
        return sendPacked(profile, wordContract(), FunctionEncoder.encode(function));
    }

    /** SkyWord3.withdrawGear(slot, to): a unique tool, weapon or armor piece leaves the bag. */
    TransactionReceipt withdrawGear(Profile profile, int slot, String to) throws Exception {
        if (to == null || !to.matches("(?i)0x[0-9a-f]{40}")) {
            throw new IllegalArgumentException("That is not an address.");
        }
        Function function = new Function(
                "withdrawGear",
                List.of(new Uint8(BigInteger.valueOf(slot)), new Address(to)),
                Collections.emptyList()
        );
        return sendPacked(profile, wordContract(), FunctionEncoder.encode(function));
    }

    /** SkyWord3.depositGear(slot, serial): a SkyGear token the game wallet owns again goes back into the bag. */
    TransactionReceipt depositGear(Profile profile, int slot, long serial) throws Exception {
        Function function = new Function(
                "depositGear",
                List.of(new Uint8(BigInteger.valueOf(slot)), new Uint256(BigInteger.valueOf(serial))),
                Collections.emptyList()
        );
        return sendPacked(profile, wordContract(), FunctionEncoder.encode(function));
    }

    String gearOwner(long serial) throws IOException {
        Function function = new Function("ownerOf", List.of(new Uint256(BigInteger.valueOf(serial))), Collections.emptyList());
        String raw = call("0x0000000000000000000000000000000000000000", gearContract(), function);
        return "0x" + raw.substring(raw.length() - 40);
    }

    private BigInteger viewUint(String contract, Function function) throws IOException {
        String raw = call("0x0000000000000000000000000000000000000000", contract, function);
        if (raw == null || raw.length() <= 2) {
            return BigInteger.ZERO;
        }
        return new BigInteger(1, Numeric.hexStringToByteArray(raw));
    }

    /** ERC-721 balanceOf on SkyGear2 or Aotv2. */
    long nftBalance(String contract, String owner) throws IOException {
        return viewUint(contract, new Function("balanceOf", List.of(new Address(owner)), Collections.emptyList())).longValue();
    }

    /** SkyGear2.itemOf(serial): the item id the token was minted for. */
    int gearItem(long serial) throws IOException {
        return viewUint(gearContract(), new Function("itemOf", List.of(new Uint256(BigInteger.valueOf(serial))), Collections.emptyList())).intValue();
    }

    /** Serials 1 .. nextId-1 (at most cap) of an NFT collection that this owner holds and that are locked in the game. */
    List<Long> lockedSerials(String contract, String owner, int cap) throws IOException {
        long next = viewUint(contract, new Function("nextId", Collections.emptyList(), Collections.emptyList())).longValue();
        long last = Math.min(next - 1, cap);
        List<Long> out = new ArrayList<>();
        for (long serial = 1; serial <= last; serial++) {
            Function ownerOf = new Function("ownerOf", List.of(new Uint256(BigInteger.valueOf(serial))), Collections.emptyList());
            String raw;
            try {
                raw = call("0x0000000000000000000000000000000000000000", contract, ownerOf);
            } catch (IOException burned) {
                continue;
            }
            if (raw == null || raw.length() < 42 || !("0x" + raw.substring(raw.length() - 40)).equalsIgnoreCase(owner)) {
                continue;
            }
            Function locked = new Function("locked", List.of(new Uint256(BigInteger.valueOf(serial))), Collections.emptyList());
            if (viewUint(contract, locked).signum() != 0) {
                out.add(serial);
            }
        }
        return out;
    }

    boolean gearLocked(long serial) throws IOException {
        Function function = new Function("locked", List.of(new Uint256(BigInteger.valueOf(serial))), Collections.emptyList());
        return new BigInteger(1, Numeric.hexStringToByteArray(call("0x0000000000000000000000000000000000000000", gearContract(), function))).signum() != 0;
    }

    /** SkyWord2.depositNft(slot, serial): a blade the game wallet owns again goes back into the bag. */
    TransactionReceipt depositNft(Profile profile, int slot, long serial) throws Exception {
        Function function = new Function(
                "depositNft",
                List.of(new Uint8(BigInteger.valueOf(slot)), new Uint256(BigInteger.valueOf(serial))),
                Collections.emptyList()
        );
        return sendPacked(profile, wordContract(), FunctionEncoder.encode(function));
    }

    String aotvOwner(long serial) throws IOException {
        Function function = new Function("ownerOf", List.of(new Uint256(BigInteger.valueOf(serial))), Collections.emptyList());
        String raw = call("0x0000000000000000000000000000000000000000", aotvContract(), function);
        return "0x" + raw.substring(raw.length() - 40);
    }

    boolean aotvLocked(long serial) throws IOException {
        Function function = new Function("locked", List.of(new Uint256(BigInteger.valueOf(serial))), Collections.emptyList());
        return new BigInteger(1, Numeric.hexStringToByteArray(call("0x0000000000000000000000000000000000000000", aotvContract(), function))).signum() != 0;
    }

    /** SkyRealm2.pending(player): outbid refunds waiting to be pulled. */
    BigInteger pendingRefund(String player) throws IOException {
        Function function = new Function("pending", List.of(new Address(player)), Collections.emptyList());
        return new BigInteger(1, Numeric.hexStringToByteArray(call("0x0000000000000000000000000000000000000000", realmContract(), function)));
    }

    String submitCast(Profile profile, int slot) throws Exception {
        Function function = new Function(
                "cast",
                List.of(new Uint8(BigInteger.valueOf(slot))),
                Collections.emptyList()
        );
        return submitPacked(profile, wordContract(), FunctionEncoder.encode(function), true);
    }

    void confirmCast(String hash) throws Exception {
        try {
            TransactionReceipt receipt = waitForReceipt(hash);
            plugin.getLogger().info("Word gas " + receipt.getGasUsed());
        } catch (Exception exception) {
            castGas.clear();
            throw exception;
        }
    }

    private TransactionReceipt sendPackedRetry(Profile profile, String to, String data) throws Exception {
        Exception last = null;
        for (int attempt = 1; attempt <= 3; attempt++) {
            String hash = null;
            try {
                hash = submitPacked(profile, to, data, false);
                TransactionReceipt receipt = waitForReceipt(hash);
                plugin.getLogger().info("Word gas " + receipt.getGasUsed() + (attempt > 1 ? " (try " + attempt + ")" : ""));
                return receipt;
            } catch (Exception exception) {
                last = exception;
                String reason = exception.getMessage() == null ? "" : exception.getMessage();
                plugin.getLogger().warning("Word write try " + attempt + " failed" + (hash == null ? "" : " tx " + hash) + ": " + trim(reason));
                boolean retry = isNonceError(reason)
                        || reason.contains("reverted")
                        || reason.toLowerCase(Locale.ROOT).contains("timeout")
                        || reason.toLowerCase(Locale.ROOT).contains("underpriced")
                        || reason.toLowerCase(Locale.ROOT).contains("already known");
                // Never replace a still-open write with a new nonce just because a receipt is late.
                if (reason.contains("not returned a receipt") || reason.contains("still waiting for a receipt")) {
                    throw exception;
                }
                if (!retry) {
                    throw exception;
                }
                String fromKey = credentials(profile).getAddress().toLowerCase(Locale.ROOT);
                dropGasFor(fromKey);
                Lane lane = lanes.get(fromKey);
                if (lane != null) {
                    synchronized (lane.lock) {
                        lane.next = null;
                    }
                }
                Thread.sleep(400L * attempt);
            }
        }
        throw last;
    }

    private TransactionReceipt sendPacked(Profile profile, String to, String data) throws Exception {
        String hash = submitPacked(profile, to, data, false);
        TransactionReceipt receipt = waitForReceipt(hash);
        plugin.getLogger().info("Word gas " + receipt.getGasUsed());
        return receipt;
    }

    private String submitPacked(Profile profile, String to, String plainData, boolean cast) throws Exception {
        if (!canSign(profile)) {
            throw new IllegalStateException("This player is not logged in.");
        }
        Credentials credentials = credentials(profile);
        String from = credentials.getAddress();
        String data = attest(from, to, plainData, BigInteger.ZERO);
        String fromKey = from.toLowerCase(Locale.ROOT);
        BigInteger maxFee = maxFee();
        BigInteger priority = PRIORITY;
        boolean gearMint = isWriteGear(plainData);
        BigInteger cap = gearMint ? GEAR_MINT_GAS_CAP : GAS_CAP;
        BigInteger gas = cast ? castGas.get(fromKey) : null;
        String gasKey = cast ? null : gasKey(fromKey, to, data);
        if (!cast) {
            gas = cachedGas(gasKey);
        }
        // A gear-mint cache at or under the old 3M cap is the doomed limit that used to out-of-gas: estimate again.
        if (gas == null || gas.signum() <= 0 || gas.compareTo(cap) > 0
                || (gearMint && gas.compareTo(GAS_CAP) <= 0)) {
            EthEstimateGas estimated = web3.ethEstimateGas(Transaction.createEthCallTransaction(from, to, data)).send();
            if (estimated.hasError()) {
                plugin.getLogger().warning("Estimate rejected: " + trim(estimated.getError().getMessage()));
                throw new IllegalStateException("Shannon rejected that signature.");
            }
            gas = estimated.getAmountUsed();
            if (gas == null || gas.signum() <= 0) {
                throw new IllegalStateException("Shannon rejected that signature.");
            }
            if (gearMint) {
                if (gas.compareTo(GEAR_MINT_GAS_CAP) > 0) {
                    plugin.getLogger().warning("Estimate " + gas + " is above the 7000000 gear-mint cap; not sending.");
                    throw new IllegalStateException(GEAR_MINT_OVER_CAP);
                }
                BigInteger padded = paddedGearMintEstimate(gas);
                plugin.getLogger().info("Gear mint estimate " + gas + "; signing at " + padded + " (cap 7000000).");
                gas = padded;
                rememberGas(gasKey, gas);
            } else {
                // Shannon sometimes returns an estimate just over the 3M cap even when the write
                // uses far less. Do not refuse the signature: paddedEstimate / the cast pad cap
                // the signed limit at 3M and the transaction is still sent.
                if (gas.compareTo(GAS_CAP) > 0) {
                    plugin.getLogger().info("Estimate " + gas + " is above the 3000000 cap; signing at the cap.");
                }
                if (cast) {
                    BigInteger padded = gas.multiply(BigInteger.valueOf(6)).divide(BigInteger.valueOf(5));
                    if (padded.compareTo(GAS_CAP) > 0) {
                        padded = GAS_CAP;
                    }
                    castGas.put(fromKey, padded);
                    gas = padded;
                } else {
                    gas = boundGas(from, to, gas, gasKey);
                    rememberGas(gasKey, gas);
                }
            }
        } else if (!cast && !gearMint) {
            gas = boundGas(from, to, gas, gasKey);
        }
        BigInteger fee = gas.multiply(maxFee);
        BigInteger balance = readBalanceFast(from, fee);
        noteFee(fee);
        balance = sponsored(profile, from, balance, fee, fee);
        requireReserved(from, balance, fee, BigInteger.ZERO);
        Lane lane = lanes.computeIfAbsent(fromKey, ignored -> new Lane());
        String hash;
        synchronized (lane.lock) {
            lane.next = nextNonce(lane, from);
            RawTransaction transaction = RawTransaction.createTransaction(
                    chainId,
                    lane.next,
                    gas,
                    to,
                    BigInteger.ZERO,
                    data,
                    priority,
                    maxFee
            );
            byte[] signed = TransactionEncoder.signMessage(transaction, chainId, credentials);
            EthSendTransaction sent = web3.ethSendRawTransaction(Numeric.toHexString(signed)).send();
            if (sent.hasError() && isNonceError(sent.getError().getMessage())) {
                // Another path (deed, item mint, withdraw) used this purse; resync from the pending count once.
                lane.next = null;
                lane.next = nextNonce(lane, from);
                transaction = RawTransaction.createTransaction(chainId, lane.next, gas, to, BigInteger.ZERO, data, priority, maxFee);
                signed = TransactionEncoder.signMessage(transaction, chainId, credentials);
                sent = web3.ethSendRawTransaction(Numeric.toHexString(signed)).send();
            }
            if (sent.hasError()) {
                String reason = sent.getError().getMessage();
                if (isNonceError(reason)) {
                    lane.next = null;
                }
                if (cast) {
                    castGas.remove(fromKey);
                } else {
                    gasCache.remove(gasKey);
                }
                balanceFast.remove(fromKey);
                throw new IllegalStateException(trim(reason));
            }
            BigInteger sentNonce = lane.next;
            lane.next = lane.next.add(BigInteger.ONE);
            lane.syncAt = System.currentTimeMillis();
            hash = sent.getTransactionHash();
            recordOpen(hash, Numeric.toHexString(signed), from, to, data, sentNonce, gas, maxFee, BigInteger.ZERO, gasKey);
        }
        EventTally.tx(profile, to, null);
        plugin.getLogger().info("Live sent " + hash + " " + from + " " + to);
        return hash;
    }

    /** Log interval while a sent tx still has no receipt. Never a fail deadline. */
    private static final long RECEIPT_LOG_MS = 15_000L;
    /** Rebroadcast the same raw payload if the node has forgotten it. */
    private static final long REBROADCAST_MS = 20_000L;

    private static final class ReceiptWatch {
        final long start = System.currentTimeMillis();
        final CompletableFuture<TransactionReceipt> future = new CompletableFuture<>();
        volatile long lastLog;
        volatile long lastBroadcast;
        volatile long lastPoll;
    }

    /**
     * Waits until a receipt exists. A late status 1 is a success. A revert still fails.
     * A missing receipt or a temporarily empty mempool view is never treated as a failed write.
     */
    TransactionReceipt waitForReceipt(String hash) throws Exception {
        if (Bukkit.isPrimaryThread()) {
            throw new IllegalStateException("waitForReceipt must not run on the server thread.");
        }
        try {
            return watchReceipt(hash).future.get();
        } catch (ExecutionException exception) {
            Throwable cause = exception.getCause();
            if (cause instanceof Exception error) {
                throw error;
            }
            throw exception;
        }
    }

    /** One receipt check, no waiting. Null if Shannon has not produced a receipt yet. Revert throws. */
    TransactionReceipt peekReceipt(String hash) throws Exception {
        if (hash == null || hash.isBlank()) {
            return null;
        }
        var found = web3.ethGetTransactionReceipt(hash).send().getTransactionReceipt();
        if (found.isEmpty()) {
            return null;
        }
        TransactionReceipt receipt = found.get();
        // A mined tx (status 1 or revert) no longer holds gas in reserve. Without this the skill batches that poll
        // here left every applyXp reserved forever and the purse looked empty (Out of STT with 1.6 STT in it).
        forgetOpen(hash);
        if (!receipt.isStatusOK()) {
            throw new IllegalStateException("Shannon reverted the signature.");
        }
        return receipt;
    }

    /** Completes on the receipt pump thread. A revert, or a nonce already used by another hash, completes exceptionally. */
    void confirmWriteAsync(String hash, BiConsumer<TransactionReceipt, Exception> done) {
        watchReceipt(hash).future.whenComplete((receipt, err) -> {
            Exception fail = null;
            if (err != null) {
                fail = err instanceof Exception error ? error : new IllegalStateException(err);
            } else if (receipt != null) {
                plugin.getLogger().info("Word gas " + receipt.getGasUsed());
            }
            try {
                done.accept(receipt, fail);
            } catch (Exception exception) {
                plugin.getLogger().warning("Receipt callback failed for " + hash + ": " + exception.getMessage());
            }
        });
    }

    /** Re-send the exact same signed tx (same nonce and data). Safe if the node already has it. Returns the node error, or null. */
    String rebroadcast(String hash) {
        if (hash == null || hash.isBlank()) {
            return null;
        }
        String raw = rawByHash.get(hash);
        if (raw == null) {
            return null;
        }
        try {
            EthSendTransaction sent = web3.ethSendRawTransaction(raw).send();
            if (sent.hasError()) {
                String reason = trim(sent.getError().getMessage());
                String lower = reason.toLowerCase(Locale.ROOT);
                if (lower.contains("already known") || lower.contains("known transaction") || lower.contains("already imported")) {
                    return null;
                }
                plugin.getLogger().warning("Rebroadcast of " + hash + " was rejected: " + reason);
                return reason;
            }
            plugin.getLogger().info("Rebroadcast the same raw tx " + hash);
            return null;
        } catch (Exception exception) {
            plugin.getLogger().warning("Rebroadcast of " + hash + " failed: " + exception.getMessage());
            return exception.getMessage();
        }
    }

    /**
     * True when Shannon has already confirmed a later nonce, so this hash cannot land.
     * A vanished hash alone is not enough; a consumed nonce means a different tx took that slot.
     */
    private boolean nonceConsumed(OpenTx open) {
        if (open == null || open.from == null || open.nonce == null) {
            return false;
        }
        try {
            BigInteger latest = web3.ethGetTransactionCount(open.from, DefaultBlockParameterName.LATEST).send().getTransactionCount();
            return latest.compareTo(open.nonce) > 0;
        } catch (Exception exception) {
            plugin.getLogger().warning("Nonce check failed for " + open.hash + ": " + exception.getMessage());
            return false;
        }
    }

    private void abandonConsumedNonce(String hash, ReceiptWatch watch, OpenTx open, String reason) {
        plugin.getLogger().warning("Hash " + hash + " cannot land (" + trim(reason)
                + "); nonce " + (open == null ? "?" : open.nonce) + " is already used. Releasing the receipt wait and reserved gas.");
        forgetOpen(hash);
        if (open != null && open.from != null) {
            Lane lane = lanes.get(open.from);
            if (lane != null) {
                synchronized (lane.lock) {
                    lane.next = null;
                }
            }
        }
        if (watch != null) {
            receiptWatches.remove(hash, watch);
            watch.future.completeExceptionally(new IllegalStateException("This signature's nonce was already used on Shannon."));
        }
    }

    /**
     * If a lower nonce than this stuck tx is missing from the node, rebroadcast the stored raw for that nonce.
     * Never signs a different layout into a nonce that might still land.
     */
    private void healNonceGap(OpenTx stuck) {
        if (stuck == null || stuck.from == null || stuck.nonce == null) {
            return;
        }
        long now = System.currentTimeMillis();
        Long last = lastGapCheck.get(stuck.from);
        if (last != null && now - last < REBROADCAST_MS) {
            return;
        }
        lastGapCheck.put(stuck.from, now);
        try {
            BigInteger pending = web3.ethGetTransactionCount(stuck.from, DefaultBlockParameterName.PENDING).send().getTransactionCount();
            BigInteger latest = web3.ethGetTransactionCount(stuck.from, DefaultBlockParameterName.LATEST).send().getTransactionCount();
            BigInteger gap = pending.min(latest);
            if (stuck.nonce.compareTo(gap) <= 0) {
                return;
            }
            OpenTx hole = null;
            for (OpenTx tx : openByHash.values()) {
                if (!stuck.from.equals(tx.from) || tx.nonce == null) {
                    continue;
                }
                if (tx.nonce.compareTo(gap) == 0) {
                    hole = tx;
                    break;
                }
            }
            if (hole == null) {
                plugin.getLogger().warning("Nonce gap at " + gap + " for purse " + stuck.from
                        + " (later tx " + stuck.hash + " is nonce " + stuck.nonce
                        + "); no stored raw for the missing nonce, not signing a replacement. Later txs wait.");
                return;
            }
            if (hole.raw != null && !hole.raw.isBlank()) {
                plugin.getLogger().warning("Nonce gap at " + gap + " for purse " + stuck.from
                        + "; rebroadcasting the stored raw for " + hole.hash + ".");
                rebroadcast(hole.hash);
                return;
            }
            if (pending.equals(latest) && pending.equals(hole.nonce) && hole.data != null && hole.to != null) {
                plugin.getLogger().warning("Nonce gap at " + gap + " for purse " + stuck.from
                        + "; no raw stored, not inventing a different write. Later txs wait.");
            }
        } catch (Exception exception) {
            plugin.getLogger().warning("Nonce gap check failed for " + stuck.from + ": " + exception.getMessage());
        }
    }

    private ReceiptWatch watchReceipt(String hash) {
        if (hash == null || hash.isBlank()) {
            ReceiptWatch missing = new ReceiptWatch();
            missing.future.completeExceptionally(new IllegalStateException("Shannon has not returned a receipt yet."));
            return missing;
        }
        ReceiptWatch watch = receiptWatches.computeIfAbsent(hash, ignored -> new ReceiptWatch());
        startReceiptPump();
        return watch;
    }

    private void startReceiptPump() {
        if (!receiptPump.compareAndSet(false, true)) {
            return;
        }
        receiptPumpTask = plugin.getServer().getScheduler().runTaskTimerAsynchronously(plugin, this::pumpReceipts, 4L, 4L);
    }

    private void pumpReceipts() {
        if (closing || receiptWatches.isEmpty()) {
            return;
        }
        long now = System.currentTimeMillis();
        for (String hash : List.copyOf(receiptWatches.keySet())) {
            ReceiptWatch watch = receiptWatches.get(hash);
            if (watch == null || watch.future.isDone()) {
                if (watch != null) {
                    receiptWatches.remove(hash, watch);
                }
                continue;
            }
            // After the first seconds, poll each hash about twice a second so 30 players do not flood the RPC.
            if (watch.lastPoll != 0L && now - watch.lastPoll < 400L && now - watch.start > 3_000L) {
                continue;
            }
            watch.lastPoll = now;
            try {
                var found = web3.ethGetTransactionReceipt(hash).send().getTransactionReceipt();
                if (found.isPresent()) {
                    TransactionReceipt receipt = found.get();
                    receiptWatches.remove(hash, watch);
                    OpenTx open = openByHash.get(hash);
                    forgetOpen(hash);
                    if (!receipt.isStatusOK()) {
                        if (open != null) {
                            dropGasFor(open.from);
                        } else {
                            gasCache.clear();
                        }
                        watch.future.completeExceptionally(new IllegalStateException("Shannon reverted the signature."));
                    } else {
                        if (receipt.getGasUsed() != null) {
                            noteGasUsed(open, receipt.getGasUsed());
                        }
                        watch.future.complete(receipt);
                    }
                    continue;
                }
            } catch (Exception exception) {
                // A read error is not a failed write; try again on the next tick.
                continue;
            }
            OpenTx open = openByHash.get(hash);
            boolean known = transactionKnown(hash);
            if (!known && open != null && now - watch.start >= REBROADCAST_MS && nonceConsumed(open)) {
                abandonConsumedNonce(hash, watch, open, "the node dropped this hash and a later nonce is already confirmed");
                continue;
            }
            if (now - watch.start >= RECEIPT_LOG_MS && now - watch.lastLog >= RECEIPT_LOG_MS) {
                plugin.getLogger().warning("Still waiting for receipt " + hash + " after " + ((now - watch.start) / 1000L)
                        + " s (" + (known ? "the tx is pending" : "the node does not currently show this hash")
                        + "; not treating it as failed).");
                watch.lastLog = now;
                if (!known && now - watch.start >= REBROADCAST_MS && now - watch.lastBroadcast >= REBROADCAST_MS) {
                    watch.lastBroadcast = now;
                    String rejected = rebroadcast(hash);
                    if (rejected != null && isNonceError(rejected)) {
                        OpenTx stuck = openByHash.get(hash);
                        if (nonceConsumed(stuck)) {
                            abandonConsumedNonce(hash, watch, stuck, rejected);
                            continue;
                        }
                    }
                    if (rejected != null && rejected.toLowerCase(Locale.ROOT).contains("insufficient")) {
                        OpenTx stuck = openByHash.get(hash);
                        if (stuck != null && topUpForRebroadcast(stuck)) {
                            rejected = rebroadcast(hash);
                            if (rejected == null) {
                                plugin.getLogger().info("Rebroadcast of " + hash + " after a Booster Cookie top-up.");
                            }
                        }
                    }
                    healNonceGap(openByHash.get(hash));
                }
            }
        }
    }

    /** True when Shannon still has this tx (mempool or a block). */
    boolean transactionKnown(String hash) {
        if (hash == null || hash.isBlank()) {
            return false;
        }
        try {
            return web3.ethGetTransactionByHash(hash).send().getTransaction().isPresent();
        } catch (Exception exception) {
            // A read error is not proof that the tx is gone; the caller should keep waiting.
            return true;
        }
    }

    private String call(String from, String to, Function function) throws IOException {
        var response = web3.ethCall(
                Transaction.createEthCallTransaction(from, to, FunctionEncoder.encode(function)),
                DefaultBlockParameterName.LATEST
        ).send();
        if (response.hasError()) {
            throw new IOException(trim(response.getError().getMessage()));
        }
        String value = response.getValue();
        if (value == null || value.equals("0x")) {
            throw new IOException("Shannon returned an empty view.");
        }
        return value;
    }

    private static BigInteger[] decodeWords(String hex) throws IOException {
        byte[] data = Numeric.hexStringToByteArray(hex);
        if (data.length < 64) {
            throw new IOException("Shannon returned a short inventory view.");
        }
        int offset = new BigInteger(1, Arrays.copyOfRange(data, 0, 32)).intValue();
        if (offset < 0 || offset + 32 > data.length) {
            throw new IOException("Shannon returned a broken inventory view.");
        }
        int length = new BigInteger(1, Arrays.copyOfRange(data, offset, offset + 32)).intValue();
        if (length != HoldItems.BAG) {
            throw new IOException("Shannon returned " + length + " slots.");
        }
        BigInteger[] words = new BigInteger[HoldItems.BAG];
        for (int i = 0; i < HoldItems.BAG; i++) {
            int start = offset + 32 + i * 32;
            if (start + 32 > data.length) {
                throw new IOException("Shannon returned a short inventory view.");
            }
            words[i] = new BigInteger(1, Arrays.copyOfRange(data, start, start + 32));
        }
        return words;
    }


    /** Plain fungible 1- or 2-slot layouts go to writePacked (36-byte calldata). New unique items use writeGear. Other diffs keep write(). */
    private String encodeBagWrite(
            int[] slots,
            BigInteger[] words,
            String[] keys,
            String[] labels,
            String[] reforges,
            String[] enchants
    ) {
        if (canWritePacked(slots, words)) {
            return FunctionEncoder.encode(new Function(
                    "writePacked",
                    List.of(new Bytes32(packPlain(slots, words))),
                    Collections.emptyList()));
        }
        if (hasGearMint(words)) {
            return FunctionEncoder.encode(new Function(
                    "writeGear",
                    List.of(
                            words8(slots),
                            wordsBig(words),
                            utf8s(keys, slots.length),
                            utf8s(labels, slots.length),
                            utf8s(reforges, slots.length),
                            utf8s(enchants, slots.length)
                    ),
                    Collections.emptyList()));
        }
        return FunctionEncoder.encode(new Function(
                "write",
                List.of(words8(slots), wordsBig(words)),
                Collections.emptyList()));
    }

    boolean hasGearMint(BigInteger[] words) {
        if (words == null) {
            return false;
        }
        for (BigInteger word : words) {
            if (isGearMint(word)) {
                return true;
            }
        }
        return false;
    }

    boolean isGearMint(BigInteger word) {
        if (word == null || word.signum() == 0) {
            return false;
        }
        String contract = gearContract();
        if (contract == null || contract.length() < 42) {
            return false;
        }
        BigInteger want = new BigInteger(contract.substring(2), 16);
        BigInteger mask160 = BigInteger.ONE.shiftLeft(160).subtract(BigInteger.ONE);
        BigInteger mask32 = BigInteger.ONE.shiftLeft(32).subtract(BigInteger.ONE);
        return word.shiftRight(64).and(mask160).equals(want)
                && word.shiftRight(32).and(BigInteger.valueOf(0xffff)).intValue() == 1
                && word.shiftRight(224).and(mask32).signum() == 0;
    }

    private static DynamicArray<Utf8String> utf8s(String[] values, int length) {
        List<Utf8String> list = new ArrayList<>();
        for (int i = 0; i < length; i++) {
            String value = values != null && i < values.length && values[i] != null ? values[i] : "";
            list.add(new Utf8String(value));
        }
        return new DynamicArray<>(Utf8String.class, list);
    }

    private static boolean canWritePacked(int[] slots, BigInteger[] words) {
        if (slots == null || words == null || slots.length != words.length || slots.length < 1 || slots.length > 2) {
            return false;
        }
        BigInteger maxPlain = BigInteger.ONE.shiftLeft(48);
        for (int i = 0; i < slots.length; i++) {
            if (slots[i] < 0 || slots[i] > 255) {
                return false;
            }
            BigInteger word = words[i] == null ? BigInteger.ZERO : words[i];
            if (word.signum() < 0 || word.compareTo(maxPlain) >= 0) {
                return false;
            }
        }
        return true;
    }

    private static byte[] packPlain(int[] slots, BigInteger[] words) {
        byte[] out = new byte[32];
        out[0] = (byte) slots.length;
        int cursor = 1;
        for (int i = 0; i < slots.length; i++) {
            out[cursor] = (byte) slots[i];
            byte[] raw = (words[i] == null ? BigInteger.ZERO : words[i]).toByteArray();
            int take = Math.min(6, raw.length);
            // BigInteger.toByteArray is big-endian and may include a leading sign byte.
            int src = raw.length - take;
            System.arraycopy(raw, src, out, cursor + 1 + (6 - take), take);
            cursor += 7;
        }
        return out;
    }

    private static DynamicArray<Uint256> wordsBig(BigInteger[] values) {
        List<Uint256> list = new ArrayList<>();
        for (BigInteger value : values) {
            list.add(new Uint256(value == null ? BigInteger.ZERO : value));
        }
        return new DynamicArray<>(Uint256.class, list);
    }

    private static String trim(String message) {
        if (message == null || message.isBlank()) {
            return "Shannon rejected that signature.";
        }
        String clean = message.replaceAll("0x[0-9a-fA-F]{64}", "0x…");
        return clean.length() > 140 ? clean.substring(0, 140) : clean;
    }

    /** Next nonce for a purse: the larger of our cached lane value and the node's pending count. */
    /**
     * The lane counts its own sends, so the pending count is only read when the lane is unknown (new, or reset by a
     * nonce error / failed write) or its last sync is older than NONCE_TTL_MS. Every path of this purse uses the lane.
     */
    private BigInteger nextNonce(Lane lane, String from) throws java.io.IOException {
        long now = System.currentTimeMillis();
        if (lane.next != null && now - lane.syncAt < NONCE_TTL_MS) {
            return lane.next;
        }
        BigInteger pending = web3.ethGetTransactionCount(from, DefaultBlockParameterName.PENDING).send().getTransactionCount();
        lane.syncAt = now;
        return lane.next == null || lane.next.compareTo(pending) < 0 ? pending : lane.next;
    }

    private static boolean isNonceError(String reason) {
        return reason != null && reason.toLowerCase(Locale.ROOT).contains("nonce");
    }

    private static final class Lane {
        final Object lock = new Object();
        BigInteger next;
        long syncAt;
    }

    private static String gasKey(String fromKey, String to, String data) {
        int len = data == null ? 0 : data.length();
        String selector = data == null || data.length() < 10 ? "" : data.substring(0, 10);
        return fromKey + "|" + (to == null ? "" : to.toLowerCase(Locale.ROOT)) + "|" + selector + "|" + len;
    }

    private BigInteger cachedGas(String key) {
        if (key == null) {
            return null;
        }
        GasSnap snap = gasCache.get(key);
        if (snap != null && System.currentTimeMillis() - snap.at <= GAS_TTL_MS && snap.gas() != null) {
            return snap.gas();
        }
        return null;
    }

    /**
     * Shannon's eth_estimateGas for SkyWord.write is ~1.10M-1.25M. A successful write uses only ~69k-92k,
     * but tightening the limit to a multiple of that used gas makes SkyKeys.exported() in guarded()
     * run out of gas (observed at 184,928, 551,560 and 926,240). Use the estimate with a 30% pad.
     */
    private BigInteger paddedEstimate(BigInteger estimated) {
        if (estimated == null || estimated.signum() <= 0) {
            return estimated;
        }
        BigInteger padded = estimated.multiply(BigInteger.valueOf(13)).divide(BigInteger.TEN);
        return padded.compareTo(GAS_CAP) > 0 ? GAS_CAP : padded;
    }

    /** eth_estimateGas x1.1, never above the 7M gear-mint ceiling. Caller refuses estimates already over 7M. */
    private BigInteger paddedGearMintEstimate(BigInteger estimated) {
        if (estimated == null || estimated.signum() <= 0) {
            return estimated;
        }
        BigInteger padded = estimated.multiply(BigInteger.valueOf(11)).divide(BigInteger.TEN);
        return padded.compareTo(GEAR_MINT_GAS_CAP) > 0 ? GEAR_MINT_GAS_CAP : padded;
    }

    static boolean isWriteGear(String data) {
        return data != null && data.length() >= 10 && WRITE_GEAR_SELECTOR.equalsIgnoreCase(data.substring(0, 10));
    }

    /**
     * Keeps the gas limit just used for the next write of the same shape (same sender, contract, function and calldata
     * size) for GAS_TTL_MS. Somnia's estimate is already far above what a write uses, and the limit is only a ceiling.
     * Any revert or send error clears the cache, so a stale limit is never retried.
     */
    private void rememberGas(String key, BigInteger limit) {
        if (key == null || limit == null || limit.signum() <= 0) {
            return;
        }
        if (gasCache.size() > 4000) {
            gasCache.clear();
        }
        BigInteger used = lastGasUsed.get(key);
        GasSnap prev = gasCache.get(key);
        if (used == null && prev != null) {
            used = prev.used();
        }
        gasCache.put(key, new GasSnap(limit, System.currentTimeMillis(), used));
    }

    /**
     * Keep the signed gas limit at Shannon's estimate (plus a 30% pad), never a multiple of last gasUsed.
     */
    private BigInteger boundGas(String from, String to, BigInteger estimated, String gasKey) {
        return paddedEstimate(estimated);
    }

    private void noteGasUsed(OpenTx open, BigInteger used) {
        if (open == null || used == null || used.signum() <= 0) {
            return;
        }
        if (open.gasKey != null) {
            lastGasUsed.put(open.gasKey, used);
            // Keep the signed limit that actually landed, not a tighter multiple of gasUsed.
            BigInteger limit = open.gasLimit != null && open.gasLimit.signum() > 0 ? open.gasLimit : paddedEstimate(used);
            gasCache.put(open.gasKey, new GasSnap(limit, System.currentTimeMillis(), used));
        }
        if (open.from != null && open.to != null) {
            lastGasUsedByContract.put(open.from + "|" + open.to.toLowerCase(Locale.ROOT), used);
        }
    }

    private void recordOpen(String hash, String raw, String from, String to, String data, BigInteger nonce,
                            BigInteger gasLimit, BigInteger maxFee, BigInteger value, String gasKey) {
        if (hash == null || hash.isBlank() || from == null || nonce == null || gasLimit == null || maxFee == null) {
            return;
        }
        if (raw != null && !raw.isBlank()) {
            rawByHash.put(hash, raw);
        }
        openByHash.put(hash, new OpenTx(hash, raw, from, to, data, nonce, gasLimit, maxFee, value, gasKey));
    }

    private void forgetOpen(String hash) {
        if (hash == null) {
            return;
        }
        openByHash.remove(hash);
        rawByHash.remove(hash);
    }

    private static final long RESERVE_MAX_MS = 10 * 60_000L;

    private BigInteger reservedFee(String from) {
        if (from == null || from.isBlank()) {
            return BigInteger.ZERO;
        }
        String key = from.toLowerCase(Locale.ROOT);
        BigInteger sum = BigInteger.ZERO;
        for (OpenTx tx : openByHash.values()) {
            // A write with no receipt after 10 minutes is not holding gas any more (dropped or abandoned): never let
            // one stuck entry make a funded purse look empty.
            if (key.equals(tx.from) && System.currentTimeMillis() - tx.at < RESERVE_MAX_MS) {
                sum = sum.add(tx.fee());
            }
        }
        return sum;
    }

    private void requireReserved(String from, BigInteger balance, BigInteger fee, BigInteger value) {
        BigInteger need = fee.add(value == null ? BigInteger.ZERO : value);
        BigInteger reserved = reservedFee(from);
        if (balance.compareTo(reserved.add(need)) < 0) {
            throw new IllegalStateException("Purse has " + format(balance) + " STT."
                    + (reserved.signum() > 0 ? " " + format(reserved) + " STT is already reserved for in-flight signatures." : "")
                    + " This signature can cost up to " + format(need) + " STT.");
        }
    }

    /**
     * Cached purse minus STT already reserved for in-flight signatures. Null when no balance has been read yet.
     * Main-thread safe: no RPC.
     */
    BigInteger cachedFreeWei(String from) {
        if (from == null || from.isBlank()) {
            return null;
        }
        BigInteger bal = cachedBalance(from);
        if (bal == null) {
            BalanceSnap snap = balanceFast.get(from.toLowerCase(Locale.ROOT));
            bal = snap == null ? null : snap.wei;
        }
        if (bal == null) {
            return null;
        }
        BigInteger free = bal.subtract(reservedFee(from));
        return free.signum() > 0 ? free : BigInteger.ZERO;
    }

    /** STT reserved for in-flight signatures from this purse. Main-thread safe: no RPC. */
    BigInteger reservedWei(String from) {
        return reservedFee(from);
    }

    /** Main-thread safe: true when the cached free purse can reserve one more ordinary write at the 3M gas cap. */
    boolean canReserve(Profile profile) {
        return canReserve(profile, oneWriteFee());
    }

    /**
     * Main-thread safe: true when the cached free purse can reserve one more write at {@code fee}.
     * Gear-mint writes must pass the actual signed limit (see {@link #gearMintWriteFee()}); requireReserved
     * also charges that limit at send time so a short purse fails before an out-of-gas revert.
     */
    boolean canReserve(Profile profile, BigInteger fee) {
        if (profile == null || profile.wallet == null || profile.wallet.isBlank() || fee == null || fee.signum() <= 0) {
            return false;
        }
        BigInteger free = cachedFreeWei(profile.wallet);
        if (free == null) {
            // No cached purse read yet: do not queue more writes on a guess. The first send path reads a live balance.
            return false;
        }
        // Use the fee requireReserved will charge, not typicalBagFee from past receipts.
        // typicalBagFee is often ~0.001 STT while an open write still reserves 0.0225 STT, which made
        // canReserve stay true and the bag pipeline retry a no-gas send for minutes without telling the player.
        return free.compareTo(fee) >= 0;
    }

    /** Gas cap x max fee for a typical SkyWord write from this purse (learned from receipts when possible). */
    BigInteger typicalBagFee(String from) {
        BigInteger maxFee = maxFee();
        if (from == null) {
            return BigInteger.valueOf(1_600_000L).multiply(maxFee);
        }
        String prefix = from.toLowerCase(Locale.ROOT) + "|" + (wordContract() == null ? "" : wordContract().toLowerCase(Locale.ROOT)) + "|";
        BigInteger cached = null;
        for (Map.Entry<String, GasSnap> e : gasCache.entrySet()) {
            if (e.getKey().startsWith(prefix) && e.getValue() != null && e.getValue().gas() != null) {
                cached = e.getValue().gas();
                break;
            }
        }
        if (cached != null && cached.signum() > 0) {
            return cached.multiply(maxFee);
        }
        return BigInteger.valueOf(1_600_000L).multiply(maxFee);
    }

    /** Forget every cached gas limit (a write reverted: the next one of each shape is estimated again). */
    void dropGasCache() {
        gasCache.clear();
    }

    /** Forget cached gas limits for one purse only, so another player's estimates stay warm. */
    void dropGasFor(String from) {
        if (from == null || from.isBlank()) {
            return;
        }
        String prefix = from.toLowerCase(java.util.Locale.ROOT) + "|";
        gasCache.keySet().removeIf(key -> key.startsWith(prefix));
        lastGasUsed.keySet().removeIf(key -> key.startsWith(prefix));
        lastGasUsedByContract.keySet().removeIf(key -> key.startsWith(prefix));
    }

    /** Purse balance from the last read (at most BALANCE_TTL_MS old) when it covers twice the fee; a fresh read otherwise. */
    private BigInteger readBalanceFast(String address, BigInteger fee) throws IOException {
        String key = address.toLowerCase(Locale.ROOT);
        BalanceSnap snap = balanceFast.get(key);
        if (snap != null && System.currentTimeMillis() - snap.at < BALANCE_TTL_MS && snap.wei.compareTo(fee.shiftLeft(1)) >= 0) {
            return snap.wei;
        }
        return readBalance(address);
    }

    /**
     * Fee cap for a new transaction: the node's eth_gasPrice plus 25 % headroom (at least gasPrice + tip),
     * never under the 6 gwei floor and never over chain.max-fee-gwei. The gas price is cached for 30 s.
     */
    BigInteger maxFee() {
        BigInteger cap = BigInteger.valueOf(Math.max(6, plugin.getConfig().getInt("chain.max-fee-gwei", 20))).multiply(GWEI);
        long now = System.currentTimeMillis();
        if (gasPriceCache == null || now - gasPriceAt > 30_000L) {
            try {
                BigInteger price = web3.ethGasPrice().send().getGasPrice();
                if (price != null && price.signum() > 0) {
                    gasPriceCache = price;
                    gasPriceAt = now;
                }
            } catch (Exception exception) {
                plugin.getLogger().warning("eth_gasPrice failed: " + exception.getMessage());
            }
        }
        BigInteger base = gasPriceCache == null ? cap : gasPriceCache;
        BigInteger fee = base.multiply(BigInteger.valueOf(5)).divide(BigInteger.valueOf(4)).max(base.add(PRIORITY)).max(FEE_FLOOR);
        if (fee.compareTo(cap) > 0) {
            if (base.compareTo(cap) > 0) {
                plugin.getLogger().warning("Shannon gas price " + base + " wei is above chain.max-fee-gwei; signing at the cap.");
            }
            fee = cap;
        }
        return fee;
    }

    /** eth_estimateGas x1.3, never above the old fixed limit; the fixed limit if the node cannot estimate. */
    private BigInteger estimateLimit(String from, String to, String data, long fixedLimit) {
        BigInteger ceiling = BigInteger.valueOf(fixedLimit);
        String key = gasKey(from.toLowerCase(Locale.ROOT), to, data) + "|" + fixedLimit;
        BigInteger hit = cachedGas(key);
        if (hit != null) {
            return hit.min(ceiling);
        }
        try {
            EthEstimateGas estimated = web3.ethEstimateGas(Transaction.createEthCallTransaction(from, to, data)).send();
            if (!estimated.hasError() && estimated.getAmountUsed() != null && estimated.getAmountUsed().signum() > 0) {
                BigInteger gas = estimated.getAmountUsed().multiply(BigInteger.valueOf(13)).divide(BigInteger.TEN);
                rememberGas(key, gas.min(ceiling));
                return gas.min(ceiling);
            }
            if (estimated.hasError()) {
                plugin.getLogger().warning("Estimate failed, using " + fixedLimit + ": " + trim(estimated.getError().getMessage()));
            }
        } catch (Exception exception) {
            plugin.getLogger().warning("Estimate failed, using " + fixedLimit + ": " + exception.getMessage());
        }
        return ceiling;
    }

    String rpcUrl() {
        return rpc.activeUrl();
    }

    /**
     * Calldata with the server attestation appended (Attested.sol) when the write needs one. The player's purse
     * still sends and pays. Mode A (key never exported): routine writes go bare, normal gas. Mode B (key exported,
     * SkyKeys flag): everything is attested. When the mode is unknown the write is attested: the 76-byte trailer is
     * ignored by a mode-A contract call, so attesting is always safe, skipping it is only done when sure.
     */
    String attest(String from, String to, String data, BigInteger value) {
        if (attestor == null || to == null || to.isBlank()) {
            return data;
        }
        if (Attestor.guarded(data) && modeA(from)) {
            return data;
        }
        return attestor.wrap(from, to, data, value);
    }

    // ===== SkyKeys (two modes) =====
    private static final long MODE_A_TTL_MS = 10 * 60_000L;
    private final Map<String, Boolean> exportedCache = new ConcurrentHashMap<>();
    private final Map<String, Long> exportedAt = new ConcurrentHashMap<>();

    String keysContract() {
        String value = plugin.getConfig().getString("chain.keys-contract", "");
        return value == null ? "" : value.trim();
    }

    /** True only when SkyKeys says this purse's key was never exported (cached; mode B is permanent). */
    boolean modeA(String wallet) {
        if (wallet == null || wallet.isBlank() || keysContract().isBlank()) {
            return false;
        }
        String key = wallet.toLowerCase(Locale.ROOT);
        Boolean known = exportedCache.get(key);
        Long at = exportedAt.get(key);
        if (known != null && (known || (at != null && System.currentTimeMillis() - at < MODE_A_TTL_MS))) {
            return !known;
        }
        try {
            boolean exported = keyExportedOnchain(wallet);
            exportedCache.put(key, exported);
            exportedAt.put(key, System.currentTimeMillis());
            return !exported;
        } catch (Exception exception) {
            return false;
        }
    }

    /** SkyKeys.exported(wallet), straight from the chain. */
    boolean keyExportedOnchain(String wallet) throws IOException {
        Function function = new Function("exported", List.of(new Address(wallet)), Collections.emptyList());
        String raw = call("0x0000000000000000000000000000000000000000", keysContract(), function);
        return raw != null && raw.length() > 2 && new BigInteger(1, Numeric.hexStringToByteArray(raw)).signum() != 0;
    }

    /** Warm the mode cache at login (async caller). */
    void loadMode(String wallet) {
        modeA(wallet);
    }

    /**
     * /exportkey step 1: SkyKeys.optIn() from the player's own purse (the player pays the gas). Every later write from
     * this purse is attested; the cache flips first so nothing in flight goes out bare. Returns the receipt once the
     * chain confirms the flag.
     */
    TransactionReceipt optInExport(Profile profile) throws Exception {
        String keys = keysContract();
        if (keys.isBlank()) {
            throw new IllegalStateException("Key export is not available on this server yet.");
        }
        String key = profile.wallet.toLowerCase(Locale.ROOT);
        exportedCache.put(key, true);
        exportedAt.put(key, System.currentTimeMillis());
        TransactionReceipt receipt = null;
        if (!keyExportedOnchain(profile.wallet)) {
            receipt = sendTo(profile, keys, new Function("optIn", Collections.emptyList(), Collections.emptyList()), BigInteger.ZERO);
        }
        for (int attempt = 0; attempt < 20; attempt++) {
            if (keyExportedOnchain(profile.wallet)) {
                return receipt;
            }
            Thread.sleep(500L);
        }
        throw new IllegalStateException("Somnia has not confirmed the key flag yet. Try /exportkey again in a minute.");
    }

    /** Wallets whose key must never leave the server (the original deployer purse and server roles). */
    boolean exportBlocked(String wallet) {
        if (wallet == null || wallet.isBlank()) {
            return true;
        }
        YamlConfiguration yaml = YamlConfiguration.loadConfiguration(secretsFile);
        for (String name : new String[]{"deployer-address", "admin-address", "signer-address"}) {
            String value = yaml.getString(name, "");
            if (value != null && value.trim().equalsIgnoreCase(wallet.trim())) {
                return true;
            }
        }
        for (String value : plugin.getConfig().getStringList("chain.no-export")) {
            if (value != null && value.trim().equalsIgnoreCase(wallet.trim())) {
                return true;
            }
        }
        return attestor != null && attestor.address().equalsIgnoreCase(wallet.trim());
    }

    Attestor attestor() {
        return attestor;
    }

    private String sendData(Profile profile, String to, String plainData, long gasLimit) throws Exception {
        if (!canSign(profile)) {
            throw new IllegalStateException("This player is not logged in.");
        }
        Credentials credentials = credentials(profile);
        String data = attest(credentials.getAddress(), to, plainData, BigInteger.ZERO);
        BigInteger limit = estimateLimit(credentials.getAddress(), to, data, gasLimit);
        BigInteger maxFee = maxFee();
        BigInteger priority = PRIORITY;
        BigInteger fee = limit.multiply(maxFee);
        BigInteger balance = readBalanceFast(credentials.getAddress(), fee);
        noteFee(fee);
        balance = sponsored(profile, credentials.getAddress(), balance, fee, fee);
        if (balance.compareTo(fee) < 0) {
            throw new IllegalStateException("Purse has " + format(balance) + " STT. This signature can cost up to " + format(fee) + " STT.");
        }
        String hash;
        Lane lane = lanes.computeIfAbsent(credentials.getAddress().toLowerCase(Locale.ROOT), ignored -> new Lane());
        synchronized (lane.lock) {
            BigInteger nonce = nextNonce(lane, credentials.getAddress());
            lane.next = nonce;
            RawTransaction transaction = RawTransaction.createTransaction(
                    chainId,
                    nonce,
                    limit,
                    to,
                    BigInteger.ZERO,
                    data,
                    priority,
                    maxFee
            );
            byte[] signed = TransactionEncoder.signMessage(transaction, chainId, credentials);
            EthSendTransaction sent = web3.ethSendRawTransaction(Numeric.toHexString(signed)).send();
            if (sent.hasError()) {
                if (isNonceError(sent.getError().getMessage())) {
                    lane.next = null;
                }
                throw new IllegalStateException(sent.getError().getMessage());
            }
            lane.next = nonce.add(BigInteger.ONE);
            lane.syncAt = System.currentTimeMillis();
            hash = sent.getTransactionHash();
        }
        EventTally.tx(profile, to, null);
        plugin.getLogger().info("Live sent " + hash + " " + credentials.getAddress() + " " + to);
        waitUntilOk(hash);
        return hash;
    }

    private void waitUntilOk(String hash) throws Exception {
        long deadline = System.currentTimeMillis() + 16_000L;
        while (System.currentTimeMillis() < deadline) {
            Thread.sleep(60L);
            var receipt = web3.ethGetTransactionReceipt(hash).send().getTransactionReceipt();
            if (receipt.isEmpty()) {
                continue;
            }
            if ("0x1".equals(receipt.get().getStatus())) {
                return;
            }
            throw new IllegalStateException("Transaction reverted: " + hash);
        }
        throw new IllegalStateException("Shannon has not returned a receipt for " + hash);
    }

    static String shortAddress(String address) {
        if (address == null || address.length() < 12) {
            return "No purse";
        }
        return address.substring(0, 6) + "..." + address.substring(address.length() - 4);
    }

    private HoldItems.View readSlots(String from, Function function, int size) throws IOException {
        String data = FunctionEncoder.encode(function);
        String raw = web3.ethCall(
                Transaction.createEthCallTransaction(from, holdContract(), data),
                DefaultBlockParameterName.LATEST
        ).send().getValue();
        SlotPayload decoded = decodeSlots(raw);
        if (decoded.items().length != size || decoded.counts().length != size || decoded.damages().length != size || decoded.gears().length != size) {
            throw new IOException("Unexpected item payload from Shannon");
        }
        return new HoldItems.View(decoded.items(), decoded.counts(), decoded.damages(), decoded.gears());
    }

    private static DynamicArray<Uint8> words8(int[] values) {
        List<Uint8> list = new ArrayList<>();
        for (int value : values) {
            list.add(new Uint8(BigInteger.valueOf(value)));
        }
        return new DynamicArray<>(Uint8.class, list);
    }

    private static DynamicArray<Uint16> words16(int[] values) {
        List<Uint16> list = new ArrayList<>();
        for (int value : values) {
            list.add(new Uint16(BigInteger.valueOf(value)));
        }
        return new DynamicArray<>(Uint16.class, list);
    }

    private static DynamicArray<Uint32> words32(int[] values) {
        List<Uint32> list = new ArrayList<>();
        for (int value : values) {
            list.add(new Uint32(BigInteger.valueOf(value)));
        }
        return new DynamicArray<>(Uint32.class, list);
    }

    private static DynamicArray<Uint256> words256(long[] values) {
        List<Uint256> list = new ArrayList<>();
        BigInteger mint = BigInteger.ONE.shiftLeft(256).subtract(BigInteger.ONE);
        for (long value : values) {
            list.add(new Uint256(value < 0 ? mint : BigInteger.valueOf(value)));
        }
        return new DynamicArray<>(Uint256.class, list);
    }

    private static DynamicArray<Utf8String> wordsText(String[] values) {
        List<Utf8String> list = new ArrayList<>();
        for (String value : values) {
            list.add(new Utf8String(value == null ? "" : value));
        }
        return new DynamicArray<>(Utf8String.class, list);
    }

    private record SlotPayload(int[] items, int[] counts, int[] damages, long[] gears) {
    }

    private static SlotPayload decodeSlots(String hex) {
        int[] empty = new int[0];
        long[] noGear = new long[0];
        if (hex == null || hex.length() < 2 + 64 * 4) {
            return new SlotPayload(empty, empty, empty, noGear);
        }
        byte[] data = Numeric.hexStringToByteArray(hex);
        if (data.length < 128) {
            return new SlotPayload(empty, empty, empty, noGear);
        }
        return new SlotPayload(
                readArray(data, word(data, 0)),
                readArray(data, word(data, 32)),
                readArray(data, word(data, 64)),
                readLongArray(data, word(data, 96))
        );
    }

    private static int[] readArray(byte[] data, int offset) {
        if (offset < 0 || offset + 32 > data.length) {
            return new int[0];
        }
        int length = word(data, offset);
        int[] values = new int[length];
        for (int i = 0; i < length; i++) {
            int start = offset + 32 + i * 32;
            if (start + 32 > data.length) {
                return values;
            }
            values[i] = word(data, start);
        }
        return values;
    }

    private static long[] readLongArray(byte[] data, int offset) {
        if (offset < 0 || offset + 32 > data.length) {
            return new long[0];
        }
        int length = word(data, offset);
        long[] values = new long[length];
        for (int i = 0; i < length; i++) {
            int start = offset + 32 + i * 32;
            if (start + 32 > data.length) {
                return values;
            }
            values[i] = new BigInteger(1, Arrays.copyOfRange(data, start, start + 32)).longValue();
        }
        return values;
    }

    private static int word(byte[] data, int offset) {
        return new BigInteger(1, Arrays.copyOfRange(data, offset, offset + 32)).intValue();
    }

    private static int[] fit(int[] values, int size) {
        int[] fitted = new int[size];
        System.arraycopy(values, 0, fitted, 0, Math.min(values.length, size));
        return fitted;
    }

    // ===== SkyRealm (bazaar, auction, arena, relics, checkpoints) =====
    private static final BigInteger REALM_GAS_CAP = BigInteger.valueOf(8_000_000L);

    String realmContract() {
        String value = plugin.getConfig().getString("chain.realm-contract", RealmChain.DEFAULT_REALM);
        return value == null || value.isBlank() ? RealmChain.DEFAULT_REALM : value.trim();
    }

    boolean realmEnabled() {
        return plugin.getConfig().getBoolean("chain.enabled") && !realmContract().isBlank();
    }

    BigInteger balanceWei(String address) throws IOException {
        return readBalance(address);
    }

    /** Balance read at most BALANCE_TTL_MS ago; for the high-rate paths that only need "can this purse pay gas". */
    BigInteger balanceRecent(String address) throws IOException {
        BalanceSnap snap = balanceFast.get(address.toLowerCase(Locale.ROOT));
        if (snap != null && System.currentTimeMillis() - snap.at < BALANCE_TTL_MS) {
            return snap.wei;
        }
        return readBalance(address);
    }

    /** Shannon eth_getBalance plus the in-memory cache used by the main-thread gas gate. */
    private BigInteger readBalance(String address) throws IOException {
        BigInteger wei = web3.ethGetBalance(address, DefaultBlockParameterName.LATEST).send().getBalance();
        noteBalance(address, wei);
        balanceFast.put(address.toLowerCase(Locale.ROOT), new BalanceSnap(wei, System.currentTimeMillis()));
        clampLocked(address, wei);
        return wei;
    }

    void noteBalance(String address, BigInteger wei) {
        if (address == null || address.isBlank() || wei == null) {
            return;
        }
        balanceCache.put(address.toLowerCase(Locale.ROOT), wei);
    }

    BigInteger cachedBalance(String address) {
        if (address == null || address.isBlank()) {
            return null;
        }
        return balanceCache.get(address.toLowerCase(Locale.ROOT));
    }

    private void noteFee(BigInteger fee) {
        if (fee != null && fee.signum() > 0) {
            lastFeeWei = fee;
        }
    }

    /**
     * Last observed Shannon write fee, or a conservative default from the cached gas price / 6 gwei floor
     * and chain.max-fee-gwei. Safe on the main thread: no RPC.
     */
    BigInteger gasFeeCap() {
        BigInteger last = lastFeeWei;
        if (last != null && last.signum() > 0) {
            return last;
        }
        BigInteger cap = BigInteger.valueOf(Math.max(6, plugin.getConfig().getInt("chain.max-fee-gwei", 20))).multiply(GWEI);
        BigInteger price = gasPriceCache == null ? FEE_FLOOR : gasPriceCache.multiply(BigInteger.valueOf(5)).divide(BigInteger.valueOf(4)).max(gasPriceCache.add(PRIORITY)).max(FEE_FLOOR);
        if (price.compareTo(cap) > 0) {
            price = cap;
        }
        return DEFAULT_GAS_UNITS.multiply(price);
    }

    /**
     * Main-thread safe. True when the cached Shannon purse is below the gas fee cap and a Booster Cookie
     * cannot cover the shortfall (no buff, or the per-purse daily sponsor cap is already used). Unknown
     * cache is optimistic (false) until a balance read lands.
     */
    boolean shortOnGas(Profile profile) {
        // oneWriteFee (the 3M cap for ordinary writes), not gasFeeCap()/lastFeeWei: a 0.04 STT purse can
        // look fine after a cheap receipt and still be unable to reserve the next cap-sized signature.
        return shortOnGas(profile, oneWriteFee());
    }

    /**
     * Main-thread safe. Same as {@link #shortOnGas(Profile)} but compared against {@code fee}
     * (use {@link #gearMintWriteFee()} for a writeGear mint).
     */
    boolean shortOnGas(Profile profile, BigInteger fee) {
        if (profile == null || profile.wallet == null || profile.wallet.isBlank() || fee == null || fee.signum() <= 0) {
            return false;
        }
        BigInteger free = cachedFreeWei(profile.wallet);
        if (free == null) {
            return false;
        }
        if (free.compareTo(fee) >= 0) {
            return false;
        }
        return !canSponsor(profile);
    }

    /** True when a Booster is active and this purse may be topped up (no daily cap; same for every Booster). */
    boolean canSponsor(Profile profile) {
        if (plugin.cookies() == null || !plugin.cookies().active(profile)) {
            return false;
        }
        return profile.wallet == null || sponsorAllowedFor(profile.wallet);
    }

    /**
     * A purse whose key was exported can move STT out without the plugin, so with no cap it is not topped up
     * (cookie.sponsor-exported-keys: true turns that off). Cache only here: safe on the main thread.
     */
    private boolean sponsorAllowedFor(String wallet) {
        if (plugin.getConfig().getBoolean("cookie.sponsor-exported-keys", false)) {
            return true;
        }
        return !Boolean.TRUE.equals(exportedCache.get(wallet.toLowerCase(Locale.ROOT)));
    }

    List<Type> viewRealm(Function function) throws IOException {
        String hex = call("0x0000000000000000000000000000000000000000", realmContract(), function);
        return FunctionReturnDecoder.decode(hex, function.getOutputParameters());
    }

    /** Value-carrying SkyRealm write. Somnia cold storage costs ~1M gas per slot, so the cap is 8M. */
    TransactionReceipt sendRealm(Profile profile, Function function, BigInteger value) throws Exception {
        return sendTo(profile, realmContract(), function, value);
    }

    /** SkyBin (Buy-It-Now) contract address, or blank when not deployed. */
    String binContract() {
        String value = plugin.getConfig().getString("chain.bin-contract", "");
        return value == null ? "" : value.trim();
    }

    List<Type> viewAt(String to, Function function) throws IOException {
        String hex = call("0x0000000000000000000000000000000000000000", to, function);
        return FunctionReturnDecoder.decode(hex, function.getOutputParameters());
    }

    /** Value-carrying write to any game contract, signed by the player's own purse (same lanes and checks as SkyRealm). */
    TransactionReceipt sendTo(Profile profile, String to, Function function, BigInteger value) throws Exception {
        String hash = submitTo(profile, to, function, value);
        TransactionReceipt receipt = waitReceipt(hash, 120);
        if (receipt == null) {
            throw new IllegalStateException("No receipt yet for " + hash + ".");
        }
        if (!receipt.isStatusOK()) {
            gasCache.clear();
            throw new IllegalStateException("Shannon reverted " + function.getName() + " (" + hash + ").");
        }
        return receipt;
    }

    /** Polls for a receipt (60 ms steps, attempts x 250 ms in total). Returns null when none arrived; the caller checks the status. */
    TransactionReceipt waitReceipt(String hash, int attempts) throws Exception {
        long deadline = System.currentTimeMillis() + attempts * 250L;
        while (System.currentTimeMillis() < deadline) {
            var found = web3.ethGetTransactionReceipt(hash).send().getTransactionReceipt();
            if (found.isPresent()) {
                // Mined: release its reserved gas (this poller never went through the receipt pump).
                forgetOpen(hash);
                return found.get();
            }
            Thread.sleep(60L);
        }
        return null;
    }

    /** Signs and broadcasts; returns the hash without waiting. */
    String submitTo(Profile profile, String to, Function function, BigInteger value) throws Exception {
        if (!canSign(profile)) {
            throw new IllegalStateException("This player is not logged in.");
        }
        if (to == null || to.isBlank()) {
            throw new IllegalStateException("That contract is not configured.");
        }
        Credentials credentials = credentials(profile);
        String from = credentials.getAddress();
        String data = attest(from, to, FunctionEncoder.encode(function), value);
        String fromKey = from.toLowerCase(Locale.ROOT);
        BigInteger maxFee = maxFee();
        BigInteger priority = PRIORITY;
        String gasKey = value.signum() == 0 ? gasKey(fromKey, to, data) + "|t" : null;
        BigInteger gas = gasKey == null ? null : cachedGas(gasKey);
        if (gas == null) {
            EthEstimateGas estimated = web3.ethEstimateGas(new Transaction(from, null, null, null, to, value, data)).send();
            if (estimated.hasError()) {
                throw new IllegalStateException(trim(estimated.getError().getMessage()));
            }
            gas = estimated.getAmountUsed();
            if (gas == null || gas.signum() <= 0) {
                throw new IllegalStateException("Shannon could not estimate that transaction.");
            }
            gas = gas.multiply(BigInteger.valueOf(13)).divide(BigInteger.TEN);
            if (gas.compareTo(REALM_GAS_CAP) > 0) {
                gas = REALM_GAS_CAP;
            }
            gas = boundGas(from, to, gas, gasKey);
            rememberGas(gasKey, gas);
        } else {
            gas = boundGas(from, to, gas, gasKey);
        }
        BigInteger need = value.add(gas.multiply(maxFee));
        BigInteger balance = value.signum() > 0 ? readBalance(from) : readBalanceFast(from, need);
        noteFee(gas.multiply(maxFee));
        balance = sponsored(profile, from, balance, need, gas.multiply(maxFee));
        requireReserved(from, balance, gas.multiply(maxFee), value);
        if (value.signum() > 0) {
            BigInteger locked = lockedSponsored(from, balance);
            if (locked.signum() > 0 && balance.subtract(need).compareTo(locked) < 0) {
                throw new IllegalStateException("Booster gas STT cannot be spent on payments. Your own deposits left: "
                        + format(balance.subtract(locked).signum() > 0 ? balance.subtract(locked) : BigInteger.ZERO) + " STT. /deposit shows your purse.");
            }
        }
        Lane lane = lanes.computeIfAbsent(fromKey, ignored -> new Lane());
        String hash;
        synchronized (lane.lock) {
            lane.next = nextNonce(lane, from);
            RawTransaction transaction = RawTransaction.createTransaction(chainId, lane.next, gas, to, value, data, priority, maxFee);
            byte[] signed = TransactionEncoder.signMessage(transaction, chainId, credentials);
            EthSendTransaction sent = web3.ethSendRawTransaction(Numeric.toHexString(signed)).send();
            if (sent.hasError() && isNonceError(sent.getError().getMessage())) {
                // Another path (deed, item mint, withdraw) used this purse; resync from the pending count once.
                lane.next = null;
                lane.next = nextNonce(lane, from);
                transaction = RawTransaction.createTransaction(chainId, lane.next, gas, to, value, data, priority, maxFee);
                signed = TransactionEncoder.signMessage(transaction, chainId, credentials);
                sent = web3.ethSendRawTransaction(Numeric.toHexString(signed)).send();
            }
            if (sent.hasError()) {
                String reason = sent.getError().getMessage();
                if (isNonceError(reason)) {
                    lane.next = null;
                }
                throw new IllegalStateException(trim(reason));
            }
            BigInteger sentNonce = lane.next;
            lane.next = lane.next.add(BigInteger.ONE);
            lane.syncAt = System.currentTimeMillis();
            hash = sent.getTransactionHash();
            recordOpen(hash, Numeric.toHexString(signed), from, to, data, sentNonce, gas, maxFee, value, gasKey);
        }
        EventTally.tx(profile, to, null);
        plugin.getLogger().info("Realm sent " + hash + " " + function.getName() + " from " + from);
        return hash;
    }

    // ===== SkySkills (skill XP + collections; chain is the source of truth) =====

    /** Contract creation signed by a logged-in player's purse. Returns {address, hash}. */
    String[] deployFrom(Profile profile, String bytecodeHex) throws Exception {
        if (!canSign(profile)) {
            throw new IllegalStateException("This player is not logged in.");
        }
        String data = bytecodeHex.startsWith("0x") ? bytecodeHex : "0x" + bytecodeHex;
        Credentials credentials = credentials(profile);
        String from = credentials.getAddress();
        BigInteger maxFee = maxFee();
        BigInteger priority = PRIORITY;
        EthEstimateGas estimated = web3.ethEstimateGas(Transaction.createContractTransaction(from, null, null, data)).send();
        if (estimated.hasError()) {
            throw new IllegalStateException(trim(estimated.getError().getMessage()));
        }
        BigInteger gas = estimated.getAmountUsed().multiply(BigInteger.valueOf(12)).divide(BigInteger.TEN);
        if (gas.compareTo(BigInteger.valueOf(30_000_000L)) > 0) {
            throw new IllegalStateException("Deploy needs " + gas + " gas.");
        }
        BigInteger balance = readBalance(from);
        noteFee(gas.multiply(maxFee));
        balance = sponsored(profile, from, balance, gas.multiply(maxFee), gas.multiply(maxFee));
        if (balance.compareTo(gas.multiply(maxFee)) < 0) {
            throw new IllegalStateException("Purse has " + format(balance) + " STT, the deploy needs up to " + format(gas.multiply(maxFee)) + " STT.");
        }
        Lane lane = lanes.computeIfAbsent(from.toLowerCase(Locale.ROOT), ignored -> new Lane());
        String hash;
        synchronized (lane.lock) {
            lane.next = nextNonce(lane, from);
            RawTransaction transaction = RawTransaction.createTransaction(chainId, lane.next, gas, "", BigInteger.ZERO, data, priority, maxFee);
            byte[] signed = TransactionEncoder.signMessage(transaction, chainId, credentials);
            EthSendTransaction sent = web3.ethSendRawTransaction(Numeric.toHexString(signed)).send();
            if (sent.hasError()) {
                lane.next = null;
                throw new IllegalStateException(trim(sent.getError().getMessage()));
            }
            lane.next = lane.next.add(BigInteger.ONE);
            hash = sent.getTransactionHash();
        }
        EventTally.tx(profile, null, "deploy");
        TransactionReceipt receipt = waitReceipt(hash, 240);
        if (receipt == null || !receipt.isStatusOK() || receipt.getContractAddress() == null) {
            throw new IllegalStateException("Deploy " + hash + " did not land with status 1.");
        }
        return new String[]{receipt.getContractAddress(), hash};
    }


    /** SkySkills2.resetProfile(): starts a new profile epoch for msg.sender (skills and collections read 0). */
    static Function resetProfile() {
        return new Function("resetProfile", List.of(), Collections.emptyList());
    }

    /** SkyProfile.resetProfile(island): the solo deed holder wipes the whole island profile. */
    static Function resetIslandProfile(long island) {
        return new Function("resetProfile", List.of(new Uint256(BigInteger.valueOf(island))), Collections.emptyList());
    }

    /** SkyProfile.resetSelf(island): wipes only the caller's own record on their island. */
    static Function resetSelf(long island) {
        return new Function("resetSelf", List.of(new Uint256(BigInteger.valueOf(island))), Collections.emptyList());
    }

    /** SkyProfile.applyXp(island, skills, amounts, collectionIds, collectionAmounts, taskXp). */
    static Function applyXp(long island, int[] skills, long[] amounts, int[] cols, long[] colAmts, long task) {
        List<Uint8> s = new ArrayList<>();
        List<Uint32> a = new ArrayList<>();
        List<Uint16> c = new ArrayList<>();
        List<Uint32> ca = new ArrayList<>();
        for (int i = 0; i < skills.length; i++) {
            s.add(new Uint8(BigInteger.valueOf(skills[i])));
            a.add(new Uint32(BigInteger.valueOf(amounts[i])));
        }
        for (int i = 0; i < cols.length; i++) {
            c.add(new Uint16(BigInteger.valueOf(cols[i])));
            ca.add(new Uint32(BigInteger.valueOf(colAmts[i])));
        }
        return new Function("applyXp", List.of(
                new Uint256(BigInteger.valueOf(island)),
                new DynamicArray<>(Uint8.class, s),
                new DynamicArray<>(Uint32.class, a),
                new DynamicArray<>(Uint16.class, c),
                new DynamicArray<>(Uint32.class, ca),
                new Uint32(BigInteger.valueOf(task))
        ), Collections.emptyList());
    }

    /** One SkyProfile read: era, the member's skills and task XP, the island's shared collections, contract SkyBlock XP. */
    record ProfileView(long epoch, long[] skills, long task, long[] collections, long sbXp) {
    }

    /** SkyProfile.profileOf(island, member, n). Collections padded to SkillChain.COLLECTIONS. */
    ProfileView profileOf(String contract, long island, String member, int n) throws IOException {
        Function function = new Function("profileOf", List.of(new Uint256(BigInteger.valueOf(island)), new Address(member),
                new Uint16(BigInteger.valueOf(n))), Collections.emptyList());
        byte[] data = Numeric.hexStringToByteArray(call(member, contract, function));
        int head = 13 * 32;
        if (data.length < head + 32) {
            throw new IOException("Shannon returned a short profile view.");
        }
        java.util.function.IntFunction<BigInteger> word = i -> new BigInteger(1, Arrays.copyOfRange(data, i * 32, i * 32 + 32));
        long epoch = word.apply(0).longValue();
        long[] skills = new long[SkillChain.SKILLS];
        for (int i = 0; i < SkillChain.SKILLS; i++) {
            skills[i] = word.apply(1 + i).longValue();
        }
        long task = word.apply(10).longValue();
        int offset = word.apply(11).intValue();
        long sbXp = word.apply(12).longValue();
        if (offset + 32 > data.length) {
            throw new IOException("Shannon returned a broken profile view.");
        }
        int length = new BigInteger(1, Arrays.copyOfRange(data, offset, offset + 32)).intValue();
        if (length != n || offset + 32 + 32 * n > data.length) {
            throw new IOException("Shannon returned a broken profile view.");
        }
        long[] cols = new long[SkillChain.COLLECTIONS];
        for (int i = 0; i < n && i < cols.length; i++) {
            int start = offset + 32 + i * 32;
            cols[i] = new BigInteger(1, Arrays.copyOfRange(data, start, start + 32)).longValue();
        }
        return new ProfileView(epoch, skills, task, cols, sbXp);
    }

    static Function applyXp(int[] skills, long[] amounts, int[] cols, long[] colAmts) {
        List<Uint8> s = new ArrayList<>();
        List<Uint32> a = new ArrayList<>();
        List<Uint16> c = new ArrayList<>();
        List<Uint32> ca = new ArrayList<>();
        for (int i = 0; i < skills.length; i++) {
            s.add(new Uint8(BigInteger.valueOf(skills[i])));
            a.add(new Uint32(BigInteger.valueOf(amounts[i])));
        }
        for (int i = 0; i < cols.length; i++) {
            c.add(new Uint16(BigInteger.valueOf(cols[i])));
            ca.add(new Uint32(BigInteger.valueOf(colAmts[i])));
        }
        return new Function("applyXp", List.of(
                new DynamicArray<>(Uint8.class, s),
                new DynamicArray<>(Uint32.class, a),
                new DynamicArray<>(Uint16.class, c),
                new DynamicArray<>(Uint32.class, ca)
        ), Collections.emptyList());
    }

    /** xpOf(player): uint64[9], returned as nine static words. */
    long[] skillsOf(String contract, String player) throws IOException {
        Function function = new Function("xpOf", List.of(new Address(player)), Collections.emptyList());
        byte[] data = Numeric.hexStringToByteArray(call(player, contract, function));
        if (data.length < 32 * SkillChain.SKILLS) {
            throw new IOException("Shannon returned a short skills view.");
        }
        long[] out = new long[SkillChain.SKILLS];
        for (int i = 0; i < SkillChain.SKILLS; i++) {
            out[i] = new BigInteger(1, Arrays.copyOfRange(data, i * 32, i * 32 + 32)).longValue();
        }
        return out;
    }

    /** collectionsOf(player, [0..n-1]) padded to SkillChain.COLLECTIONS. */
    long[] collectionsOf(String contract, String player, int n) throws IOException {
        List<Uint16> ids = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            ids.add(new Uint16(BigInteger.valueOf(i)));
        }
        Function function = new Function("collectionsOf", List.of(new Address(player), new DynamicArray<>(Uint16.class, ids)), Collections.emptyList());
        byte[] data = Numeric.hexStringToByteArray(call(player, contract, function));
        if (data.length < 64) {
            throw new IOException("Shannon returned a short collections view.");
        }
        int offset = new BigInteger(1, Arrays.copyOfRange(data, 0, 32)).intValue();
        int length = new BigInteger(1, Arrays.copyOfRange(data, offset, offset + 32)).intValue();
        if (length != n || offset + 32 + 32 * n > data.length) {
            throw new IOException("Shannon returned a broken collections view.");
        }
        long[] out = new long[SkillChain.COLLECTIONS];
        for (int i = 0; i < n && i < out.length; i++) {
            int start = offset + 32 + i * 32;
            out[i] = new BigInteger(1, Arrays.copyOfRange(data, start, start + 32)).longValue();
        }
        return out;
    }

    private static String format(BigInteger wei) {
        return Convert.fromWei(new BigDecimal(wei), Convert.Unit.ETHER).stripTrailingZeros().toPlainString();
    }

    // ===== Booster Cookie: gas sponsorship (Shannon) and the SOMI payment (mainnet) =====

    private volatile Credentials sponsor;

    /** The admin wallet (secrets.yml admin-key), loaded once; the key is never logged. Null when it is missing. */
    private Credentials sponsorCredentials() {
        Credentials made = sponsor;
        if (made != null) {
            return made;
        }
        String key = YamlConfiguration.loadConfiguration(secretsFile).getString("admin-key", "");
        if (key == null || !key.trim().matches("(?i)(0x)?[0-9a-f]{64}")) {
            plugin.getLogger().warning("Gas sponsor: secrets.yml has no admin-key; Booster Cookie gas is not paid.");
            return null;
        }
        made = Credentials.create(key.trim());
        sponsor = made;
        plugin.getLogger().info("Gas sponsor wallet " + made.getAddress());
        return made;
    }

    /**
     * Booster Cookie holders: when the purse is short only by gas, the admin wallet sends STT first. There is no daily
     * cap and no throttle: every Booster is topped up the same way and signs at the same rate as any other player.
     * The topped-up STT is recorded as locked: it pays gas but /withdraw and value payments can never spend it
     * (see lockedSponsored). The value of a write (bids, fees) is never sponsored. Returns the balance to use.
     */
    /** Online profile for this purse, so a rebroadcast can request a Booster Cookie top-up. */
    private Profile profileForWallet(String wallet) {
        if (wallet == null || wallet.isBlank()) {
            return null;
        }
        String key = wallet.toLowerCase(Locale.ROOT);
        for (Player player : plugin.getServer().getOnlinePlayers()) {
            Profile profile = plugin.profiles().get(player.getUniqueId());
            if (profile != null && profile.wallet != null && key.equals(profile.wallet.toLowerCase(Locale.ROOT))) {
                return profile;
            }
        }
        return null;
    }

    /** Top up a cookie purse so a vanished raw tx can be rebroadcast. True when the balance now covers that fee. */
    private boolean topUpForRebroadcast(OpenTx open) {
        if (open == null || open.from == null) {
            return false;
        }
        Profile profile = profileForWallet(open.from);
        if (profile == null) {
            return false;
        }
        try {
            BigInteger fee = open.fee();
            BigInteger before = readBalance(open.from);
            BigInteger after = sponsored(profile, open.from, before, fee, fee);
            return after != null && after.compareTo(fee) >= 0;
        } catch (Exception exception) {
            plugin.getLogger().warning("Gas sponsor for rebroadcast of " + open.hash + " failed: " + exception.getMessage());
            return false;
        }
    }

    private BigInteger sponsored(Profile profile, String from, BigInteger balance, BigInteger need, BigInteger gasPart) {
        BigInteger target = need.max(typicalBagFee(from).multiply(BigInteger.valueOf(12L))).max(cookieGasReserve());
        if (plugin.cookies() == null || !plugin.cookies().active(profile)) {
            return balance;
        }
        if (balance.compareTo(need) >= 0 && balance.compareTo(target) >= 0) {
            return balance;
        }
        BigInteger missing = target.max(need).subtract(balance);
        String key = sponsorKey(from);
        if (!plugin.getConfig().getBoolean("cookie.sponsor-exported-keys", false) && keyLeftServer(from)) {
            return balance;
        }
        Object lock = topUpLocks.computeIfAbsent(key, ignored -> new Object());
        synchronized (lock) {
            try {
                // A write on another thread may have topped this purse up while we waited for the lock.
                BigInteger fresh = readBalance(from);
                if (fresh.compareTo(need) >= 0 && fresh.compareTo(target) >= 0) {
                    return fresh;
                }
                missing = target.max(need).subtract(fresh);
                // Refill to the cookie gas reserve (12 in-flight writes at the 3M cap, at least 0.3 STT), never under the configured float.
                BigInteger topUp = sponsorTopUpWei().max(target).max(need.shiftLeft(3)).max(missing);
                Credentials admin = sponsorCredentials();
                if (admin == null) {
                    return fresh;
                }
                String payer = admin.getAddress();
                BigInteger gas = transferGas(payer, from, topUp);
                BigInteger maxFee = maxFee();
                Lane lane = lanes.computeIfAbsent(payer.toLowerCase(Locale.ROOT), ignored -> new Lane());
                String hash;
                synchronized (lane.lock) {
                    BigInteger nonce = nextNonce(lane, payer);
                    RawTransaction transaction = RawTransaction.createEtherTransaction(chainId, nonce, gas, from, topUp, PRIORITY, maxFee);
                    EthSendTransaction sent = web3.ethSendRawTransaction(Numeric.toHexString(TransactionEncoder.signMessage(transaction, chainId, admin))).send();
                    if (sent.hasError()) {
                        if (isNonceError(sent.getError().getMessage())) {
                            lane.next = null;
                        }
                        throw new IllegalStateException(trim(sent.getError().getMessage()));
                    }
                    lane.next = nonce.add(BigInteger.ONE);
                    lane.syncAt = System.currentTimeMillis();
                    hash = sent.getTransactionHash();
                }
                TransactionReceipt receipt = waitForReceipt(hash);
                if (receipt == null || !receipt.isStatusOK()) {
                    throw new IllegalStateException("top-up " + hash + " did not land");
                }
                noteSponsor(from, topUp);
                plugin.getLogger().info("Gas sponsor: " + format(topUp) + " STT to " + from + " (Booster Cookie) " + hash);
                return readBalance(from);
            } catch (Exception exception) {
                String why = String.valueOf(exception.getMessage()).toLowerCase(Locale.ROOT);
                if (why.contains("insufficient funds") || why.contains("insufficient balance")) {
                    sponsorDryAt = System.currentTimeMillis();
                    sponsorCheckAt = 0L;
                }
                plugin.getLogger().warning("Gas sponsor failed for " + from + ": " + exception.getMessage());
                return balance;
            }
        }
    }

    /** Last time a top-up failed because the sponsor wallet had too little STT (ms). */
    private volatile long sponsorDryAt;
    private volatile long sponsorCheckAt;
    private volatile boolean sponsorFunded = true;

    /**
     * True while the sponsor wallet can still pay a Booster top-up: an admin key is set, no top-up failed for lack of
     * funds in the last minute, and its balance covers one refill to the gas reserve plus the transfer gas. The
     * balance is read at most every 15 s. Blocking (it reads the chain): call it off the main thread.
     */
    boolean sponsorCanTopUp() {
        long now = System.currentTimeMillis();
        if (now - sponsorDryAt < 60_000L) {
            return false;
        }
        if (now - sponsorCheckAt < 15_000L) {
            return sponsorFunded;
        }
        Credentials admin = sponsorCredentials();
        boolean funded;
        if (admin == null) {
            funded = false;
        } else {
            try {
                BigInteger need = sponsorTopUpWei().max(cookieGasReserve()).add(GAS_CAP.multiply(maxFee()));
                funded = readBalance(admin.getAddress()).compareTo(need) >= 0;
            } catch (Exception exception) {
                funded = sponsorFunded; // keep the last answer through a read error
            }
        }
        sponsorFunded = funded;
        sponsorCheckAt = now;
        return funded;
    }

    /** True when the sponsor would refill this Booster purse now (it skips purses whose key left the server). */
    boolean sponsorCovers(Profile profile) {
        if (profile == null || profile.wallet == null || plugin.cookies() == null || !plugin.cookies().active(profile)) {
            return false;
        }
        if (!plugin.getConfig().getBoolean("cookie.sponsor-exported-keys", false) && keyLeftServer(profile.wallet)) {
            return false;
        }
        return sponsorCanTopUp();
    }

    /** Gas for one ordinary SkyWord write at the 3M cap and the current max fee. */
    BigInteger oneWriteFee() {
        return GAS_CAP.multiply(maxFee());
    }

    /** Gas for one writeGear mint at the 7M cap and the current max fee. requireReserved uses the signed limit. */
    BigInteger gearMintWriteFee() {
        return GEAR_MINT_GAS_CAP.multiply(maxFee());
    }

    /** True when SkyKeys says this purse's key was exported (one cached chain read). */
    private boolean keyLeftServer(String wallet) {
        String key = wallet.toLowerCase(Locale.ROOT);
        Boolean known = exportedCache.get(key);
        if (known != null) {
            return known;
        }
        try {
            if (keysContract().isBlank()) {
                return false;
            }
            boolean exported = keyExportedOnchain(wallet);
            exportedCache.put(key, exported);
            exportedAt.put(key, System.currentTimeMillis());
            return exported;
        } catch (Exception exception) {
            return false;
        }
    }

    /**
     * Booster Cookie gas reserve: below this the purse is refilled from the sponsor wallet. It is the larger of
     * cookie.gas-reserve-stt (default 0.3 STT) and 12 in-flight writes at the 3M gas cap and the current max fee
     * (about 0.27 STT at 7.5 gwei), so a full pipeline of cap-sized bag writes never runs dry. Only cookie holders
     * are ever topped up; the game server never calls the public faucet.
     */
    BigInteger cookieGasReserve() {
        BigInteger pipeline = GAS_CAP.multiply(maxFee()).multiply(BigInteger.valueOf(12L));
        BigInteger floor;
        try {
            floor = Convert.toWei(new BigDecimal(plugin.getConfig().getString("cookie.gas-reserve-stt", "0.3").trim()), Convert.Unit.ETHER).toBigInteger();
        } catch (Exception exception) {
            floor = new BigInteger("300000000000000000");
        }
        if (floor.signum() <= 0) {
            floor = new BigInteger("300000000000000000");
        }
        return pipeline.max(floor);
    }

    private BigInteger sponsorTopUpWei() {
        try {
            BigInteger configured = Convert.toWei(new BigDecimal(plugin.getConfig().getString("cookie.sponsor-topup-stt", "0.1").trim()), Convert.Unit.ETHER).toBigInteger();
            return configured.signum() > 0 ? configured : new BigInteger("100000000000000000");
        } catch (Exception exception) {
            return new BigInteger("100000000000000000");
        }
    }

    private String sponsorKey(String from) {
        return from == null ? "" : from.trim().toLowerCase(Locale.ROOT);
    }

    /** Sponsored STT still in this purse. Gas spends it first, so it never exceeds the balance. */
    BigInteger lockedSponsored(String from, BigInteger balance) {
        clampLocked(from, balance);
        BigInteger locked = sponsorLocked.get(sponsorKey(from));
        return locked == null ? BigInteger.ZERO : locked;
    }

    private void clampLocked(String from, BigInteger balance) {
        String key = sponsorKey(from);
        BigInteger locked = sponsorLocked.get(key);
        if (locked == null || balance == null || locked.compareTo(balance) <= 0) {
            return;
        }
        synchronized (sponsorLock) {
            BigInteger now = sponsorLocked.get(key);
            if (now != null && now.compareTo(balance) > 0) {
                if (balance.signum() <= 0) {
                    sponsorLocked.remove(key);
                } else {
                    sponsorLocked.put(key, balance);
                }
                lockedDirty = true;
            }
        }
    }

    private volatile boolean lockedDirty;

    private void noteSponsor(String from, BigInteger wei) {
        if (from == null || wei == null || wei.signum() <= 0) {
            return;
        }
        synchronized (sponsorLock) {
            sponsorLocked.merge(sponsorKey(from), wei, BigInteger::add);
        }
        saveSponsorLocked();
    }

    private void loadSponsorLog() {
        if (sponsorFile == null || !sponsorFile.isFile()) {
            return;
        }
        try {
            JsonObject root = JsonParser.parseString(Files.readString(sponsorFile.toPath(), StandardCharsets.UTF_8)).getAsJsonObject();
            synchronized (sponsorLock) {
                sponsorLocked.clear();
                for (var e : root.entrySet()) {
                    try {
                        BigInteger wei = new BigInteger(e.getValue().getAsString());
                        if (wei.signum() > 0) {
                            sponsorLocked.put(e.getKey().toLowerCase(Locale.ROOT), wei);
                        }
                    } catch (RuntimeException ignored) {
                        // Skip a malformed row.
                    }
                }
            }
            plugin.getLogger().info("Gas sponsor: " + sponsorLocked.size() + " purse(s) hold sponsored STT that cannot be withdrawn.");
        } catch (Exception exception) {
            plugin.getLogger().warning("Could not read sponsor-locked.json (" + exception.getMessage() + "); sponsored STT already in purses is treated as withdrawable.");
        }
    }

    private void saveSponsorLocked() {
        if (sponsorFile == null) {
            return;
        }
        JsonObject root = new JsonObject();
        synchronized (sponsorLock) {
            for (var e : sponsorLocked.entrySet()) {
                root.addProperty(e.getKey(), e.getValue().toString());
            }
            lockedDirty = false;
        }
        try {
            File tmp = new File(sponsorFile.getPath() + ".tmp");
            Files.writeString(tmp.toPath(), root.toString(), StandardCharsets.UTF_8);
            Files.move(tmp.toPath(), sponsorFile.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (Exception exception) {
            try {
                Files.writeString(sponsorFile.toPath(), root.toString(), StandardCharsets.UTF_8);
            } catch (Exception ignored) {
                plugin.getLogger().warning("Could not save sponsor-locked.json: " + exception.getMessage());
            }
        }
    }

    /** Player text for a purse that cannot cover a mainnet payment plus a plain transfer's network fee. */
    static String shortSomi(BigInteger balance, BigInteger least) {
        BigDecimal have = Convert.fromWei(new BigDecimal(balance == null ? BigInteger.ZERO : balance), Convert.Unit.ETHER)
                .setScale(4, java.math.RoundingMode.DOWN).stripTrailingZeros();
        BigDecimal need = Convert.fromWei(new BigDecimal(least), Convert.Unit.ETHER)
                .setScale(4, java.math.RoundingMode.CEILING).stripTrailingZeros();
        return "not enough SOMI. Your purse on Somnia mainnet has " + have.toPlainString() + " SOMI and this needs about "
                + need.toPlainString() + " SOMI (price plus network fee). /cookie address shows where to send SOMI.";
    }

    /** A plain SOMI transfer on Somnia mainnet signed by the player's own purse key (same address as on Shannon). */
    String mainnetPay(Profile profile, Web3j main, long mainChainId, String to, BigInteger value) throws Exception {
        return mainnetPay(profile, main, mainChainId, to, value, null);
    }

    /**
     * Same as above; {@code beforeSend} gets the transaction hash (computed from the signed bytes) before it is
     * broadcast, so a crash or restart between sending and recording cannot lose a paid purchase.
     */
    String mainnetPay(Profile profile, Web3j main, long mainChainId, String to, BigInteger value,
                      java.util.function.Consumer<String> beforeSend) throws Exception {
        Credentials credentials = credentials(profile);
        String from = credentials.getAddress();
        // Balance first: with too little SOMI the node's estimate only answers "execution reverted".
        BigInteger price = main.ethGasPrice().send().getGasPrice();
        if (price == null || price.compareTo(FEE_FLOOR) < 0) {
            price = FEE_FLOOR;
        }
        BigInteger balance = main.ethGetBalance(from, DefaultBlockParameterName.LATEST).send().getBalance();
        BigInteger least = value.add(BigInteger.valueOf(25_200L).multiply(price)); // 21000 gas * 1.2
        if (balance == null || balance.compareTo(least) < 0) {
            throw new IllegalStateException(shortSomi(balance, least));
        }
        EthEstimateGas estimated = main.ethEstimateGas(new Transaction(from, null, null, null, to, value, null)).send();
        if (estimated.hasError() || estimated.getAmountUsed() == null || estimated.getAmountUsed().signum() <= 0) {
            String why = estimated.hasError() ? trim(estimated.getError().getMessage()) : "no estimate";
            String low = why.toLowerCase(Locale.ROOT);
            if (low.contains("insufficient") || low.contains("reverted")) {
                throw new IllegalStateException(shortSomi(balance, least));
            }
            throw new IllegalStateException(why + ".");
        }
        BigInteger gas = estimated.getAmountUsed().multiply(BigInteger.valueOf(12)).divide(BigInteger.TEN);
        BigInteger need = value.add(gas.multiply(price));
        if (balance.compareTo(need) < 0) {
            throw new IllegalStateException("your mainnet purse has " + format(balance) + " SOMI, this needs " + format(value)
                    + " SOMI plus up to " + format(gas.multiply(price)) + " SOMI network fee. /cookie address shows where to send SOMI.");
        }
        BigInteger nonce = main.ethGetTransactionCount(from, DefaultBlockParameterName.PENDING).send().getTransactionCount();
        RawTransaction transaction = RawTransaction.createEtherTransaction(nonce, price, gas, to, value);
        byte[] signed = TransactionEncoder.signMessage(transaction, mainChainId, credentials);
        if (beforeSend != null) {
            beforeSend.accept(Numeric.toHexString(org.web3j.crypto.Hash.sha3(signed)));
        }
        EthSendTransaction sent = main.ethSendRawTransaction(Numeric.toHexString(signed)).send();
        if (sent.hasError()) {
            throw new IllegalStateException(trim(sent.getError().getMessage()));
        }
        plugin.getLogger().info("Cookie payment sent on mainnet " + sent.getTransactionHash() + " from " + from + " to " + to + " value " + format(value));
        return sent.getTransactionHash();
    }
}
