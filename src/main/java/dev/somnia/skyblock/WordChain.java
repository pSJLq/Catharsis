package dev.somnia.skyblock;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.block.Container;
import org.bukkit.entity.ArmorStand;
import org.bukkit.entity.Entity;
import org.bukkit.entity.ItemFrame;
import org.bukkit.entity.LeashHitch;
import org.bukkit.block.data.Ageable;
import org.bukkit.block.data.BlockData;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockBurnEvent;
import org.bukkit.event.block.BlockCookEvent;
import org.bukkit.event.block.BlockDispenseEvent;
import org.bukkit.event.block.BlockExplodeEvent;
import org.bukkit.event.block.BlockFadeEvent;
import org.bukkit.event.block.BlockFromToEvent;
import org.bukkit.event.block.BlockPistonExtendEvent;
import org.bukkit.event.block.BlockPistonRetractEvent;
import org.bukkit.event.block.LeavesDecayEvent;
import org.bukkit.event.block.BlockPhysicsEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.block.CrafterCraftEvent;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.entity.EntityDropItemEvent;
import org.bukkit.event.entity.EntityExplodeEvent;
import org.bukkit.event.entity.EntityUnleashEvent;
import org.bukkit.event.hanging.HangingBreakEvent;
import org.bukkit.event.inventory.CraftItemEvent;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryCloseEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.event.inventory.InventoryMoveItemEvent;
import org.bukkit.event.inventory.InventoryType;
import org.bukkit.event.inventory.PrepareItemCraftEvent;
import org.bukkit.event.player.PlayerArmorStandManipulateEvent;
import org.bukkit.event.player.PlayerBucketEmptyEvent;
import org.bukkit.event.player.PlayerBucketFillEvent;
import org.bukkit.event.player.PlayerDropItemEvent;
import org.bukkit.event.player.PlayerHarvestBlockEvent;
import org.bukkit.event.player.PlayerInteractAtEntityEvent;
import org.bukkit.event.player.PlayerInteractEntityEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerSwapHandItemsEvent;
import org.bukkit.event.player.PlayerTakeLecternBookEvent;
import org.bukkit.event.vehicle.VehicleDestroyEvent;
import io.papermc.paper.event.entity.EntityFertilizeEggEvent;
import io.papermc.paper.event.player.PlayerItemFrameChangeEvent;
import org.bukkit.inventory.CraftingInventory;
import org.bukkit.inventory.EntityEquipment;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.RecipeChoice;
import org.bukkit.inventory.ShapelessRecipe;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.potion.PotionEffect;
import org.bukkit.potion.PotionEffectType;
import io.papermc.paper.entity.Leashable;
import org.web3j.abi.EventEncoder;
import org.web3j.abi.TypeReference;
import org.web3j.abi.datatypes.Address;
import org.web3j.abi.datatypes.Event;
import org.web3j.abi.datatypes.generated.Uint256;
import org.web3j.abi.datatypes.generated.Uint8;
import org.web3j.protocol.core.methods.response.Log;
import org.web3j.protocol.core.methods.response.TransactionReceipt;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * The chain is the inventory. Breaks, places, and the sword move immediately.
 * A failed receipt puts the block, the items, and the player back.
 * One write carries at most eight dirty slots. Mana is the combat word, not a tick loop.
 */
final class WordChain implements Listener {
    static final int COBBLE = 1851776868;
    private static final int BAG = HoldItems.BAG;
    /** Hotbar slot 9 (index 8): the SkyBlock Menu star. Reserved, never item data on chain. */
    static final int STAR = SbMenu.STAR_SLOT;
    private static final int MAX_MANA = 100;
    private static final int MANA_COST = 45;
    private static final BigInteger ZERO = BigInteger.ZERO;
    private static final BigInteger MASK16 = BigInteger.ONE.shiftLeft(16).subtract(BigInteger.ONE);
    private static final BigInteger MASK32 = BigInteger.ONE.shiftLeft(32).subtract(BigInteger.ONE);
    private static final BigInteger MASK64 = BigInteger.ONE.shiftLeft(64).subtract(BigInteger.ONE);
    private static final BigInteger MASK160 = BigInteger.ONE.shiftLeft(160).subtract(BigInteger.ONE);

    private final SomniaSkyblockPlugin plugin;
    private final Map<UUID, Seat> seats = new ConcurrentHashMap<>();
    /** Drop key (Q / Ctrl+Q) or cursor drop in an open inventory: {source bag slot or -1, tick}. The drop event that follows in the same tick uses it instead of the held slot. */
    private final Map<UUID, int[]> clickDrops = new ConcurrentHashMap<>();
    private final Set<Long> placed = ConcurrentHashMap.newKeySet();
    private final Set<UUID> painting = ConcurrentHashMap.newKeySet();
    /** Ender-chest snapshots to restore on the next login if the write rolled back while the player was offline. */
    private final Map<UUID, ItemStack[]> pendingEnder = new ConcurrentHashMap<>();
    /** Set while a rollback removes a leash, so the knot does not drop a second lead. */
    private boolean suppressLeadDrop;
    /** Set while a rollback takes a chest, saddle or body piece off a mob, so that piece is not dropped as well. */
    private boolean suppressCarrierDrop;
    private final String forgedTopic;
    private static final EquipmentSlot[] STAND_SLOTS = {
            EquipmentSlot.HEAD, EquipmentSlot.CHEST, EquipmentSlot.LEGS, EquipmentSlot.FEET, EquipmentSlot.HAND, EquipmentSlot.OFF_HAND
    };

    WordChain(SomniaSkyblockPlugin plugin) {
        this.plugin = plugin;
        this.forgedTopic = EventEncoder.encode(new Event("Forged", Arrays.asList(
                new TypeReference<Address>(true) {
                },
                new TypeReference<Uint256>(true) {
                },
                new TypeReference<Uint8>() {
                }
        )));
    }

    /**
     * Blocks players placed on islands give no Skill XP or collection when broken. The set used to live only in
     * memory, so after every restart placed blocks counted as natural ones (place, wait for a restart, break: free
     * XP and event score). It is kept in words/placed.bin now: loaded at start, saved every 5 minutes and at stop.
     */
    private java.io.File placedFile() {
        return new java.io.File(plugin.getDataFolder(), "words/placed.bin");
    }

    private void loadPlaced() {
        java.io.File file = placedFile();
        if (!file.isFile()) {
            return;
        }
        try (java.io.DataInputStream in = new java.io.DataInputStream(new java.io.BufferedInputStream(new java.io.FileInputStream(file)))) {
            int n = in.readInt();
            for (int i = 0; i < n; i++) {
                placed.add(in.readLong());
            }
            plugin.getLogger().info("Placed blocks loaded: " + n);
        } catch (java.io.IOException exception) {
            plugin.getLogger().warning("Could not read " + file + ": " + exception.getMessage());
        }
    }

    private void savePlaced() {
        long[] keys = placed.stream().mapToLong(Long::longValue).toArray();
        java.io.File file = placedFile();
        java.io.File tmp = new java.io.File(file.getPath() + ".tmp");
        try {
            file.getParentFile().mkdirs();
            try (java.io.DataOutputStream out = new java.io.DataOutputStream(new java.io.BufferedOutputStream(new java.io.FileOutputStream(tmp)))) {
                out.writeInt(keys.length);
                for (long k : keys) {
                    out.writeLong(k);
                }
            }
            java.nio.file.Files.move(tmp.toPath(), file.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        } catch (java.io.IOException exception) {
            plugin.getLogger().warning("Could not save " + file + ": " + exception.getMessage());
        }
    }

    /**
     * Unique items (SkyGear tokens) that an earlier build only hid after a drop (words/dropped-gear.yml, per purse).
     * They are still owned on chain, so login puts them back now and tells the player once, so they can be destroyed
     * for real (drop + confirm sends them to the dead address). Entries leave the list when they are restored.
     */
    private final Map<String, Set<Long>> droppedGear = new java.util.concurrent.ConcurrentHashMap<>();

    private java.io.File droppedFile() {
        return new java.io.File(plugin.getDataFolder(), "words/dropped-gear.yml");
    }

    private void loadDropped() {
        java.io.File file = droppedFile();
        if (!file.isFile()) {
            return;
        }
        org.bukkit.configuration.file.YamlConfiguration yaml = org.bukkit.configuration.file.YamlConfiguration.loadConfiguration(file);
        int n = 0;
        for (String wallet : yaml.getKeys(false)) {
            Set<Long> set = java.util.concurrent.ConcurrentHashMap.newKeySet();
            for (Long serial : yaml.getLongList(wallet)) {
                set.add(serial);
                n++;
            }
            droppedGear.put(wallet.toLowerCase(java.util.Locale.ROOT), set);
        }
        plugin.getLogger().info("Dropped unique items loaded: " + n);
    }

    private synchronized void saveDropped() {
        org.bukkit.configuration.file.YamlConfiguration yaml = new org.bukkit.configuration.file.YamlConfiguration();
        for (Map.Entry<String, Set<Long>> entry : droppedGear.entrySet()) {
            if (!entry.getValue().isEmpty()) {
                yaml.set(entry.getKey(), new ArrayList<>(entry.getValue()));
            }
        }
        java.io.File file = droppedFile();
        java.io.File tmp = new java.io.File(file.getPath() + ".tmp");
        try {
            file.getParentFile().mkdirs();
            yaml.save(tmp);
            java.nio.file.Files.move(tmp.toPath(), file.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        } catch (java.io.IOException exception) {
            plugin.getLogger().warning("Could not save " + file + ": " + exception.getMessage());
        }
    }

    /** Serials from the old hidden list that came back in this login; they leave the list. */
    private List<Long> takeHidden(String wallet, List<BigInteger> orphans) {
        Set<Long> set = wallet == null ? null : droppedGear.get(wallet.toLowerCase(java.util.Locale.ROOT));
        List<Long> back = new ArrayList<>();
        if (set == null || set.isEmpty() || orphans == null) {
            return back;
        }
        for (BigInteger word : orphans) {
            if (isGear(word) && set.remove(serial(word))) {
                back.add(serial(word));
            }
        }
        if (!back.isEmpty()) {
            saveDropped();
        }
        return back;
    }

    static final String DEAD = "0x000000000000000000000000000000000000dEaD";

    /** Bag slot that already holds this signed unique item, or -1. */
    private int signedSlot(Seat seat, long serial, boolean blade) {
        for (int s = 0; s < BAG; s++) {
            if (s == STAR) {
                continue;
            }
            BigInteger word = seat.words[s];
            if (blade ? isAotv(word) && serial(word) == serial : isGear(word) && serial(word) == serial) {
                return s;
            }
        }
        return -1;
    }

    /**
     * Destroys a unique item for good: SkyWord3.withdrawNft (Voidstep Blade, Aotv2) or SkyWord3.withdrawGear (SkyGear2)
     * moves it out of the bag, unlocks it and transfers it to 0x...dEaD, where no key can ever move it again. Neither
     * Aotv2 nor SkyWord3 has a burn, so this is the burn the live contracts support. Server-attested like /withdraw.
     */
    private boolean destroyItem(Player player, int slot, long serial, boolean blade, String name) {
        Seat seat = seats.get(player.getUniqueId());
        if (plugin.hold().offchain(player) || seat == null || !seat.loaded) {
            tell(player, "The chain inventory is still loading.", NamedTextColor.RED);
            return false;
        }
        if (busy(player)) {
            tell(player, "A signature is already in flight. Try again in a moment.", NamedTextColor.YELLOW);
            return false;
        }
        ItemStack live = player.getInventory().getItem(slot);
        Long liveSerial = blade ? swordSerial(live) : gearSerial(live);
        BigInteger word = seat.words[slot];
        boolean signed = blade ? isAotv(word) && serial(word) == serial : isGear(word) && serial(word) == serial;
        if (liveSerial == null || liveSerial != serial || !signed) {
            tell(player, "That item moved or is not signed into its slot yet. Try again in a moment.", NamedTextColor.RED);
            return false;
        }
        Profile profile = plugin.profiles().get(player.getUniqueId());
        if (plugin.wallets().shortOnGas(profile)) {
            tellGas(player);
            return false;
        }
        seat.bagBusy = true;
        tell(player, "Destroying " + name + " #" + serial + ".", NamedTextColor.GRAY);
        UUID id = player.getUniqueId();
        plugin.getServer().getScheduler().runTaskAsynchronously(plugin, () -> {
            Exception failure = null;
            TransactionReceipt receipt = null;
            try {
                receipt = blade ? plugin.wallets().withdrawNft(profile, slot, DEAD) : plugin.wallets().withdrawGear(profile, slot, DEAD);
            } catch (Exception exception) {
                failure = exception;
            }
            Exception error = failure;
            String hash = receipt == null ? null : receipt.getTransactionHash();
            plugin.getServer().getScheduler().runTask(plugin, () -> {
                Seat now = seats.get(id);
                if (now == null) {
                    return;
                }
                now.bagBusy = false;
                Player online = plugin.getServer().getPlayer(id);
                if (error != null) {
                    if (online != null) {
                        tell(online, noGas(error) ? "Not enough STT for gas, use /deposit." : "Not destroyed, you still have it: " + blame(error), NamedTextColor.RED);
                    }
                    return;
                }
                now.words[slot] = ZERO;
                plugin.getLogger().info("Destroyed " + (blade ? "Voidstep Blade" : "SkyGear") + " #" + serial + " of " + profile.wallet + " (sent to the dead address) " + hash);
                if (online != null) {
                    ItemStack held = online.getInventory().getItem(slot);
                    Long still = blade ? swordSerial(held) : gearSerial(held);
                    if (still != null && still == serial) {
                        online.getInventory().setItem(slot, null);
                    } else {
                        paint(online, now.words);
                    }
                    online.sendMessage(plugin.realm().txLine(name + " #" + serial + " is gone.", hash));
                }
                if (online != null && (now.again || now.trustLocal || !now.breaks.isEmpty() || now.trusted != null)) {
                    schedule(online);
                }
            });
        });
        return true;
    }

    void start() {
        loadPlaced();
        loadDropped();
        plugin.getServer().getScheduler().runTaskTimerAsynchronously(plugin, this::savePlaced, 20L * 300, 20L * 300);
        plugin.getServer().getScheduler().runTaskTimer(plugin, this::tickMana, 20L, 20L);
        NamespacedKey key = recipeKey();
        if (Bukkit.getRecipe(key) == null) {
            ShapelessRecipe recipe = new ShapelessRecipe(key, voidResult());
            recipe.addIngredient(new RecipeChoice.MaterialChoice(Material.COBBLESTONE)); // cobble carries SkyBlock lore now
            Bukkit.addRecipe(recipe);
        }
    }

    void stop() {
        savePlaced();
        Bukkit.removeRecipe(recipeKey());
        // A hub break still waiting for its signature holds a bedrock/sprout placeholder: put the resource back
        // so the hub never keeps a stray placeholder outside the regen timers.
        for (Seat seat : seats.values()) {
            for (PendingBreak pending : seat.breaks) {
                if (pending.placeholder) {
                    restoreBlock(pending.location, pending.rollback);
                }
            }
        }
    }

    void login(Player player, boolean fromCreative) {
        UUID id = player.getUniqueId();
        Seat seat = seats.computeIfAbsent(id, ignored -> new Seat());
        Profile profile = plugin.profiles().get(id);
        plugin.wallets().ensure(profile);
        plugin.getServer().getScheduler().runTaskAsynchronously(plugin, () -> {
            BigInteger[] words;
            BigInteger combat;
            List<BigInteger> orphans;
            try {
                words = plugin.wallets().wordsOf(profile.wallet);
                combat = plugin.wallets().combatOf(profile.wallet);
                orphans = orphanWords(profile.wallet, words);
                try {
                    plugin.wallets().balanceWei(profile.wallet);
                } catch (Exception ignored) {
                    // Gate stays optimistic until a later balance read.
                }
            } catch (Exception exception) {
                plugin.getServer().getScheduler().runTask(plugin, () -> loginFailed(player, fromCreative, exception));
                return;
            }
            plugin.getServer().getScheduler().runTask(plugin, () -> loginLanded(player, fromCreative, words, combat, orphans));
        });
    }

    /** Most serials one login scans for owned NFTs that are missing from the bag (only when the counts disagree). */
    private static final int ORPHAN_SCAN = 4096;

    /**
     * The game follows the chain: SkyGear tokens and Voidstep Blades that the purse owns and that are still locked
     * in the game, but sit in no bag slot (for example after an earlier login dropped them), come back on login.
     * Scans serials only when the purse holds more of a collection than the bag shows.
     */
    private List<BigInteger> orphanWords(String wallet, BigInteger[] words) {
        List<BigInteger> out = new ArrayList<>();
        try {
            String gear = plugin.wallets().gearContract();
            if (gear != null && gear.length() >= 42) {
                Set<Long> placed = new HashSet<>();
                for (BigInteger word : words) {
                    if (isGear(word) && serial(word) > 0) {
                        placed.add(serial(word));
                    }
                }
                if (plugin.wallets().nftBalance(gear, wallet) > placed.size()) {
                    for (long serial : plugin.wallets().lockedSerials(gear, wallet, ORPHAN_SCAN)) {
                        if (placed.contains(serial)) {
                            continue;
                        }
                        int item = plugin.wallets().gearItem(serial);
                        if (item != 0) {
                            out.add(gearWord(serial, item));
                        }
                    }
                }
            }
            String aotv = plugin.wallets().aotvContract();
            if (aotv != null && aotv.length() >= 42) {
                Set<Long> placed = new HashSet<>();
                for (BigInteger word : words) {
                    if (isAotv(word)) {
                        placed.add(serial(word));
                    }
                }
                if (plugin.wallets().nftBalance(aotv, wallet) > placed.size()) {
                    for (long serial : plugin.wallets().lockedSerials(aotv, wallet, ORPHAN_SCAN)) {
                        if (!placed.contains(serial)) {
                            out.add(aotvWord(serial));
                        }
                    }
                }
            }
        } catch (Exception exception) {
            plugin.getLogger().warning("Owned NFT check failed for " + wallet + ": " + exception.getMessage());
        }
        return out;
    }

    /** Waiting callbacks for a Blacksmith blade craft: true once the blade is signed, false if it was not. */
    private final Map<UUID, java.util.function.Consumer<Boolean>> craftHooks = new java.util.concurrent.ConcurrentHashMap<>();

    /** The one-cobblestone sign is a /dev test shortcut now; players forge the blade at the Blacksmith. */
    boolean devCraft(Player player) {
        return plugin.auth() != null && plugin.auth().isDev(player);
    }

    boolean craftVoid(Player player) {
        if (!devCraft(player)) {
            tell(player, "The Voidstep Blade is forged at the Blacksmith in the Hub.", NamedTextColor.YELLOW);
            return false;
        }
        return forgeVoid(player, null);
    }

    /**
     * Signs SkyWord3.craft: one cobblestone in the bag becomes a new Voidstep Blade. {@code done} (may be null) runs
     * once when the craft landed (true) or failed (false). Returns false when nothing was sent (done is not run).
     */
    boolean forgeVoid(Player player, java.util.function.Consumer<Boolean> done) {
        if (plugin.hold().offchain(player)) {
            tell(player, "Creative mode does not sign crafts. /gamemode 0 restores the chain inventory.", NamedTextColor.RED);
            return false;
        }
        Seat seat = seats.get(player.getUniqueId());
        if (seat == null || !seat.loaded) {
            tell(player, "The chain inventory is still loading.", NamedTextColor.RED);
            return false;
        }
        if (busy(player)) {
            tell(player, "A signature is already in flight.", NamedTextColor.YELLOW);
            return false;
        }
        BigInteger[] base = base(seat);
        int from = cobbleSlot(seat.words);
        if (from < 0) {
            tell(player, "You need cobblestone in the signed inventory.", NamedTextColor.RED);
            return false;
        }
        int have = count(seat.words[from]);
        int to = have == 1 ? from : emptySlot(seat.words, base);
        if (to < 0) {
            tell(player, "Free a slot for the sword.", NamedTextColor.RED);
            return false;
        }
        seat.bagBusy = true;
        if (done != null) {
            craftHooks.put(player.getUniqueId(), done);
        }
        BigInteger[] preview = base;
        int left = have - 1;
        preview[from] = left <= 0 ? ZERO : stackWord(COBBLE, left);
        paint(player, preview);
        tell(player, "Signing the Voidstep Blade.", NamedTextColor.GRAY);
        UUID id = player.getUniqueId();
        Profile profile = plugin.profiles().get(id);
        plugin.getServer().getScheduler().runTaskAsynchronously(plugin, () -> {
            TransactionReceipt receipt = null;
            Exception failure = null;
            try {
                receipt = plugin.wallets().craftVoid(profile, from, to);
            } catch (Exception exception) {
                failure = exception;
            }
            TransactionReceipt landed = receipt;
            Exception error = failure;
            plugin.getServer().getScheduler().runTask(plugin, () -> finishCraft(id, from, to, have, landed, error));
        });
        return true;
    }

    boolean busy(Player player) {
        Seat seat = seats.get(player.getUniqueId());
        return seat == null
                || !seat.loaded
                || seat.bagBusy
                || !seat.breaks.isEmpty()
                || !seat.places.isEmpty()
                || !seat.drops.isEmpty();
    }

    boolean ready(Player player) {
        if (plugin.hold().offchain(player)) {
            return true;
        }
        Seat seat = seats.get(player.getUniqueId());
        return seat != null && seat.loaded;
    }

    boolean barOwned(Player player) {
        if (plugin.hold().offchain(player)) {
            return false;
        }
        Seat seat = seats.get(player.getUniqueId());
        return seat != null && seat.loaded;
    }

    void commitLocal(Player player) {
        commitLocal(player, null);
    }

    /**
     * Signs the live bag, then tells {@code hook} whether the write landed (true) or was rolled back (false).
     * Sinks that pay out (merchant sales) grant the reward only after the bag update lands.
     */
    void commitLocal(Player player, java.util.function.Consumer<Boolean> hook) {
        Seat seat = seats.get(player.getUniqueId());
        if (seat == null || !seat.loaded || plugin.hold().offchain(player)) {
            if (hook != null) {
                hook.accept(true);
            }
            return;
        }
        if (hook != null) {
            seat.hooks.add(hook);
        }
        seat.trustLocal = true;
        schedule(player);
    }

    private void resolveHooks(Seat seat, boolean ok) {
        List<java.util.function.Consumer<Boolean>> done = seat.flying;
        seat.flying = null;
        if (done == null) {
            return;
        }
        for (java.util.function.Consumer<Boolean> hook : done) {
            try {
                hook.accept(ok);
            } catch (RuntimeException exception) {
                plugin.getLogger().warning("Bag hook failed: " + exception);
            }
        }
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onBreak(BlockBreakEvent event) {
        Player player = event.getPlayer();
        if (plugin.hold().offchain(player)) {
            return;
        }
        Block block = event.getBlock();
        if (plugin.visits() != null && !plugin.visits().mayEdit(player, block.getLocation())) {
            event.setCancelled(true);
            plugin.visits().deny(player);
            return;
        }
        if (block.getState() instanceof Container || block.getType() == Material.ENDER_CHEST) {
            event.setCancelled(true);
            return;
        }
        Seat seat = seats.get(player.getUniqueId());
        if (seat == null || !seat.loaded) {
            event.setCancelled(true);
            return;
        }
        if (plugin.wallets().shortOnGas(plugin.profiles().get(player.getUniqueId()))) {
            event.setCancelled(true);
            tellGas(player);
            return;
        }
        // The other half of a door, bed or tall plant shares this place. Breaking it drops a second copy.
        if (placeHeld(block)) {
            event.setCancelled(true);
            tellHeld(player);
            return;
        }
        List<ItemStack> drops = new ArrayList<>(block.getDrops(player.getInventory().getItemInMainHand(), player));
        Block lowerHalf = lowerHalf(block);
        if (lowerHalf != null) {
            // Tall flower / tall grass hit on the top half: the item comes from the bottom half (vanilla loot).
            drops = new ArrayList<>(lowerHalf.getDrops(player.getInventory().getItemInMainHand(), player));
        }
        if (HubManager.grassXp(block.getType()) > 0) {
            drops.clear(); // grass and ferns: no bag item (and no Foraging XP; Hypixel grants XP for flowers and logs only)
        }
        Map<Integer, Integer> totals = new HashMap<>();
        for (ItemStack drop : drops) {
            if (drop == null || drop.getType().isAir() || drop.getAmount() <= 0) {
                continue;
            }
            int item = HoldItems.id(drop, plugin);
            if (item == 0) {
                continue;
            }
            totals.merge(item, drop.getAmount(), Integer::sum);
        }
        Profile profile = plugin.profiles().get(player.getUniqueId());
        boolean onIsland = profile.islandReady && plugin.islands().contains(profile, block.getLocation());
        if (totals.isEmpty()) {
            event.setDropItems(false);
            event.setExpToDrop(0);
            clearLowerHalf(lowerHalf);
            if (!onIsland && plugin.hub().placeholder(block) != null) {
                // Regen placeholder goes in now (cleared -> startRegen); the vanilla break must not turn it into air.
                event.setCancelled(true);
            }
            // Nothing to write to the bag (leaves, blocks without a bag item): the resource still pays XP (hub: and regrows).
            plugin.hub().cleared(block.getLocation(), player);
            if (onIsland && !placed.contains(key(block))) {
                plugin.hub().islandCleared(player, block.getBlockData().getAsString());
                plugin.hub().islandRegrow(block.getLocation(), block.getBlockData().getAsString());
            }
            return;
        }
        int[] items = new int[totals.size()];
        int[] counts = new int[totals.size()];
        int cursor = 0;
        for (Map.Entry<Integer, Integer> entry : totals.entrySet()) {
            items[cursor] = entry.getKey();
            counts[cursor] = entry.getValue();
            cursor++;
        }
        long key = key(block);
        if (!seat.held.add(key)) {
            event.setCancelled(true);
            return;
        }
        boolean wasPlaced = placed.contains(key);
        Material type = block.getType();
        // Island and hub share one path: SkyWord bag write now, then Skills XP + collections (SkySkills batch) when it lands.
        boolean islandResource = onIsland && !wasPlaced;
        PendingBreak pending = new PendingBreak(
                block.getLocation().clone(),
                items,
                counts,
                islandResource,
                onIsland && type == Material.COBBLESTONE,
                key,
                wasPlaced,
                block.getBlockData().getAsString()
        );
        // A trusted local change (craft, chest move) is not signed yet: build on the live bag, never repaint the chain over it.
        BigInteger[] trial = seat.trustLocal ? liveWords(player) : shown(seat);
        if (!applyBreak(trial, pending)) {
            seat.held.remove(key);
            event.setCancelled(true);
            tell(player, "Your inventory is full.", NamedTextColor.RED);
            return;
        }
        seat.breaks.add(pending);
        clearLowerHalf(lowerHalf);
        event.setDropItems(false);
        event.setExpToDrop(0);
        // Hub stone/ore/crops: never let the client see air. Cancel the vanilla break and put the regen
        // placeholder (bedrock / sprout) in this same tick; a failed signature still restores the original block.
        BlockData hold = onIsland ? null : plugin.hub().placeholder(block);
        if (hold != null) {
            event.setCancelled(true);
            block.setBlockData(hold, false);
            pending.placeholder = true;
            player.sendBlockChange(block.getLocation(), hold);
        }
        if (seat.trustLocal) {
            paint(player, trial);
        } else {
            show(player, seat);
        }
        schedule(player);
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onPlace(BlockPlaceEvent event) {
        Player player = event.getPlayer();
        if (plugin.hold().offchain(player)) {
            return;
        }
        if (plugin.visits() != null && !plugin.visits().mayEdit(player, event.getBlockPlaced().getLocation())) {
            event.setCancelled(true);
            plugin.visits().deny(player);
            return;
        }
        ItemStack hand = event.getItemInHand();
        if (hand == null || hand.getType().isAir()) {
            event.setCancelled(true);
            return;
        }
        if (containerItem(hand.getType())) {
            event.setCancelled(true);
            tell(player, "Chests stay as they are.", NamedTextColor.GRAY);
            return;
        }
        if (hand.getType().name().contains("BUCKET")) {
            event.setCancelled(true);
            tell(player, "Buckets stay in the bag.", NamedTextColor.GRAY);
            return;
        }
        Seat seat = seats.get(player.getUniqueId());
        if (seat == null || !seat.loaded) {
            event.setCancelled(true);
            return;
        }
        if (plugin.wallets().shortOnGas(plugin.profiles().get(player.getUniqueId()))) {
            event.setCancelled(true);
            tellGas(player);
            return;
        }
        BigInteger packed = pack(hand);
        if (!isFungible(packed) || itemId(packed) == 0) {
            event.setCancelled(true);
            tell(player, "That item is not a signed stack.", NamedTextColor.RED);
            return;
        }
        int slot = event.getHand() == EquipmentSlot.OFF_HAND ? 40 : player.getInventory().getHeldItemSlot();
        Material type = event.getBlockPlaced().getType();
        long placedKey = key(event.getBlockPlaced());
        if (!seat.held.add(placedKey)) {
            event.setCancelled(true);
            return;
        }
        seat.placing.add(placedKey);
        PendingPlace pending = new PendingPlace(
                event.getBlockPlaced().getLocation().clone(),
                event.getBlockPlaced().getBlockData().getAsString(),
                slot,
                itemId(packed),
                placedKey,
                type == Material.COBBLESTONE || type == Material.OAK_LOG,
                event.getBlockReplacedState().getBlockData().getAsString()
        );
        BigInteger[] trial = seat.trustLocal ? liveWords(player) : shown(seat);
        if (!applyPlace(trial, pending)) {
            releasePlace(seat, placedKey);
            event.setCancelled(true);
            tell(player, "That block is not in the signed inventory.", NamedTextColor.RED);
            return;
        }
        seat.places.add(pending);
        schedule(player);
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onDrop(PlayerDropItemEvent event) {
        Player player = event.getPlayer();
        if (plugin.hold().offchain(player)) {
            return;
        }
        if (plugin.visits() != null && (plugin.visits().isGuest(player) || !plugin.visits().mayEdit(player, player.getLocation()))) {
            event.setCancelled(true);
            if (plugin.visits().isGuest(player)) {
                plugin.visits().deny(player);
            }
            return;
        }
        event.setCancelled(true);
        Seat seat = seats.get(player.getUniqueId());
        if (seat == null || !seat.loaded) {
            return;
        }
        // Clone first. Swallowing the entity stack must not erase the amount this handler still has to count.
        ItemStack raw = event.getItemDrop().getItemStack();
        ItemStack dropped = raw == null ? null : raw.clone();
        int tick = Bukkit.getCurrentTick();
        int[] click = clickDrops.remove(player.getUniqueId());
        boolean clicked = click != null && click[1] == tick;
        // Closing a 2x2, anvil or grindstone with a full bag spills those inputs as drops in the close tick.
        // A drop destroys the item, so a spill must stay with the player instead.
        if (!clicked && (takeOutside(seat, dropped) || seat.closeTick == tick)) {
            swallow(event);
            keepSpill(player, seat, dropped);
            return;
        }
        // Q / Ctrl+Q on the held slot, Q / Ctrl+Q over a slot, or a click outside the window with a cursor stack.
        // Vanilla already took the stack out of the live bag. Swallowing keeps it out (the server's cancel-restore
        // becomes a no-op), and a trusted write signs the live bag, destroying it once. A failed write paints the
        // last signed bag, which still has it: no loss, no copy.
        int slot = clicked ? click[0] : player.getInventory().getHeldItemSlot();
        boolean cursor = clicked && click[0] < 0;
        if (swordSerial(dropped) != null || gearSerial(dropped) != null) {
            // Unique items (Voidstep Blade, SkyGear) are NFTs: Q or a drop from the bag burns them at once
            // (SkyWord3.withdrawNft / withdrawGear to the dead address). Nothing lands on the ground.
            swallow(event);
            Long blade = swordSerial(dropped);
            long serial = blade != null ? blade : gearSerial(dropped);
            boolean isBlade = blade != null;
            int at = cursor || slot < 0 || slot >= BAG || slot == STAR ? signedSlot(seat, serial, isBlade) : slot;
            if (at < 0) {
                putBack(player, slot, cursor, dropped);
                noteLocal(player);
                if (seat.swordTold + 60 < tick) {
                    seat.swordTold = tick;
                    tell(player, "Press Q on that item in a slot to destroy it.", NamedTextColor.YELLOW);
                }
                return;
            }
            if (cursor) {
                player.setItemOnCursor(null);
            }
            ItemStack live = player.getInventory().getItem(at);
            Long liveSerial = isBlade ? swordSerial(live) : gearSerial(live);
            if (liveSerial == null || liveSerial != serial) {
                player.getInventory().setItem(at, dropped);
            }
            String name = dropped.hasItemMeta() && dropped.getItemMeta().hasDisplayName()
                    ? net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer.plainText().serialize(dropped.getItemMeta().displayName())
                    : "That item";
            destroyItem(player, at, serial, isBlade, name);
            return;
        }
        if (plugin.wallets().shortOnGas(plugin.profiles().get(player.getUniqueId()))) {
            swallow(event);
            putBack(player, slot, cursor, dropped);
            if (seat.gasTold + 60 < tick) {
                seat.gasTold = tick;
                tellGas(player);
            }
            return;
        }
        swallow(event);
        trust(player);
        schedule(player);
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onCast(PlayerInteractEvent event) {
        Action action = event.getAction();
        if (action != Action.RIGHT_CLICK_AIR && action != Action.RIGHT_CLICK_BLOCK) {
            return;
        }
        Player player = event.getPlayer();
        if (event.getHand() == EquipmentSlot.OFF_HAND) {
            return;
        }
        if (plugin.hold().offchain(player)) {
            return;
        }
        int slot = player.getInventory().getHeldItemSlot();
        ItemStack stack = player.getInventory().getItem(slot);
        Long serial = swordSerial(stack);
        if (serial == null) {
            return;
        }
        if (action == Action.RIGHT_CLICK_BLOCK && interactable(event.getClickedBlock())) {
            return;
        }
        event.setCancelled(true);
        event.setUseInteractedBlock(org.bukkit.event.Event.Result.DENY);
        event.setUseItemInHand(org.bukkit.event.Event.Result.DENY);
        Seat seat = seats.get(player.getUniqueId());
        if (seat == null || !seat.loaded) {
            tell(player, "The chain inventory is still loading.", NamedTextColor.RED);
            return;
        }
        int tick = Bukkit.getCurrentTick();
        if (seat.castTick == tick) {
            return;
        }
        BigInteger word = seat.words[slot];
        if (!isAotv(word) || serial(word) != serial) {
            tell(player, "That sword is not signed into that slot yet.", NamedTextColor.RED);
            return;
        }
        if (manaNow(seat) < MANA_COST) {
            tell(player, "Not enough mana.", NamedTextColor.RED);
            return;
        }
        Location dest = aim(player);
        if (dest == null) {
            tell(player, "A wall is in the way.", NamedTextColor.RED);
            return;
        }
        seat.castTick = tick;
        Hop hop = new Hop(player.getLocation().clone(), dest, slot);
        seat.combat = spent(seat);
        // Wiki Instant Transmission: the blink stops the player's momentum, then +50 Speed (the stat) for 3 s.
        player.teleport(dest);
        player.setVelocity(new org.bukkit.util.Vector(0, 0, 0));
        player.setFallDistance(0);
        if (plugin.stats() != null) {
            plugin.stats().voidStepSpeed(player);
        }
        if (plugin.stats() != null) {
            plugin.stats().chainMana(player, manaNow(seat), MAX_MANA);
            plugin.stats().flash(player, Component.text("-" + MANA_COST + " Mana (", NamedTextColor.AQUA)
                    .append(Component.text("Void Step", NamedTextColor.GOLD)).append(Component.text(")", NamedTextColor.AQUA)), 1500);
        } else {
            player.sendActionBar(Component.text("Mana " + manaNow(seat) + "/" + MAX_MANA, NamedTextColor.AQUA));
        }
        seat.hops.add(hop);
        seat.castQueue.add(hop);
        if (!seat.castDrain) {
            seat.castDrain = true;
            UUID id = player.getUniqueId();
            Profile profile = plugin.profiles().get(id);
            plugin.getServer().getScheduler().runTaskAsynchronously(plugin, () -> drainCasts(id, profile));
        }
    }

    @EventHandler(priority = EventPriority.HIGH)
    public void onPrepareCraft(PrepareItemCraftEvent event) {
        if (!(event.getRecipe() instanceof ShapelessRecipe recipe) || !recipeKey().equals(recipe.getKey())) {
            return;
        }
        if (!(event.getInventory() instanceof CraftingInventory inventory)) {
            return;
        }
        if (inventory.getLocation() == null || !plainCobbleCraft(inventory)
                || !(event.getView().getPlayer() instanceof Player crafter) || !devCraft(crafter)) {
            inventory.setResult(null);
            return;
        }
        inventory.setResult(voidResult());
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onCraftTake(CraftItemEvent event) {
        if (!(event.getRecipe() instanceof ShapelessRecipe recipe) || !recipeKey().equals(recipe.getKey())) {
            return;
        }
        event.setCancelled(true);
        if (!(event.getWhoClicked() instanceof Player player) || !(event.getInventory() instanceof CraftingInventory inventory)) {
            return;
        }
        if (inventory.getLocation() == null || !plainCobbleCraft(inventory)) {
            inventory.setResult(null);
            return;
        }
        if (!craftVoid(player)) {
            return;
        }
        ItemStack[] matrix = inventory.getMatrix();
        Arrays.fill(matrix, null);
        inventory.setMatrix(matrix);
        inventory.setResult(null);
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        Player player = event.getPlayer();
        clickDrops.remove(player.getUniqueId());
        Seat seat = seats.get(player.getUniqueId());
        if (seat == null) {
            return;
        }
        // A layout write still waiting for its 2-tick batch must not be lost when the player leaves right after a move.
        boolean pending = seat.task >= 0 || seat.again;
        if (seat.task >= 0) {
            plugin.getServer().getScheduler().cancelTask(seat.task);
            seat.task = -1;
        }
        if (!seat.bagBusy && (pending || seat.trusted != null || seat.trustLocal || !seat.breaks.isEmpty() || !seat.places.isEmpty() || !seat.drops.isEmpty())) {
            flush(player);
        }
    }

    /**
     * Moves between the bag and a chest, furnace, hopper or ender chest are trusted bag writes. If that write cannot
     * be paid, the bag goes back to its last signed state but the container keeps what it got (a dupe), so with too
     * little gas these clicks wait, like block breaks and places do. The first click of a pending write also snapshots
     * the container so a later non-gas failure can put it back.
     */
    @EventHandler(priority = EventPriority.LOW, ignoreCancelled = true)
    public void onContainerClick(InventoryClickEvent event) {
        if (!(event.getWhoClicked() instanceof Player player)) {
            return;
        }
        Inventory top = event.getView().getTopInventory();
        if (lockedByOther(player, top)) {
            event.setCancelled(true);
            tellSaving(player);
            return;
        }
        if (containerGasBlocked(player, top)) {
            event.setCancelled(true);
            tellGas(player);
            return;
        }
        rememberContainer(player, top);
    }

    @EventHandler(priority = EventPriority.LOW, ignoreCancelled = true)
    public void onContainerDrag(InventoryDragEvent event) {
        if (!(event.getWhoClicked() instanceof Player player)) {
            return;
        }
        Inventory top = event.getView().getTopInventory();
        if (lockedByOther(player, top)) {
            event.setCancelled(true);
            tellSaving(player);
            return;
        }
        if (containerGasBlocked(player, top)) {
            event.setCancelled(true);
            tellGas(player);
            return;
        }
        rememberContainer(player, top);
    }

    @EventHandler(priority = EventPriority.LOW, ignoreCancelled = true)
    public void onSnapOpen(org.bukkit.event.inventory.InventoryOpenEvent event) {
        if (!(event.getPlayer() instanceof Player player)) {
            return;
        }
        if (lockedByOther(player, event.getInventory())) {
            event.setCancelled(true);
            tellSaving(player);
        }
    }

    /**
     * A failed bag write restores the snapshot taken at the first click. A hopper, dropper or second player can move
     * the items out before that receipt, so the restore puts them back and the bag still has them (a dupe). Hold the
     * snapshot still until the write lands or is fully rolled back.
     */
    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onSnapHopper(InventoryMoveItemEvent event) {
        if (!anySnaps()) {
            return;
        }
        if (snapLocks(event.getSource()) || snapLocks(event.getDestination())) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onSnapHopperSearch(org.bukkit.event.inventory.HopperInventorySearchEvent event) {
        if (!anySnaps()) {
            return;
        }
        Block search = event.getSearchBlock();
        if ((event.getInventory() != null && snapLocks(event.getInventory())) || (search != null && snapLocksBlock(search))) {
            event.setInventory(null);
        }
    }

    /**
     * A copper golem carries stacks from a copper chest into another chest. That move is not always a hopper
     * event. A full rollback would put the snapshot back and leave the copy in the destination.
     */
    @EventHandler(priority = EventPriority.LOWEST)
    public void onSnapHauler(io.papermc.paper.event.entity.ItemTransportingEntityValidateTargetEvent event) {
        if (!anySnaps() && !anyPlacing()) {
            return;
        }
        Block block = event.getBlock();
        if (block != null && (snapLocksBlock(block) || heldUp(block) || placeHeld(block))) {
            event.setAllowed(false);
        }
    }

    /**
     * Breaking a snapshotted frame, stand, boat, cart or chested animal drops the item and the rollback puts it
     * back as well. Hold the entity still until the write lands or is fully rolled back.
     */
    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onSnapHurt(EntityDamageEvent event) {
        if (snapLocksEntity(event.getEntity())) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onSnapVehicleDestroy(VehicleDestroyEvent event) {
        if (snapLocksEntity(event.getVehicle())) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onSnapHangingBreak(HangingBreakEvent event) {
        if (snapLocksEntity(event.getEntity()) || hitchLeashesSnap(event.getEntity())) {
            event.setCancelled(true);
        }
    }

    /**
     * Breaking the knot while the lead's bag write can still roll back would drop a lead and then return one
     * to the bag. Keep the leash until the write lands. A rollback clears it with no drop.
     */
    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onSnapUnleash(EntityUnleashEvent event) {
        if (snapLocksEntity(event.getEntity())) {
            event.setCancelled(true);
        }
    }

    /** Runs last so a rollback's clear cannot be turned back into a dropped lead. */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = false)
    public void onSnapUnleashDrop(EntityUnleashEvent event) {
        if (suppressLeadDrop) {
            event.setDropLeash(false);
        }
    }

    /**
     * A dropper, dispenser or crafter shoots the stack into the world. A campfire that finishes pops the
     * food as an item. The rollback then puts the snapshot back, so both copies exist. Hold the eject until
     * the write lands. Furnace smelts stay in the block, which the snapshot already covers.
     */
    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onSnapDispense(BlockDispenseEvent event) {
        if (snapLocksBlock(event.getBlock())) {
            event.setCancelled(true);
        }
    }

    /** Armor equip is its own event, not a plain dispense, and still removes the stack from the dispenser. */
    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onSnapDispenseArmor(org.bukkit.event.block.BlockDispenseArmorEvent event) {
        if (snapLocksBlock(event.getBlock())) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onSnapCrafter(CrafterCraftEvent event) {
        if (snapLocksBlock(event.getBlock())) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onSnapCook(BlockCookEvent event) {
        Material type = event.getBlock().getType();
        if (type != Material.CAMPFIRE && type != Material.SOUL_CAMPFIRE) {
            return;
        }
        if (snapLocksBlock(event.getBlock())) {
            event.setCancelled(true);
        }
    }

    /**
     * The snapshot is the block before the book, disc, pot item or crop change. Breaking it, pushing it,
     * burning it, or breaking the block it stands on drops that item, and a full rollback puts the snapshot
     * back too (a second copy). Runs before the snapshot is taken, so the click that starts the write is not cancelled.
     */
    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onSnapBreak(BlockBreakEvent event) {
        Block block = event.getBlock();
        if (!lockedBlock(block) && !heldUp(block)) {
            return;
        }
        event.setCancelled(true);
        tellHeld(event.getPlayer());
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onSnapInteract(PlayerInteractEvent event) {
        Block block = event.getClickedBlock();
        if (block == null) {
            return;
        }
        Action action = event.getAction();
        boolean physical = action == Action.PHYSICAL;
        if (!physical && action != Action.RIGHT_CLICK_BLOCK && action != Action.LEFT_CLICK_BLOCK) {
            return;
        }
        // Trample hits the farmland under a snapshotted crop.
        boolean locked = lockedBlock(block) || (physical && lockedBlock(block.getRelative(BlockFace.UP)));
        if (!locked) {
            return;
        }
        event.setCancelled(true);
        if (!physical) {
            tellHeld(event.getPlayer());
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onSnapLectern(PlayerTakeLecternBookEvent event) {
        if (!lockedBlock(event.getLectern().getBlock())) {
            return;
        }
        event.setCancelled(true);
        tellHeld(event.getPlayer());
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onSnapHarvest(PlayerHarvestBlockEvent event) {
        if (!lockedBlock(event.getHarvestedBlock())) {
            return;
        }
        event.setCancelled(true);
        tellHeld(event.getPlayer());
    }

    /**
     * Honeycomb and pumpkin seeds drop in the world, not into the bag write. The hive shear that started the
     * snapshot is already armed, so cancelling the shear would make that click do nothing. Keep the shear,
     * hold the drops, and spawn them only if the write lands. A rollback restores the full hive or pumpkin.
     */
    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onSnapShearBlock(io.papermc.paper.event.block.PlayerShearBlockEvent event) {
        WorldSnap snap = blockSnap(event.getBlock());
        if (snap == null) {
            return;
        }
        java.util.List<ItemStack> drops = event.getDrops();
        if (drops == null || drops.isEmpty()) {
            return;
        }
        List<ItemStack> held = new ArrayList<>();
        for (ItemStack drop : drops) {
            if (drop != null && !drop.getType().isAir() && drop.getAmount() > 0) {
                held.add(drop.clone());
            }
        }
        if (held.isEmpty()) {
            return;
        }
        try {
            drops.clear();
        } catch (UnsupportedOperationException ignored) {
            return;
        }
        snap.withheld.addAll(held);
    }

    /**
     * A honey bottle that does not fit, and sweet berries, spawn as world items. The block snapshot
     * is the full hive or bush. A failed write puts that block back, so the ground item would be a
     * second copy. Hold the drop and spawn it only if the write lands.
     */
    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onSnapHarvestDrop(org.bukkit.event.entity.ItemSpawnEvent event) {
        ItemStack stack = event.getEntity().getItemStack();
        if (stack == null || !heldHarvest(stack.getType())) {
            return;
        }
        WorldSnap snap = blockSnapNear(event.getLocation());
        if (snap == null) {
            return;
        }
        snap.withheld.add(stack.clone());
        event.setCancelled(true);
    }

    private static boolean heldHarvest(Material type) {
        return type == Material.HONEY_BOTTLE
                || type == Material.HONEYCOMB
                || type == Material.SWEET_BERRIES
                || type == Material.GLOW_BERRIES
                || type == Material.PUMPKIN_SEEDS;
    }

    /** The drop sits in the snapshotted block, or in the block just above it. */
    private WorldSnap blockSnapNear(Location loc) {
        if (loc == null || loc.getWorld() == null) {
            return null;
        }
        Block block = loc.getBlock();
        WorldSnap snap = blockSnap(block);
        if (snap != null) {
            return snap;
        }
        return blockSnap(block.getRelative(BlockFace.DOWN));
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onSnapBucketEmpty(PlayerBucketEmptyEvent event) {
        if (!lockedBlock(event.getBlock())) {
            return;
        }
        event.setCancelled(true);
        tellHeld(event.getPlayer());
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onSnapBucketFill(PlayerBucketFillEvent event) {
        if (!lockedBlock(event.getBlock())) {
            return;
        }
        event.setCancelled(true);
        tellHeld(event.getPlayer());
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onSnapPiston(BlockPistonExtendEvent event) {
        if (movesLocked(event.getBlock(), event.getBlocks()) || movesPlaced(event.getBlock(), event.getBlocks())) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onSnapPistonRetract(BlockPistonRetractEvent event) {
        if (movesLocked(event.getBlock(), event.getBlocks()) || movesPlaced(event.getBlock(), event.getBlocks())) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onSnapExplode(EntityExplodeEvent event) {
        if (!anySnaps() && !anyPlacing()) {
            return;
        }
        event.blockList().removeIf(block -> lockedBlock(block) || placeHeld(block));
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onSnapBlockExplode(BlockExplodeEvent event) {
        if (!anySnaps() && !anyPlacing()) {
            return;
        }
        event.blockList().removeIf(block -> lockedBlock(block) || placeHeld(block));
    }

    /** Water into a snapshotted crop or lectern, or into a block whose place is still unsigned. */
    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onSnapFlow(BlockFromToEvent event) {
        if (lockedBlock(event.getToBlock()) || placeHeld(event.getToBlock())) {
            event.setCancelled(true);
        }
    }

    /**
     * A torch, sign, ladder or lantern pops when its support goes, and that drop is not a bag break.
     * The place write then fails and puts the item back as well. Hold the block still until the receipt.
     * Cancelling physics stops the pop; a support break does not go through {@code BlockBreakEvent}.
     */
    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onPlacePhysics(BlockPhysicsEvent event) {
        if (placeHeld(event.getBlock())) {
            event.setCancelled(true);
        }
    }

    /** Island fire still burns. A lectern, bookshelf or the block under a pot would drop a second copy. */
    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onSnapBurn(BlockBurnEvent event) {
        Block block = event.getBlock();
        if (lockedBlock(block) || heldUp(block) || placeHeld(block)) {
            event.setCancelled(true);
        }
    }

    /** Farmland drying pops the crop above it. A placed block would do the same. */
    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onSnapFade(BlockFadeEvent event) {
        Block block = event.getBlock();
        if (lockedBlock(block) || heldUp(block) || placeHeld(block)) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onSnapDecay(LeavesDecayEvent event) {
        if (lockedBlock(event.getBlock()) || placeHeld(event.getBlock())) {
            event.setCancelled(true);
        }
    }

    /**
     * A second click on a chest boat, minecart or animal can take the chest off. The inventory shrinks,
     * the cargo drops, and the size check then skips the rollback (bag copy and ground copy).
     * The click that took the snapshot is earlier than this priority, so it still applies.
     * A plain rearrange of the bag, with the carrier open, does not touch it and stays allowed.
     */
    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onSnapCarrierClick(InventoryClickEvent event) {
        if (!(event.getWhoClicked() instanceof Player player) || !carrierClickLocked(event)) {
            return;
        }
        event.setCancelled(true);
        tellSaving(player);
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onSnapCarrierDrag(InventoryDragEvent event) {
        if (!(event.getWhoClicked() instanceof Player player) || !carrierDragLocked(event)) {
            return;
        }
        event.setCancelled(true);
        tellSaving(player);
    }

    /**
     * Taking the chest off a llama or donkey drops the cargo after the click. Hold those drops with the
     * snapshot: a failed write puts the chest back, a landed write drops them once.
     */
    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onSnapCarrierDrop(EntityDropItemEvent event) {
        if (suppressCarrierDrop) {
            event.setCancelled(true);
            return;
        }
        // An eye of ender breaks into a ground item. If the bag write fails, the eye is back in the bag
        // and that ground item would be a second one. Hold it until the write lands.
        if (event.getEntity() instanceof org.bukkit.entity.EnderSignal) {
            WorldSnap consumed = consumedSnap(event.getEntity());
            if (consumed != null) {
                ItemStack eye = event.getItemDrop().getItemStack();
                if (eye != null && !eye.getType().isAir()) {
                    consumed.withheld.add(eye.clone());
                }
                event.setCancelled(true);
                return;
            }
        }
        if (!snapLocksEntity(event.getEntity())) {
            return;
        }
        WorldSnap snap = carrierSnap(event.getEntity());
        if (snap == null) {
            snap = mountSnap(event.getEntity());
        }
        ItemStack stack = event.getItemDrop().getItemStack();
        if (snap == null || stack == null || stack.getType().isAir()) {
            return;
        }
        snap.withheld.add(stack.clone());
        event.setCancelled(true);
    }

    /**
     * Taking the chest off, or clearing a saddle slot, can spawn the item instead of going through
     * {@link EntityDropItemEvent}. A rollback must not leave that copy on the ground.
     */
    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onRestoreCarrierSpawn(org.bukkit.event.entity.ItemSpawnEvent event) {
        if (suppressCarrierDrop) {
            event.setCancelled(true);
        }
    }

    /** Shears pull wolf armor off as a drop. While that armor's write can still roll back, the drop would be a second copy. */
    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onSnapShearEntity(org.bukkit.event.player.PlayerShearEntityEvent event) {
        // A sheep's new color is not paid for yet. Shearing it would drop wool of that color.
        if (event.getEntity() instanceof org.bukkit.entity.Sheep sheep && entitySnap(sheep, WorldSnap.DYE) != null) {
            event.setCancelled(true);
            tellHeld(event.getPlayer());
            return;
        }
        if (!snapLocksEntity(event.getEntity())) {
            return;
        }
        event.setCancelled(true);
        tellHeld(event.getPlayer());
    }

    /**
     * A dispenser shears without a player event. Cancelling here leaves the sheep unshorn until the
     * dye's write settles, so the wool cannot drop in a color the bag did not pay for.
     */
    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onSnapDyeDispenseShear(org.bukkit.event.block.BlockShearEntityEvent event) {
        if (!(event.getEntity() instanceof org.bukkit.entity.Sheep sheep) || entitySnap(sheep, WorldSnap.DYE) == null) {
            return;
        }
        event.setCancelled(true);
    }

    /**
     * Death, or a shear that did not use the shear events, can still pop wool. While the dye's write
     * can still roll back, that wool would be free. Mutton is not wool and still drops.
     */
    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onSnapDyeWool(EntityDropItemEvent event) {
        if (!(event.getEntity() instanceof org.bukkit.entity.Sheep sheep) || entitySnap(sheep, WorldSnap.DYE) == null) {
            return;
        }
        ItemStack stack = event.getItemDrop().getItemStack();
        if (stack != null && stack.getType().name().endsWith("_WOOL")) {
            event.setCancelled(true);
        }
    }

    /**
     * Place, take and rotate. The snapshot is taken on the interact, and the lock arms on this event's
     * monitor, so the change that started the write still applies. A later click waits.
     */
    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onSnapFrameTake(PlayerItemFrameChangeEvent event) {
        if (!snapLocksEntity(event.getItemFrame())) {
            return;
        }
        event.setCancelled(true);
        tellHeld(event.getPlayer());
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onSnapFrameUse(PlayerInteractEntityEvent event) {
        if (snapLocksEntity(event.getRightClicked())) {
            event.setCancelled(true);
            tellHeld(event.getPlayer());
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onSnapFrameUseAt(PlayerInteractAtEntityEvent event) {
        if (snapLocksEntity(event.getRightClicked())) {
            event.setCancelled(true);
            tellHeld(event.getPlayer());
        }
    }

    /** Same timing as a frame: the swap that took the snapshot is not locked yet; the next one is. */
    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onSnapStandUse(PlayerArmorStandManipulateEvent event) {
        if (snapLocksEntity(event.getRightClicked())) {
            event.setCancelled(true);
            tellHeld(event.getPlayer());
        }
    }

    private boolean worldContainer(Player player, Inventory top) {
        if (top == null || top.getHolder() instanceof Menu || plugin.hold().offchain(player)) {
            return false;
        }
        InventoryType type = top.getType();
        return type == InventoryType.ENDER_CHEST
                || (top.getLocation() != null && type != InventoryType.CRAFTING && type != InventoryType.WORKBENCH && type != InventoryType.PLAYER);
    }

    private boolean containerGasBlocked(Player player, Inventory top) {
        if (!worldContainer(player, top)) {
            return false;
        }
        Seat seat = seats.get(player.getUniqueId());
        return seat != null && seat.loaded && plugin.wallets().shortOnGas(plugin.profiles().get(player.getUniqueId()));
    }

    private void tellSaving(Player player) {
        player.sendActionBar(Component.text("That container is being saved. Wait a moment.", NamedTextColor.YELLOW));
    }

    private void tellHeld(Player player) {
        if (player != null) {
            player.sendActionBar(Component.text("That is being saved. Wait a moment.", NamedTextColor.YELLOW));
        }
    }

    /** True when a rollback snapshot already covers this block. The click that creates the snapshot is not locked yet. */
    private boolean lockedBlock(Block block) {
        return block != null && anySnaps() && snapLocksBlock(block);
    }

    /** A lectern, pot or crop is standing on this block. Breaking or burning it pops the snapshot. */
    private boolean heldUp(Block block) {
        return block != null && lockedBlock(block.getRelative(BlockFace.UP));
    }

    private boolean movesLocked(Block piston, java.util.List<Block> moved) {
        if (lockedBlock(piston) || heldUp(piston)) {
            return true;
        }
        if (moved == null) {
            return false;
        }
        for (Block block : moved) {
            if (lockedBlock(block) || heldUp(block)) {
                return true;
            }
        }
        return false;
    }

    /** A place is in the bag write. The other half of a door, bed or tall plant is the same place. */
    private boolean placeHeld(Block block) {
        if (block == null || block.getWorld() == null || !anyPlacing()) {
            return false;
        }
        if (placingKey(key(block))) {
            return true;
        }
        Block pair = otherHalf(block);
        return pair != null && placingKey(key(pair));
    }

    private boolean anyPlacing() {
        for (Seat seat : seats.values()) {
            if (!seat.placing.isEmpty()) {
                return true;
            }
        }
        return false;
    }

    private boolean placingKey(long key) {
        for (Seat seat : seats.values()) {
            if (seat.placing.contains(key)) {
                return true;
            }
        }
        return false;
    }

    private boolean movesPlaced(Block piston, java.util.List<Block> moved) {
        if (placeHeld(piston)) {
            return true;
        }
        if (moved == null) {
            return false;
        }
        for (Block block : moved) {
            if (placeHeld(block)) {
                return true;
            }
        }
        return false;
    }

    private static void releasePlace(Seat seat, long key) {
        seat.held.remove(key);
        seat.placing.remove(key);
    }

    /** Chest boat, minecart or animal chest whose rollback is still open. */
    private boolean carrierLocked(Inventory inventory) {
        if (inventory == null || !anySnaps()) {
            return false;
        }
        InventoryHolder holder = inventory.getHolder();
        return holder instanceof Entity entity && !(entity instanceof Player) && snapLocksEntity(entity);
    }

    /** Shift-click and any click in the carrier. A bag-only click does not change the carrier. */
    private boolean carrierClickLocked(InventoryClickEvent event) {
        Inventory top = event.getView().getTopInventory();
        if (!carrierLocked(top)) {
            return false;
        }
        Inventory clicked = event.getClickedInventory();
        if (clicked != null && clicked.equals(top)) {
            return true;
        }
        return event.isShiftClick()
                || event.getAction() == org.bukkit.event.inventory.InventoryAction.MOVE_TO_OTHER_INVENTORY
                || event.getAction() == org.bukkit.event.inventory.InventoryAction.COLLECT_TO_CURSOR;
    }

    private boolean carrierDragLocked(InventoryDragEvent event) {
        Inventory top = event.getView().getTopInventory();
        if (!carrierLocked(top)) {
            return false;
        }
        int topSize = top.getSize();
        for (int raw : event.getRawSlots()) {
            if (raw < topSize) {
                return true;
            }
        }
        return false;
    }

    /** A projectile or mob this seat will remove if the bag item comes back. */
    private WorldSnap consumedSnap(Entity entity) {
        if (entity == null || !anySnaps()) {
            return null;
        }
        UUID id = entity.getUniqueId();
        for (Seat seat : seats.values()) {
            if (!seatWriting(seat)) {
                continue;
            }
            for (WorldSnap snap : seat.snaps) {
                if (snap.discard && id.equals(snap.entity)) {
                    return snap;
                }
            }
        }
        return null;
    }

    private WorldSnap carrierSnap(Entity entity) {
        return entitySnap(entity, WorldSnap.CONTAINER);
    }

    private WorldSnap mountSnap(Entity entity) {
        return entitySnap(entity, WorldSnap.MOUNT);
    }

    private WorldSnap entitySnap(Entity entity, int kind) {
        if (entity == null || !anySnaps()) {
            return null;
        }
        UUID id = entity.getUniqueId();
        for (Seat seat : seats.values()) {
            if (!seatWriting(seat)) {
                continue;
            }
            for (WorldSnap snap : seat.snaps) {
                if (snap.kind == kind && id.equals(snap.entity)) {
                    return snap;
                }
            }
        }
        return null;
    }

    /** Snapshot is only enforced while a bag write can still roll it back. A cancelled click must not freeze hoppers. */
    private static boolean seatWriting(Seat seat) {
        return seat.bagBusy || seat.task >= 0 || seat.trustLocal || seat.again || seat.trusted != null
                || !seat.breaks.isEmpty() || !seat.places.isEmpty() || !seat.drops.isEmpty();
    }

    private boolean anySnaps() {
        for (Seat seat : seats.values()) {
            if (!seat.snaps.isEmpty() && seatWriting(seat)) {
                return true;
            }
        }
        return false;
    }

    /** Another player's pending rollback owns this inventory. Their own clicks still go through. */
    private boolean lockedByOther(Player player, Inventory inventory) {
        if (player == null || inventory == null || !anySnaps()) {
            return false;
        }
        for (Map.Entry<UUID, Seat> entry : seats.entrySet()) {
            if (entry.getKey().equals(player.getUniqueId()) || !seatWriting(entry.getValue())) {
                continue;
            }
            for (WorldSnap snap : entry.getValue().snaps) {
                if (snapMatches(snap, inventory)) {
                    return true;
                }
            }
        }
        return false;
    }

    private boolean snapLocks(Inventory inventory) {
        if (inventory == null) {
            return false;
        }
        for (Seat seat : seats.values()) {
            if (!seatWriting(seat)) {
                continue;
            }
            for (WorldSnap snap : seat.snaps) {
                if (snapMatches(snap, inventory)) {
                    return true;
                }
            }
        }
        return false;
    }

    /** The block snapshot that is still waiting on a bag write, or null. */
    private WorldSnap blockSnap(Block block) {
        if (block == null || block.getWorld() == null || !anySnaps()) {
            return null;
        }
        Location loc = block.getLocation();
        for (Seat seat : seats.values()) {
            if (!seatWriting(seat)) {
                continue;
            }
            for (WorldSnap snap : seat.snaps) {
                if (snap.kind != WorldSnap.BLOCK || snap.location == null || snap.location.getWorld() == null
                        || !snap.location.getWorld().equals(loc.getWorld())) {
                    continue;
                }
                if (sameBlock(snap.location, loc)) {
                    return snap;
                }
            }
        }
        return null;
    }

    private boolean snapLocksBlock(Block block) {
        if (block == null || block.getWorld() == null) {
            return false;
        }
        Location loc = block.getLocation();
        for (Seat seat : seats.values()) {
            if (!seatWriting(seat)) {
                continue;
            }
            for (WorldSnap snap : seat.snaps) {
                // A chest boat or minecart stores its own inventory. Its feet are not that block.
                if (snap.entity != null || snap.location == null || snap.location.getWorld() == null
                        || !snap.location.getWorld().equals(loc.getWorld())) {
                    continue;
                }
                if (sameBlock(snap.location, loc) || linkedChest(snap.location, loc)) {
                    return true;
                }
            }
        }
        return false;
    }

    private boolean snapLocksEntity(Entity entity) {
        if (entity == null || !anySnaps()) {
            return false;
        }
        UUID id = entity.getUniqueId();
        for (Seat seat : seats.values()) {
            if (!seatWriting(seat)) {
                continue;
            }
            for (WorldSnap snap : seat.snaps) {
                // Love mode is not an item on the mob. Freezing the animal would block milking and combat.
                // The allay cooldown is the same: the copy is removed on rollback, the parent is not frozen.
                // The hand snapshot locks, so a kill cannot drop the stack the bag is also putting back.
                // A name or a dye color is not an item on the mob. Freezing it would block milking and combat.
                if (id.equals(snap.entity) && snap.kind != WorldSnap.LOVE && snap.kind != WorldSnap.ALLAY
                        && snap.kind != WorldSnap.NAME && snap.kind != WorldSnap.DYE) {
                    return true;
                }
            }
        }
        return false;
    }

    /** The fence knot of a leash whose bag write can still roll back. */
    private boolean hitchLeashesSnap(Entity hitch) {
        if (!(hitch instanceof LeashHitch) || !anySnaps()) {
            return false;
        }
        for (Seat seat : seats.values()) {
            if (!seatWriting(seat)) {
                continue;
            }
            for (WorldSnap snap : seat.snaps) {
                if (snap.kind != WorldSnap.LEASH || snap.entity == null) {
                    continue;
                }
                Entity mob = Bukkit.getEntity(snap.entity);
                if (mob instanceof Leashable leashable && leashable.isLeashed() && hitch.equals(leashable.getLeashHolder())) {
                    return true;
                }
            }
        }
        return false;
    }

    private boolean snapMatches(WorldSnap snap, Inventory inventory) {
        if (snap.kind == WorldSnap.ENDER) {
            return inventory.getType() == InventoryType.ENDER_CHEST
                    && inventory.getHolder() instanceof Player holder
                    && snap.owner != null
                    && snap.owner.equals(holder.getUniqueId());
        }
        if (snap.entity != null) {
            return inventory.getHolder() instanceof Entity entity && snap.entity.equals(entity.getUniqueId());
        }
        Location loc = inventory.getLocation();
        if (snap.location == null || loc == null || loc.getWorld() == null || snap.location.getWorld() == null
                || !loc.getWorld().equals(snap.location.getWorld())) {
            return false;
        }
        return sameBlock(snap.location, loc) || linkedChest(snap.location, loc);
    }

    private static boolean sameBlock(Location a, Location b) {
        return a.getBlockX() == b.getBlockX() && a.getBlockY() == b.getBlockY() && a.getBlockZ() == b.getBlockZ();
    }

    /** A normal chest, a trapped chest, or a copper chest that can form a double. */
    private static boolean pairableChest(Material type) {
        if (type == Material.CHEST || type == Material.TRAPPED_CHEST) {
            return true;
        }
        return type != null && type.name().endsWith("COPPER_CHEST");
    }

    /** The other half of a double chest. Hoppers and a copper golem address whichever half they touch. */
    private static boolean linkedChest(Location snapAt, Location other) {
        if (snapAt.getWorld() == null || other.getWorld() == null || !snapAt.getWorld().equals(other.getWorld())) {
            return false;
        }
        int dx = Math.abs(snapAt.getBlockX() - other.getBlockX());
        int dy = Math.abs(snapAt.getBlockY() - other.getBlockY());
        int dz = Math.abs(snapAt.getBlockZ() - other.getBlockZ());
        if (dx + dy + dz != 1) {
            return false;
        }
        Block a = snapAt.getBlock();
        Block b = other.getBlock();
        Material type = a.getType();
        if (!pairableChest(type) || type != b.getType()) {
            return false;
        }
        if (!(a.getState() instanceof Container ca) || !(b.getState() instanceof Container cb)) {
            return false;
        }
        InventoryHolder ha = ca.getInventory().getHolder();
        InventoryHolder hb = cb.getInventory().getHolder();
        return ha != null && ha.equals(hb);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onDropClick(InventoryClickEvent event) {
        if (!(event.getWhoClicked() instanceof Player player)) {
            return;
        }
        int source;
        switch (event.getAction()) {
            case DROP_ONE_SLOT, DROP_ALL_SLOT -> source = event.getClickedInventory() instanceof org.bukkit.inventory.PlayerInventory own && player.equals(own.getHolder())
                    && event.getSlot() >= 0 && event.getSlot() < BAG ? event.getSlot() : -1;
            case DROP_ONE_CURSOR, DROP_ALL_CURSOR -> source = -1;
            default -> {
                return;
            }
        }
        clickDrops.put(player.getUniqueId(), new int[] {source, Bukkit.getCurrentTick()});
    }
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onClick(InventoryClickEvent event) {
        if (event.getWhoClicked() instanceof Player player && !(event.getView().getTopInventory().getHolder() instanceof Menu)) {
            // Crafts and moves to or from a chest, table, or furnace are server-validated: they change item totals on purpose.
            if (event instanceof CraftItemEvent || event.getView().getTopInventory().getType() != InventoryType.CRAFTING) {
                trust(player);
            }
            noteLocal(player);
            rememberOutside(player);
        }
    }

    private void trust(Player player) {
        if (plugin.hold().offchain(player)) {
            return;
        }
        Seat seat = seats.get(player.getUniqueId());
        if (seat != null && seat.loaded) {
            seat.trustLocal = true;
        }
    }

    /** True while ingredients sit in a crafting grid: they are out of the bag view but not gone. */
    private boolean craftGridBusy(Player player) {
        if (plugin.craft() != null && plugin.craft().gridBusy(player)) {
            return true;
        }
        Inventory top = player.getOpenInventory().getTopInventory();
        if (!(top instanceof CraftingInventory crafting)) {
            return false;
        }
        for (ItemStack stack : crafting.getMatrix()) {
            if (stack != null && !stack.getType().isAir() && stack.getAmount() > 0) {
                return true;
            }
        }
        return false;
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onDrag(InventoryDragEvent event) {
        if (event.getWhoClicked() instanceof Player player) {
            if (!(event.getView().getTopInventory().getHolder() instanceof Menu)
                    && event.getView().getTopInventory().getType() != InventoryType.CRAFTING) {
                trust(player);
            }
            noteLocal(player);
            rememberOutside(player);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onClose(InventoryCloseEvent event) {
        if (!(event.getPlayer() instanceof Player player)) {
            return;
        }
        Seat seat = seats.get(player.getUniqueId());
        if (seat != null) {
            // Grid inputs that do not fit spill as drops right after this event, in the same tick.
            seat.closeTick = Bukkit.getCurrentTick();
            seat.outside.clear();
        }
        if (event.getView().getTopInventory().getHolder() instanceof Menu) {
            return;
        }
        if (workbench(event.getInventory())) {
            plugin.getServer().getScheduler().runTask(plugin, () -> {
                if (player.isOnline()) {
                    noteLocal(player);
                }
            });
            return;
        }
        noteLocal(player);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onSwap(PlayerSwapHandItemsEvent event) {
        noteLocal(event.getPlayer());
    }

    /**
     * Inputs sitting in a grid vanilla drops on close: the 2x2, and anvil, grindstone, smithing and enchant inputs.
     * The result slot is a preview and is not recorded, so a close cannot stash a craft the player did not take.
     */
    private void rememberOutside(Player player) {
        Seat seat = seats.get(player.getUniqueId());
        if (seat == null) {
            return;
        }
        seat.outside.clear();
        Inventory top = player.getOpenInventory().getTopInventory();
        if (top == null || top.getHolder() instanceof Menu) {
            return;
        }
        if (top instanceof CraftingInventory crafting
                && (top.getType() == InventoryType.CRAFTING || top.getType() == InventoryType.WORKBENCH)) {
            for (ItemStack stack : crafting.getMatrix()) {
                keepOutside(seat, stack);
            }
            return;
        }
        InventoryType type = top.getType();
        int limit = top.getSize();
        if (type == InventoryType.ANVIL || type == InventoryType.GRINDSTONE || type == InventoryType.SMITHING) {
            limit = Math.max(0, limit - 1);
        } else if (type != InventoryType.ENCHANTING) {
            return;
        }
        for (int i = 0; i < limit; i++) {
            keepOutside(seat, top.getItem(i));
        }
    }

    private static void keepOutside(Seat seat, ItemStack stack) {
        if (stack != null && !stack.getType().isAir() && stack.getAmount() > 0) {
            seat.outside.add(stack.clone());
        }
    }

    /** True when this drop is one of the recorded grid inputs. Consumes the match so the next stack still matches. */
    private boolean takeOutside(Seat seat, ItemStack dropped) {
        if (dropped == null || seat.outside.isEmpty()) {
            return false;
        }
        int id = HoldItems.id(dropped, plugin);
        if (id == 0) {
            return false;
        }
        int need = Math.max(1, dropped.getAmount());
        int have = 0;
        for (ItemStack stack : seat.outside) {
            if (stack != null && stack.getAmount() > 0 && HoldItems.id(stack, plugin) == id) {
                have += stack.getAmount();
            }
        }
        if (have < need) {
            return false;
        }
        for (ItemStack stack : seat.outside) {
            if (need <= 0) {
                break;
            }
            if (stack == null || stack.getAmount() <= 0 || HoldItems.id(stack, plugin) != id) {
                continue;
            }
            int use = Math.min(stack.getAmount(), need);
            stack.setAmount(stack.getAmount() - use);
            need -= use;
        }
        return true;
    }

    /** Q already removed this stack from the slot. A grid spill leaves the hotbar count alone. */
    private boolean removedFromSlot(Player player, Seat seat, int slot, ItemStack dropped) {
        if (dropped == null || slot < 0 || slot >= BAG) {
            return false;
        }
        int dropId = HoldItems.id(dropped, plugin);
        BigInteger signed = shown(seat)[slot];
        if (dropId == 0 || !isFungible(signed) || itemId(signed) != dropId) {
            return false;
        }
        ItemStack live = player.getInventory().getItem(slot);
        int liveCount = live == null || live.getType().isAir() ? 0 : live.getAmount();
        return liveCount + Math.max(1, dropped.getAmount()) == count(signed);
    }

    /**
     * The spill is cancelled, so it is not on the ground. While the bag still holds those stacks, the next paint
     * puts them back. A trusted write is about to sign the live bag without them, so they go to the stash only
     * if that write lands.
     */
    private void keepSpill(Player player, Seat seat, ItemStack dropped) {
        if (swordSerial(dropped) != null) {
            tell(player, "The sword stays in the bag.", NamedTextColor.YELLOW);
            if (seat.trustLocal) {
                giveBack(player, dropped);
            } else {
                schedule(player);
            }
            return;
        }
        if (seat.trustLocal && dropped != null) {
            String key = HoldItems.keyOf(dropped, plugin);
            int qty = dropped.getAmount();
            if (key != null && qty > 0) {
                UUID id = player.getUniqueId();
                seat.hooks.add(ok -> {
                    if (ok && plugin.market() != null) {
                        plugin.market().giveOrStash(id, key, qty, true);
                    }
                });
            }
        } else if (seat.spillTold < 0 || seat.spillTold + 60 < Bukkit.getCurrentTick()) {
            seat.spillTold = Bukkit.getCurrentTick();
            tell(player, "Your bag is full. Those items stay in the bag.", NamedTextColor.YELLOW);
        }
        schedule(player);
    }

    /**
     * A cancelled drop is put back by the server after this event: into the main hand, or via addItem, which
     * discards whatever does not fit. Emptying the drop entity makes that restore a no-op.
     */
    private static void swallow(PlayerDropItemEvent event) {
        org.bukkit.entity.Item entity = event.getItemDrop();
        if (entity != null) {
            entity.setItemStack(new ItemStack(Material.AIR));
        }
    }

    /** A refused drop goes back where it came from: the cursor, its slot, or any free slot. */
    private static void putBack(Player player, int slot, boolean cursor, ItemStack dropped) {
        if (dropped == null || dropped.getType().isAir() || dropped.getAmount() <= 0) {
            return;
        }
        if (cursor) {
            restoreCursor(player, dropped);
            return;
        }
        if (slot >= 0 && slot <= 40) {
            ItemStack live = player.getInventory().getItem(slot);
            if (live == null || live.getType().isAir()) {
                player.getInventory().setItem(slot, dropped.clone());
                return;
            }
            if (live.isSimilar(dropped) && live.getAmount() + dropped.getAmount() <= live.getMaxStackSize()) {
                live.setAmount(live.getAmount() + dropped.getAmount());
                player.getInventory().setItem(slot, live);
                return;
            }
        }
        giveBack(player, dropped);
    }
    /** The cursor is empty by the time the drop fires. Put the stack back there, where a full bag can still hold it. */
    private static void restoreCursor(Player player, ItemStack dropped) {
        if (dropped == null || dropped.getType().isAir() || dropped.getAmount() <= 0) {
            return;
        }
        ItemStack cursor = player.getItemOnCursor();
        if (cursor == null || cursor.getType().isAir()) {
            player.setItemOnCursor(dropped);
            return;
        }
        if (cursor.isSimilar(dropped) && cursor.getAmount() + dropped.getAmount() <= cursor.getMaxStackSize()) {
            cursor.setAmount(cursor.getAmount() + dropped.getAmount());
            player.setItemOnCursor(cursor);
            return;
        }
        giveBack(player, dropped);
    }

    /** Puts a cancelled drop back into the live bag. The signed layout still has it, so it must not be signed away. */
    private static void giveBack(Player player, ItemStack dropped) {
        if (dropped == null || dropped.getType().isAir() || dropped.getAmount() <= 0) {
            return;
        }
        Map<Integer, ItemStack> left = player.getInventory().addItem(dropped.clone());
        if (left.isEmpty()) {
            return;
        }
        ItemStack cursor = player.getItemOnCursor();
        if (cursor == null || cursor.getType().isAir()) {
            player.setItemOnCursor(dropped.clone());
        }
    }

    /**
     * A crafting table grid (not the player's own 2x2 grid). Paper returns the player's location for the 2x2 grid's
     * getLocation(), so the old "getLocation() != null" test matched the player's own inventory too and every
     * slot-only move (click, drag, shift, number keys, offhand swap) was never written to SkyWord.
     */
    private static boolean workbench(Inventory inventory) {
        return inventory instanceof CraftingInventory && inventory.getType() == InventoryType.WORKBENCH;
    }

    private void noteLocal(Player player) {
        if (plugin.hold().offchain(player) || painting.contains(player.getUniqueId())) {
            return;
        }
        Seat seat = seats.get(player.getUniqueId());
        if (seat == null || !seat.loaded) {
            return;
        }
        if (workbench(player.getOpenInventory().getTopInventory())) {
            return;
        }
        if (seat.bagBusy) {
            seat.again = true;
        }
        schedule(player);
    }

    private void schedule(Player player) {
        Seat seat = seats.get(player.getUniqueId());
        if (seat == null || seat.task >= 0) {
            return;
        }
        // Never 0: a 0-tick task that schedules another 0-tick task is processed in the same heartbeat,
        // floods CraftScheduler, and can re-enter flush/sendClick/schedule on the same Server thread stack
        // until the Paper watchdog kills the process. One delayed task is enough; sendWorld already pipes
        // several writes in a single flush.
        seat.task = plugin.getServer().getScheduler().runTaskLater(plugin, () -> {
            seat.task = -1;
            Player online = plugin.getServer().getPlayer(player.getUniqueId());
            if (online != null) {
                flush(online);
            }
        }, 1L).getTaskId();
    }

    private void flush(Player player) {
        Seat seat = seats.get(player.getUniqueId());
        if (seat == null || !seat.loaded || plugin.hold().offchain(player)) {
            return;
        }
        if (seat.flushing) {
            // Already on this seat in the current stack. Do not recurse; a later scheduled pass will run.
            seat.again = true;
            return;
        }
        seat.flushing = true;
        try {
            if (seat.bagBusy && !canPipe(player, seat)) {
                seat.again = true;
                return;
            }
            if (seat.trustLocal || seat.trusted != null) {
                sendTrusted(player, seat);
                return;
            }
            if (!seat.breaks.isEmpty() || !seat.places.isEmpty() || !seat.drops.isEmpty()) {
                show(player, seat);
                sendWorld(player, seat);
                return;
            }
            sendClick(player, seat);
        } finally {
            seat.flushing = false;
        }
    }

    private void sendWorld(Player player, Seat seat) {
        int sent = 0;
        boolean toldFull = false;
        boolean rejected = false;
        while (true) {
            if (sent > 0 && !canPipe(player, seat)) {
                if (!seat.breaks.isEmpty() || !seat.places.isEmpty() || !seat.drops.isEmpty()) {
                    seat.again = true;
                }
                break;
            }
            BigInteger[] target = base(seat);
            List<PendingBreak> breaks = new ArrayList<>();
            List<PendingPlace> places = new ArrayList<>();
            List<PendingDrop> drops = new ArrayList<>();
            if (!seat.breaks.isEmpty()) {
                PendingBreak pending = seat.breaks.get(0);
                BigInteger[] trial = copy(target);
                if (!applyBreak(trial, pending)) {
                    seat.breaks.remove(pending);
                    seat.held.remove(pending.key);
                    restoreBlock(pending.location, pending.rollback);
                    rejected = true;
                    if (!toldFull) {
                        tell(player, "Your inventory is full.", NamedTextColor.RED);
                        toldFull = true;
                    }
                    continue;
                }
                target = trial;
                breaks.add(pending);
            } else if (!seat.places.isEmpty()) {
                PendingPlace pending = seat.places.get(0);
                BigInteger[] trial = copy(target);
                if (!applyPlace(trial, pending)) {
                    seat.places.remove(pending);
                    releasePlace(seat, pending.key);
                    undoPlace(pending);
                    rejected = true;
                    tell(player, "That block is not in the signed inventory.", NamedTextColor.RED);
                    continue;
                }
                target = trial;
                places.add(pending);
            } else if (!seat.drops.isEmpty()) {
                PendingDrop pending = seat.drops.get(0);
                if (pending.slot >= 0 && pending.slot < BAG && isAotv(target[pending.slot])) {
                    seat.drops.remove(pending);
                    tell(player, "The sword stays in the bag.", NamedTextColor.YELLOW);
                    continue;
                }
                BigInteger[] trial = copy(target);
                if (!applyDrop(trial, pending)) {
                    seat.drops.remove(pending);
                    rejected = true;
                    tell(player, "That item is not signed into that slot yet.", NamedTextColor.RED);
                    continue;
                }
                target = trial;
                drops.add(pending);
            } else {
                if (sent == 0) {
                    if (rejected) {
                        show(player, seat);
                    }
                    sendClick(player, seat);
                }
                break;
            }
            if (dirty(committed(seat), target).isEmpty()) {
                for (PendingBreak pending : breaks) {
                    seat.breaks.remove(pending);
                    seat.held.remove(pending.key);
                    if (pending.items.length == 0) {
                        pending.location.getBlock().setType(Material.AIR);
                    }
                    if (pending.forgetPlaced) {
                        placed.remove(pending.key);
                    }
                }
                for (PendingPlace pending : places) {
                    seat.places.remove(pending);
                    releasePlace(seat, pending.key);
                    if (pending.mark) {
                        placed.add(pending.key);
                    }
                    refreshPlace(pending);
                }
                seat.drops.removeAll(drops);
                show(player, seat);
                continue;
            }
            if (seat.flights > 0 && !pipeable(player, seat, target)) {
                // In-flight writes and this action cannot ride the pipeline (several batches, a blade, a collection word):
                // leave it pending; the last flight to land schedules it.
                seat.again = true;
                break;
            }
            seat.breaks.removeAll(breaks);
            seat.places.removeAll(places);
            seat.drops.removeAll(drops);
            sendLayout(player, seat, target, breaks, places, drops);
            sent++;
        }
        if (rejected && sent == 0) {
            show(player, seat);
        }
    }

    /**
     * Signs the live bag as it is now. The live bag already shows every pending break, place, and drop,
     * so they ride in the same write and settle with its receipt.
     */
    private void sendTrusted(Player player, Seat seat) {
        if (craftGridBusy(player)) {
            return;
        }
        ItemStack cursor = player.getItemOnCursor();
        if (cursor != null && !cursor.getType().isAir()) {
            schedule(player);
            return;
        }
        BigInteger[] target = liveWords(player);
        seat.trusted = null;
        seat.trustLocal = false;
        if (!seat.hooks.isEmpty()) {
            if (seat.flying == null) {
                seat.flying = new ArrayList<>();
            }
            seat.flying.addAll(seat.hooks);
            seat.hooks.clear();
        }
        List<PendingBreak> breaks = new ArrayList<>(seat.breaks);
        List<PendingPlace> places = new ArrayList<>(seat.places);
        List<PendingDrop> drops = new ArrayList<>(seat.drops);
        seat.breaks.clear();
        seat.places.clear();
        seat.drops.clear();
        if (dirty(seat.words, target).isEmpty()) {
            if (!breaks.isEmpty() || !places.isEmpty() || !drops.isEmpty()) {
                finishLayout(player.getUniqueId(), target, List.of(), 0, null, breaks, places, drops, true);
            }
            dropSnaps(seat);
            seat.trustFails = 0;
            resolveHooks(seat, true);
            return;
        }
        sendLayout(player, seat, target, breaks, places, drops, true);
        if (!seat.bagBusy) {
            resolveHooks(seat, true); // nothing to sign after all
        }
    }

    private void sendClick(Player player, Seat seat) {
        ItemStack cursor = player.getItemOnCursor();
        if (cursor != null && !cursor.getType().isAir()) {
            if (!seat.cursorNoted) {
                seat.cursorNoted = true;
                tell(player, "Put the cursor item into a slot.", NamedTextColor.YELLOW);
            }
            // Do not reschedule from here: a 0/1-tick poll while the cursor stays filled livelocks the Server thread.
            // The next inventory event calls noteLocal/schedule when the cursor is put down.
            return;
        }
        seat.cursorNoted = false;
        if (craftGridBusy(player)) {
            return;
        }
        BigInteger[] live = liveWords(player);
        if (!sameTotals(seat.words, live)) {
            paint(player, seat.words);
            return;
        }
        if (dirty(seat.words, live).isEmpty()) {
            return;
        }
        if (dirty(seat.words, live).size() > 8) {
            tell(player, "Move fewer stacks at once.", NamedTextColor.YELLOW);
            paint(player, seat.words);
            return;
        }
        plugin.getLogger().info("Slot move write for " + player.getName() + ": " + dirty(seat.words, live).size() + " slot(s) " + dirty(seat.words, live) + ".");
        sendLayout(player, seat, live, List.of(), List.of(), List.of());
    }

    private void sendLayout(
            Player player,
            Seat seat,
            BigInteger[] target,
            List<PendingBreak> breaks,
            List<PendingPlace> places,
            List<PendingDrop> drops
    ) {
        sendLayout(player, seat, target, breaks, places, drops, false);
    }

    private void sendLayout(
            Player player,
            Seat seat,
            BigInteger[] target,
            List<PendingBreak> breaks,
            List<PendingPlace> places,
            List<PendingDrop> drops,
            boolean trusted
    ) {
        List<Batch> batches = batches(committed(seat), target);
        if (batches.isEmpty()) {
            return;
        }
        if (!trusted && pipeable(player, seat, target)) {
            sendPipelined(player, seat, target, batches.get(0), breaks, places, drops);
            return;
        }
        seat.bagBusy = true;
        UUID id = player.getUniqueId();
        Profile profile = plugin.profiles().get(id);
        BigInteger[] next = copy(target);
        List<String[][]> metas = new ArrayList<>();
        for (Batch batch : batches) {
            metas.add(gearMeta(player, batch.slots, batch.words));
        }
        plugin.getServer().getScheduler().runTaskAsynchronously(plugin, () -> {
            Exception failure = null;
            int landed = 0;
            try {
                for (int b = 0; b < batches.size(); b++) {
                    Batch batch = batches.get(b);
                    String[][] meta = metas.get(b);
                    plugin.wallets().writeWords(profile, batch.slots, batch.words, meta[0], meta[1], meta[2], meta[3]);
                    landed++;
                    if (plugin.wallets().hasGearMint(batch.words)) {
                        BigInteger[] onchain = plugin.wallets().wordsOf(profile.wallet);
                        for (int slot : batch.slots) {
                            if (slot >= 0 && slot < BAG && slot < onchain.length) {
                                next[slot] = onchain[slot] == null ? ZERO : onchain[slot];
                            }
                        }
                    }
                }
            } catch (Exception exception) {
                failure = exception;
            }
            int done = landed;
            Exception error = failure;
            plugin.getServer().getScheduler().runTask(plugin, () ->
                    finishLayout(id, next, batches, done, error, breaks, places, drops, trusted));
        });
    }

    // ===== Pipelined world writes =====
    // Several SkyWord.write txs can be in flight for one player (PIPE_MAX). Each flight is one gameplay action
    // (one break, place or drop) as one write, built on the bag the previous flight left (seat.pipeWords). write()
    // sets absolute values and the purse's nonces keep the flights in order. Sends are serial per player (nonce
    // order only); receipt waits run in parallel per flight and never share a queue with another player. Flights
    // are settled in order. The first real failure (revert or a dropped tx) stops new sends, waits for everything
    // in flight to resolve and then settles all flights in order: the landed ones apply their slots, the failed
    // ones roll back exactly like a single failed write (blocks restored, bag repainted from the signed state).
    // A late receipt with status 1 is a success, never a rollback.

    private static final int PIPE_MAX = 12;
    private static final int FLIGHT_QUEUED = 0;
    private static final int FLIGHT_SENT = 1;
    private static final int FLIGHT_OK = 2;
    private static final int FLIGHT_FAILED = 3;
    private static final int FLIGHT_SUPERSEDED = 4;

    /** chain.bag-pipeline: "off", "dev" (dev-accounts only) or "all" (the default: every player). */
    private boolean pipelineOn(Player player) {
        String mode = plugin.getConfig().getString("chain.bag-pipeline", "all");
        if (mode == null) {
            return false;
        }
        mode = mode.trim().toLowerCase(java.util.Locale.ROOT);
        if (mode.equals("all")) {
            return true;
        }
        return mode.equals("dev") && plugin.auth() != null && plugin.auth().isDev(player);
    }

    private static boolean plain(BigInteger word) {
        return word == null || word.shiftRight(64).signum() == 0;
    }

    private boolean pipeable(Player player, Seat seat, BigInteger[] target) {
        if (!pipelineOn(player) || seat.clearing || seat.pipeFail || seat.flights >= PIPE_MAX
                || seat.trustLocal || seat.trusted != null || !seat.hooks.isEmpty() || seat.flying != null || !seat.snaps.isEmpty()) {
            return false;
        }
        BigInteger[] from = committed(seat);
        List<Integer> slots = dirty(from, target);
        if (slots.isEmpty() || slots.size() > 8) {
            return false;
        }
        for (int slot : slots) {
            if (!plain(from[slot]) || !plain(target[slot]) || (slot == STAR && target[slot].signum() != 0)) {
                return false;
            }
        }
        return true;
    }

    /** True when a flush may send another world write while earlier ones are still in flight. */
    private boolean canPipe(Player player, Seat seat) {
        if (!(seat.flights > 0 && seat.flights < PIPE_MAX && !seat.pipeFail && pipelineOn(player)
                && !seat.trustLocal && seat.trusted == null && !seat.clearing
                && (!seat.breaks.isEmpty() || !seat.places.isEmpty() || !seat.drops.isEmpty()))) {
            return false;
        }
        Profile profile = plugin.profiles().get(player.getUniqueId());
        return plugin.wallets().canReserve(profile);
    }

    private void sendPipelined(
            Player player,
            Seat seat,
            BigInteger[] target,
            Batch batch,
            List<PendingBreak> breaks,
            List<PendingPlace> places,
            List<PendingDrop> drops
    ) {
        UUID id = player.getUniqueId();
        Profile profile = plugin.profiles().get(id);
        Flight flight = new Flight(batch, breaks, places, drops);
        seat.pipe.addLast(flight);
        seat.flights = seat.pipe.size();
        seat.pipeWords = copy(target);
        seat.bagBusy = true;
        seat.sendQueue.add(flight);
        pumpSends(id, profile, seat);
    }

    private void pumpSends(UUID id, Profile profile, Seat seat) {
        if (!seat.sending.compareAndSet(false, true)) {
            return;
        }
        plugin.getServer().getScheduler().runTaskAsynchronously(plugin, () -> {
            boolean heldForGas = false;
            try {
                Flight flight;
                while ((flight = seat.sendQueue.poll()) != null) {
                    if (seat.pipeFail) {
                        flight.error = new IllegalStateException("An earlier write in this run failed; this one was not sent.");
                        flight.state = FLIGHT_FAILED;
                        continue;
                    }
                    try {
                        flight.hash = plugin.wallets().submitWords(profile, flight.batch.slots, flight.batch.words);
                        flight.state = FLIGHT_SENT;
                        seat.confirmQueue.add(flight);
                        pumpConfirms(id, seat);
                    } catch (Exception exception) {
                        if (noGas(exception)) {
                            // Not sent. Keep earlier in-flight writes; retry this one when reserved STT is freed.
                            flight.error = exception;
                            flight.state = FLIGHT_QUEUED;
                            seat.again = true;
                            Flight rest;
                            while ((rest = seat.sendQueue.poll()) != null) {
                                rest.error = exception;
                                rest.state = FLIGHT_QUEUED;
                            }
                            heldForGas = true;
                            break;
                        }
                        flight.error = exception;
                        flight.state = FLIGHT_FAILED;
                        seat.pipeFail = true;
                    }
                }
            } finally {
                seat.sending.set(false);
                if (!heldForGas && !seat.sendQueue.isEmpty()) {
                    pumpSends(id, profile, seat);
                }
                plugin.getServer().getScheduler().runTask(plugin, () -> settle(id));
            }
        });
    }

    private void pumpConfirms(UUID id, Seat seat) {
        Flight flight;
        while ((flight = seat.confirmQueue.poll()) != null) {
            Flight one = flight;
            plugin.wallets().confirmWriteAsync(one.hash, (receipt, error) -> {
                if (error != null && isPendingReceipt(error)) {
                    // Should not happen: the receipt pump never fails a still-open write.
                    plugin.getLogger().warning("Receipt for " + one.hash + " is still open (" + blame(error)
                            + "); keeping the live bag and continuing to wait.");
                    return;
                }
                if (error != null && isNonceUsed(error)) {
                    one.error = error;
                    one.state = FLIGHT_SUPERSEDED;
                } else if (error != null) {
                    one.error = error;
                    one.state = FLIGHT_FAILED;
                    seat.pipeFail = true;
                } else {
                    one.state = FLIGHT_OK;
                }
                plugin.getServer().getScheduler().runTask(plugin, () -> settle(id));
            });
        }
    }

    /** Main thread. Settles resolved flights in order; after a failure waits until every flight has resolved. */
    private void settle(UUID id) {
        Seat seat = seats.get(id);
        if (seat == null || seat.pipe.isEmpty()) {
            return;
        }
        if (!seat.pipeFail) {
            while (!seat.pipe.isEmpty() && seat.pipe.peekFirst().state == FLIGHT_OK) {
                settleFlight(id, seat, seat.pipe.pollFirst());
                if (seat.pipeFail) {
                    break;
                }
            }
            if (seat.pipe.isEmpty()) {
                seat.pipeFail = false;
                return;
            }
            if (!seat.pipeFail) {
                Flight front = seat.pipe.peekFirst();
                if (front != null && front.state == FLIGHT_SUPERSEDED) {
                    while (!seat.pipe.isEmpty() && seat.pipe.peekFirst().state == FLIGHT_SUPERSEDED) {
                        Flight gone = seat.pipe.pollFirst();
                        plugin.getLogger().warning("Bag write " + gone.hash
                                + " lost its nonce to another signature; not rolling the bag back, reloading from Shannon.");
                    }
                    seat.flights = seat.pipe.size();
                    seat.bagBusy = seat.flights > 0;
                    Player player = plugin.getServer().getPlayer(id);
                    if (player != null && !plugin.hold().offchain(player)) {
                        String message = "A previous signature was replaced on Shannon. Reloading your bag from the chain.";
                        if (!message.equals(seat.bagFailTold)) {
                            seat.bagFailTold = message;
                            tell(player, message, NamedTextColor.YELLOW);
                        }
                        login(player, false);
                    }
                    if (player != null && (seat.again || !seat.breaks.isEmpty() || !seat.places.isEmpty() || !seat.drops.isEmpty())) {
                        schedule(player);
                    }
                    return;
                }
                if (front != null && front.state == FLIGHT_QUEUED) {
                    Profile profile = plugin.profiles().get(id);
                    if (noGas(front.error)) {
                        boolean others = false;
                        for (Flight flight : seat.pipe) {
                            if (flight.state == FLIGHT_SENT || flight.state == FLIGHT_OK) {
                                others = true;
                                break;
                            }
                        }
                        // An unsent no-gas write cannot become sendable until reserved STT is freed or /deposit lands.
                        // Fail and revert those actions now. Never tight-loop pumpSends: a cheaper canReserve used to
                        // retry for minutes while inventory and blocks stayed optimistic.
                        if (!others || profile == null || !plugin.wallets().canReserve(profile)) {
                            front.state = FLIGHT_FAILED;
                            seat.pipeFail = true;
                            for (Flight flight : seat.pipe) {
                                if (flight.state == FLIGHT_QUEUED) {
                                    flight.state = FLIGHT_FAILED;
                                    if (flight.error == null) {
                                        flight.error = front.error;
                                    }
                                }
                            }
                            if (others) {
                                rollbackUnsent(id, seat);
                                tellNeedGas(id, seat, "Not enough STT for gas, use /deposit. Your items are safe; waiting for earlier signatures to land or for /deposit.");
                                return;
                            }
                        } else {
                            tellNeedGas(id, seat, "Not enough STT for gas, use /deposit. Your items are safe; waiting for earlier signatures to land or for /deposit.");
                            return;
                        }
                    } else if (profile != null) {
                        for (Flight flight : seat.pipe) {
                            if (flight.state == FLIGHT_QUEUED && !seat.sendQueue.contains(flight)) {
                                seat.sendQueue.add(flight);
                            }
                        }
                        pumpSends(id, profile, seat);
                        return;
                    } else {
                        return;
                    }
                } else {
                    return;
                }
            }
        }
        for (Flight flight : seat.pipe) {
            if (flight.state == FLIGHT_QUEUED || flight.state == FLIGHT_SENT) {
                return;
            }
        }
        int failed = 0;
        for (Flight flight : seat.pipe) {
            if (flight.state == FLIGHT_FAILED) {
                failed++;
            }
        }
        Exception first = null;
        for (Flight flight : seat.pipe) {
            if (flight.state == FLIGHT_FAILED && flight.error != null) {
                first = flight.error;
                break;
            }
        }
        plugin.getLogger().warning("Bag pipeline for " + id + ": " + failed + " of " + seat.pipe.size() + " write(s) failed ("
                + blame(first) + "); settling in order.");
        List<Flight> run = new ArrayList<>(seat.pipe);
        seat.pipe.clear();
        for (Flight flight : run) {
            settleFlight(id, seat, flight);
        }
        seat.pipeFail = false;
    }

    private void settleFlight(UUID id, Seat seat, Flight flight) {
        BigInteger[] target = copy(seat.words);
        for (int i = 0; i < flight.batch.slots.length; i++) {
            target[flight.batch.slots[i]] = flight.batch.words[i];
        }
        boolean landed = flight.state == FLIGHT_OK;
        seat.flights = seat.pipe.size();
        if (seat.flights == 0) {
            seat.pipeWords = null;
        }
        // World snapshots belong to a trusted write that may be pending behind the pipeline, never to a pipelined flight.
        List<WorldSnap> keep = new ArrayList<>(seat.snaps);
        seat.snaps.clear();
        try {
            finishLayout(id, target, List.of(flight.batch), landed ? 1 : 0, landed ? null : flight.error,
                    flight.breaks, flight.places, flight.drops, false);
        } finally {
            seat.snaps.addAll(keep);
            seat.bagBusy = seat.flights > 0;
        }
    }

    private void finishLayout(
            UUID id,
            BigInteger[] target,
            List<Batch> batches,
            int done,
            Exception error,
            List<PendingBreak> breaks,
            List<PendingPlace> places,
            List<PendingDrop> drops,
            boolean trusted
    ) {
        Seat seat = seats.get(id);
        if (seat == null) {
            return;
        }
        seat.bagBusy = false;
        Player online = plugin.getServer().getPlayer(id);
        if (trusted && done < batches.size() && online != null && !plugin.hold().offchain(online) && seat.trustFails < 2 && !noGas(error) && !overGasCap(error)) {
            // Retry before any rollback: keep the live bag and the pending world changes, sign again with a fresh nonce.
            for (int i = 0; i < done; i++) {
                applyBatch(seat.words, batches.get(i));
            }
            seat.trustFails++;
            if (seat.flying != null) {
                seat.hooks.addAll(0, seat.flying);
                seat.flying = null;
            }
            seat.breaks.addAll(0, breaks);
            seat.places.addAll(0, places);
            seat.drops.addAll(0, drops);
            seat.trustLocal = true;
            plugin.getLogger().warning("Bag write failed for " + online.getName() + " (try " + seat.trustFails + "), retrying: " + blame(error));
            tell(online, "The inventory signature did not land. Retrying...", NamedTextColor.YELLOW);
            plugin.getServer().getScheduler().runTaskLater(plugin, () -> {
                Player again = plugin.getServer().getPlayer(id);
                if (again != null) {
                    schedule(again);
                }
            }, 30L);
            return;
        }
        if (trusted && done > 0 && done < batches.size()) {
            // Part of a trusted write landed (writes over 8 slots go in several batches). Telling the hooks "rolled
            // back" now would hand back things that are already in the signed bag (stash claim, refunds): a dupe.
            // Keep the live bag and sign the rest once the purse can pay; never report this write as rolled back.
            boolean gas = noGas(error);
            if (!overGasCap(error) && online != null && !plugin.hold().offchain(online) && (gas || seat.trustFails < 30)) {
                for (int i = 0; i < done; i++) {
                    applyBatch(seat.words, batches.get(i));
                }
                if (seat.trustFails == 0 || seat.trustFails % 6 == 0) {
                    tell(online, gas ? "Part of your inventory is signed. The rest waits for gas: use /deposit."
                            : "Part of your inventory is signed. Retrying the rest...", NamedTextColor.YELLOW);
                }
                seat.trustFails++;
                if (seat.flying != null) {
                    seat.hooks.addAll(0, seat.flying);
                    seat.flying = null;
                }
                seat.breaks.addAll(0, breaks);
                seat.places.addAll(0, places);
                seat.drops.addAll(0, drops);
                seat.trustLocal = true;
                plugin.getLogger().warning("Bag write for " + online.getName() + " landed " + done + "/" + batches.size()
                        + " batches, signing the rest later: " + blame(error));
                plugin.getServer().getScheduler().runTaskLater(plugin, () -> {
                    Player again = plugin.getServer().getPlayer(id);
                    if (again != null) {
                        schedule(again);
                    }
                }, 200L);
                return;
            }
            int dropped = seat.flying == null ? 0 : seat.flying.size();
            seat.flying = null;
            plugin.getLogger().warning("Bag write for " + id + " landed " + done + "/" + batches.size() + " batches and cannot finish ("
                    + blame(error) + "); " + dropped + " waiting market callback(s) dropped instead of rolled back (no dupe). Check the stash by hand.");
        }
        if (trusted) {
            if (done < batches.size()) {
                plugin.getLogger().warning("Bag write failed for " + id + " after retries, rolling back: " + blame(error));
                seat.trustLocal = false;
            }
            seat.trustFails = 0;
            resolveHooks(seat, done >= batches.size());
        }
        for (PendingBreak pending : breaks) {
            seat.held.remove(pending.key);
        }
        for (PendingPlace pending : places) {
            releasePlace(seat, pending.key);
        }
        Player player = plugin.getServer().getPlayer(id);
        if (done < batches.size()) {
            for (int i = 0; i < done; i++) {
                applyBatch(seat.words, batches.get(i));
            }
            if (done == 0) {
                for (PendingBreak pending : breaks) {
                    restoreBlock(pending.location, pending.rollback);
                }
                for (PendingPlace pending : places) {
                    undoPlace(pending);
                }
                restoreSnaps(seat, id);
            } else {
                dropSnaps(seat);
            }
            boolean wiping = seat.clearing;
            seat.clearing = false;
            if (isPendingReceipt(error)) {
                plugin.getLogger().warning("Bag write for " + id + " still has no receipt (" + blame(error)
                        + "); keeping the live bag and not rolling back.");
                seat.bagBusy = seat.flights > 0;
                return;
            }
            if (player != null && !plugin.hold().offchain(player)) {
                show(player, seat);
                // Do not chat for later unsent flights in the same run: that alternated with the root
                // error and spammed "An earlier write in this run failed".
                boolean laterUnsent = error != null && error.getMessage() != null
                        && error.getMessage().contains("An earlier write in this run failed");
                if (!laterUnsent) {
                    String message = wiping
                            ? "The purse could not clear the old bag. Rejoin when it can pay the gas."
                            : noGas(error)
                            ? gasFailMessage(id, breaks.isEmpty() && places.isEmpty())
                            : overGasCap(error)
                            ? WalletService.GEAR_MINT_OVER_CAP
                            : "Could not sign that inventory change: " + blame(error) + " Your bag is back to the last signed state.";
                    if (!message.equals(seat.bagFailTold)) {
                        seat.bagFailTold = message;
                        tell(player, message, NamedTextColor.RED);
                        if (noGas(error)) {
                            tellFaucet(player);
                            if (plugin.cookies() != null) {
                                plugin.cookies().warnNeedGas(player);
                            }
                        }
                    }
                }
            }
            if (seat.again || seat.trustLocal || seat.trusted != null || !seat.breaks.isEmpty()) {
                if (player != null) {
                    schedule(player);
                }
            }
            return;
        }
        System.arraycopy(target, 0, seat.words, 0, BAG);
        seat.bagFailTold = null;
        dropSnaps(seat);
        if (player != null && !plugin.hold().offchain(player) && !seat.trustLocal) {
            show(player, seat);
        }
        if (seat.clearing) {
            seat.clearing = false;
            Profile cleared = plugin.profiles().get(id);
            cleared.bagCleared = true;
            plugin.profiles().save(cleared);
            String wallet = cleared.wallet;
            plugin.getServer().getScheduler().runTaskAsynchronously(plugin, () -> {
                try {
                    BigInteger[] onchain = plugin.wallets().wordsOf(wallet);
                    int left = 0;
                    for (BigInteger word : onchain) {
                        if (word != null && word.signum() != 0) {
                            left++;
                        }
                    }
                    plugin.getLogger().info("Bag clear verified for " + wallet + ": SkyWord wordsOf has " + left + " non-empty slots" + (left == 0 ? " (empty)." : "."));
                } catch (Exception exception) {
                    plugin.getLogger().warning("Bag clear check failed for " + wallet + ": " + exception.getMessage());
                }
            });
            if (player != null && !plugin.hold().offchain(player)) {
                player.getEnderChest().clear();
                player.setItemOnCursor(null);
                tell(player, "The old bag is cleared. The cave chest has the starter tools.", NamedTextColor.GOLD);
            }
        }
        for (PendingBreak pending : breaks) {
            if (!pending.placeholder) {
                pending.location.getBlock().setType(Material.AIR);
            }
            if (pending.forgetPlaced) {
                placed.remove(pending.key);
            }
            if (pending.refill) {
                Location location = pending.location.clone();
                plugin.getServer().getScheduler().runTaskLater(plugin, () -> refill(location), 8L);
            }
            plugin.hub().cleared(pending.location, player);
            if (pending.islandResource) {
                plugin.hub().islandRegrow(pending.location, pending.rollback);
            }
            if (player != null && pending.islandResource) {
                plugin.hub().islandCleared(player, pending.rollback);
            }
        }
        for (PendingPlace pending : places) {
            Block block = pending.location.getBlock();
            try {
                block.setBlockData(Bukkit.createBlockData(pending.data));
            } catch (IllegalArgumentException exception) {
                plugin.getLogger().warning("Could not place block data " + pending.data);
            }
            if (pending.mark) {
                placed.add(pending.key);
            }
        }
        if (player != null && (seat.again || seat.trustLocal || seat.trusted != null || !seat.breaks.isEmpty() || !seat.places.isEmpty() || !seat.drops.isEmpty())) {
            schedule(player);
        }
        seat.again = false;
    }

    private void finishCraft(UUID id, int from, int to, int have, TransactionReceipt receipt, Exception error) {
        java.util.function.Consumer<Boolean> hook = craftHooks.remove(id);
        if (hook != null) {
            try {
                hook.accept(error == null && receipt != null);
            } catch (RuntimeException exception) {
                plugin.getLogger().warning("Blade craft hook failed: " + exception);
            }
        }
        Seat seat = seats.get(id);
        if (seat == null) {
            return;
        }
        seat.bagBusy = false;
        Player player = plugin.getServer().getPlayer(id);
        if (error != null || receipt == null) {
            if (player != null && !plugin.hold().offchain(player)) {
                paint(player, seat.words);
                tell(player, blame(error), NamedTextColor.RED);
            }
            if (player != null && (seat.again || seat.trustLocal || !seat.breaks.isEmpty() || seat.trusted != null)) {
                schedule(player);
            }
            return;
        }
        long serial = forgedSerial(receipt);
        if (serial <= 0) {
            if (player != null) {
                tell(player, "The craft landed without a serial. Reloading the bag.", NamedTextColor.YELLOW);
                login(player, false);
            }
            return;
        }
        int left = have - 1;
        if (to != from) {
            seat.words[from] = left <= 0 ? ZERO : stackWord(COBBLE, left);
        }
        seat.words[to] = aotvWord(serial);
        if (player != null && !plugin.hold().offchain(player) && seat.trustLocal) {
            BigInteger[] live = liveWords(player);
            live[to] = aotvWord(serial);
            paint(player, live);
            tell(player, "Voidstep Blade #" + serial + ".", NamedTextColor.DARK_PURPLE);
        } else if (player != null && !plugin.hold().offchain(player)) {
            paint(player, seat.words);
            tell(player, "Voidstep Blade #" + serial + ".", NamedTextColor.DARK_PURPLE);
        }
        if (player != null && (seat.again || seat.trustLocal || !seat.breaks.isEmpty() || seat.trusted != null)) {
            schedule(player);
        }
    }

    private void drainCasts(UUID id, Profile profile) {
        List<Hop> sent = new ArrayList<>();
        List<String> hashes = new ArrayList<>();
        List<Hop> rejected = new ArrayList<>();
        Exception reject = null;
        try {
            while (true) {
                Seat seat = seats.get(id);
                if (seat == null) {
                    break;
                }
                Hop hop = seat.castQueue.poll();
                if (hop == null) {
                    break;
                }
                try {
                    hashes.add(plugin.wallets().submitCast(profile, hop.slot));
                    sent.add(hop);
                } catch (Exception exception) {
                    reject = exception;
                    rejected.add(hop);
                    Hop extra;
                    while ((extra = seat.castQueue.poll()) != null) {
                        rejected.add(extra);
                    }
                    break;
                }
            }
            Exception refused = reject;
            for (Hop hop : rejected) {
                plugin.getServer().getScheduler().runTask(plugin, () -> completeHop(id, hop, refused));
            }
            for (int i = 0; i < sent.size(); i++) {
                Hop hop = sent.get(i);
                String hash = hashes.get(i);
                Exception failure = null;
                try {
                    plugin.wallets().confirmCast(hash);
                } catch (Exception exception) {
                    failure = exception;
                }
                Exception error = failure;
                plugin.getServer().getScheduler().runTask(plugin, () -> completeHop(id, hop, error));
            }
        } finally {
            plugin.getServer().getScheduler().runTask(plugin, () -> {
                Seat seat = seats.get(id);
                if (seat == null) {
                    return;
                }
                seat.castDrain = false;
                if (!seat.castQueue.isEmpty()) {
                    seat.castDrain = true;
                    Profile again = plugin.profiles().get(id);
                    plugin.getServer().getScheduler().runTaskAsynchronously(plugin, () -> drainCasts(id, again));
                }
            });
        }
    }

    private void completeHop(UUID id, Hop hop, Exception error) {
        hop.done = true;
        hop.ok = error == null;
        hop.error = error;
        Seat seat = seats.get(id);
        if (seat == null) {
            return;
        }
        for (Hop pending : seat.hops) {
            if (!pending.done) {
                return;
            }
        }
        Location settle = null;
        boolean failed = false;
        for (Hop pending : seat.hops) {
            if (settle == null) {
                settle = pending.from;
            }
            if (pending.ok) {
                settle = pending.to;
            } else {
                failed = true;
            }
        }
        List<Hop> finished = new ArrayList<>(seat.hops);
        seat.hops.clear();
        Player player = plugin.getServer().getPlayer(id);
        if (!failed) {
            return;
        }
        if (player != null && !plugin.hold().offchain(player) && settle != null && unpaid(player, finished, settle)) {
            player.teleport(settle);
            player.setFallDistance(0);
            player.removePotionEffect(PotionEffectType.SPEED);
            if (plugin.stats() != null) {
                plugin.stats().clearSpeedBoost(player);
            }
        } else if (player == null && settle != null) {
            seat.snapBack = settle;
        }
        Exception blame = null;
        for (Hop pending : finished) {
            if (!pending.ok) {
                blame = pending.error;
                break;
            }
        }
        if (player != null) {
            tell(player, blame(blame), NamedTextColor.RED);
        }
        Profile profile = plugin.profiles().get(id);
        Location back = settle;
        plugin.getServer().getScheduler().runTaskAsynchronously(plugin, () -> {
            BigInteger combat = null;
            try {
                combat = plugin.wallets().combatOf(profile.wallet);
            } catch (Exception exception) {
                plugin.getLogger().warning("Cast chain could not reread mana: " + trim(exception.getMessage()));
            }
            BigInteger landed = combat;
            plugin.getServer().getScheduler().runTask(plugin, () -> {
                Seat current = seats.get(id);
                if (current != null && landed != null) {
                    current.combat = landed;
                }
                Player online = plugin.getServer().getPlayer(id);
                if (online == null || plugin.hold().offchain(online)) {
                    return;
                }
                if (back != null && unpaid(online, finished, back)) {
                    online.teleport(back);
                    online.setFallDistance(0);
                }
                online.removePotionEffect(PotionEffectType.SPEED);
                if (plugin.stats() != null) {
                    plugin.stats().clearSpeedBoost(online);
                }
                if (current != null) {
                    reapplySpeed(online, current.combat);
                }
            });
        });
    }

    private void loginLanded(Player player, boolean fromCreative, BigInteger[] words, BigInteger combat, List<BigInteger> orphans) {
        if (!player.isOnline()) {
            return;
        }
        if (player.getGameMode() == GameMode.CREATIVE && !fromCreative) {
            return;
        }
        Seat seat = seats.computeIfAbsent(player.getUniqueId(), ignored -> new Seat());
        for (int i = 0; i < BAG; i++) {
            seat.words[i] = i < words.length && words[i] != null ? words[i] : ZERO;
        }
        seat.combat = combat == null ? ZERO : combat;
        seat.loaded = true;
        seat.loginTries = 0;
        ItemStack[] ender = pendingEnder.remove(player.getUniqueId());
        if (ender != null) {
            player.getEnderChest().setContents(ender);
        }
        boolean pendingWorld = !seat.breaks.isEmpty() || !seat.places.isEmpty() || !seat.drops.isEmpty();
        if (!seat.bagBusy && !pendingWorld) {
            seat.held.clear();
            seat.placing.clear();
            seat.trusted = null;
            seat.trustLocal = false;
            seat.trustFails = 0;
            seat.again = false;
        }
        BigInteger[] sane = sanitize(player, seat.words);
        int restored = 0;
        List<BigInteger> restoredWords = new ArrayList<>();
        if (orphans != null && !orphans.isEmpty() && !pendingWorld && !seat.bagBusy) {
            // One write moves at most 8 slots; anything left comes back on the next login.
            int room = 8 - dirty(seat.words, sane).size();
            for (BigInteger word : orphans) {
                if (restored >= room) {
                    break;
                }
                if (isGear(word) && HoldItems.stack(plugin, itemId(word), 1, 0) == null) {
                    continue;
                }
                int slot = -1;
                for (int s = 0; s < 36; s++) {
                    if (s != STAR && sane[s].equals(ZERO)) {
                        slot = s;
                        break;
                    }
                }
                if (slot < 0) {
                    break;
                }
                sane[slot] = word;
                restoredWords.add(word);
                restored++;
            }
            if (restored > 0) {
                plugin.getLogger().info("Restoring " + restored + " owned NFT(s) for " + player.getName()
                        + " into empty bag slots (owned and locked onchain, missing from the bag).");
                tell(player, "Restoring " + restored + " item(s) you own onchain into your bag.", NamedTextColor.GREEN);
                Profile owner = plugin.profiles().get(player.getUniqueId());
                List<Long> back = takeHidden(owner == null ? null : owner.wallet, restoredWords);
                if (!back.isEmpty()) {
                    tell(player, back.size() + " item(s) you dropped earlier were only hidden and are back. "
                            + "Press Q on one to destroy it.", NamedTextColor.YELLOW);
                }
            } else if (!orphans.isEmpty()) {
                tell(player, "Free a bag slot and log in again to get back items you own onchain.", NamedTextColor.YELLOW);
            }
        }
        boolean dropped = !Arrays.equals(sane, seat.words);
        paint(player, sane);
        if (dropped && !pendingWorld && !seat.bagBusy) {
            // Sign the cleaned layout so the chain matches what the server accepts.
            seat.trustLocal = true;
            schedule(player);
        }
        if (!seat.words[STAR].equals(ZERO)) {
            boolean moved = seat.hidden8.equals(ZERO);
            plugin.getLogger().info("SkyWord slot 8 (menu star) held item data for " + player.getName()
                    + (moved ? "; moved it to a free slot, signing the corrected layout." : "; bag full, kept on chain until a slot frees up."));
            if (moved && !pendingWorld && !seat.bagBusy) {
                schedule(player);
            }
        }
        if (pendingWorld) {
            show(player, seat);
            if (!seat.bagBusy) {
                schedule(player);
            }
        }
        if (seat.snapBack != null) {
            player.teleport(seat.snapBack);
            player.removePotionEffect(PotionEffectType.SPEED);
            if (plugin.stats() != null) {
                plugin.stats().clearSpeedBoost(player);
            }
            seat.snapBack = null;
        }
        plugin.hold().releaseChain(player);
        reapplySpeed(player, seat.combat);
        tell(player, fromCreative
                ? "Survival. This inventory is the chain again."
                : "This inventory is the chain. Breaks and teleports happen now and roll back if the signature fails.", NamedTextColor.GREEN);
        freshBag(player, 0);
    }

    private void freshBag(Player player, int attempt) {
        if (!player.isOnline() || player.getGameMode() == GameMode.CREATIVE) {
            return;
        }
        Profile profile = plugin.profiles().get(player.getUniqueId());
        if (profile.bagCleared) {
            return;
        }
        Seat seat = seats.get(player.getUniqueId());
        boolean busy = seat == null
                || !seat.loaded
                || seat.bagBusy
                || seat.clearing
                || !seat.breaks.isEmpty()
                || !seat.places.isEmpty()
                || !seat.drops.isEmpty();
        if (busy) {
            if (attempt < 20) {
                plugin.getServer().getScheduler().runTaskLater(plugin, () -> freshBag(player, attempt + 1), 20L);
            }
            return;
        }
        player.getEnderChest().clear();
        player.setItemOnCursor(null);
        BigInteger[] empty = new BigInteger[BAG];
        Arrays.fill(empty, ZERO);
        if (dirty(seat.words, empty).isEmpty()) {
            profile.bagCleared = true;
            plugin.profiles().save(profile);
            paint(player, empty);
            return;
        }
        tell(player, "Clearing the old bag. The purse pays the gas.", NamedTextColor.YELLOW);
        seat.clearing = true;
        sendLayout(player, seat, empty, List.of(), List.of(), List.of());
    }

    private void loginFailed(Player player, boolean fromCreative, Exception exception) {
        if (!player.isOnline()) {
            return;
        }
        Seat seat = seats.computeIfAbsent(player.getUniqueId(), ignored -> new Seat());
        seat.loginTries++;
        plugin.getLogger().warning("Could not read the word bag: " + trim(exception.getMessage()));
        if (seat.loginTries < 3) {
            tell(player, "Shannon did not return the inventory. Trying again.", NamedTextColor.RED);
            plugin.getServer().getScheduler().runTaskLater(plugin, () -> login(player, fromCreative), 40L);
            return;
        }
        if (fromCreative) {
            plugin.hold().keepCreative(player);
            return;
        }
        tell(player, "Shannon did not return the inventory.", NamedTextColor.RED);
    }

    private void tickMana() {
        for (Player player : plugin.getServer().getOnlinePlayers()) {
            if (plugin.hold().offchain(player)) {
                continue;
            }
            Seat seat = seats.get(player.getUniqueId());
            if (seat == null || !seat.loaded) {
                continue;
            }
            if (plugin.stats() != null) {
                plugin.stats().chainMana(player, manaNow(seat), MAX_MANA);
            } else {
                player.sendActionBar(Component.text("Mana " + manaNow(seat) + "/" + MAX_MANA, NamedTextColor.AQUA));
            }
        }
    }

    private void refill(Location location) {
        Block now = location.getBlock();
        if (!generator(now)) {
            return;
        }
        Material type = now.getType();
        if (type.isAir() || type == Material.WATER || type == Material.LAVA || type == Material.OBSIDIAN || type == Material.STONE || type == Material.COBBLESTONE) {
            now.setType(Material.COBBLESTONE);
        }
    }

    private boolean generator(Block block) {
        return plugin.islands().isGenerator(block);
    }

    private boolean applyBreak(BigInteger[] target, PendingBreak pending) {
        for (int i = 0; i < pending.items.length; i++) {
            if (!addItem(target, pending.items[i], pending.counts[i])) {
                return false;
            }
        }
        return true;
    }

    private boolean addItem(BigInteger[] target, int item, int amount) {
        int left = amount;
        int max = maxStack(item);
        for (int slot = 0; slot < 36 && left > 0; slot++) {
            if (slot == STAR) {
                continue;
            }
            BigInteger word = target[slot];
            if (!isFungible(word) || itemId(word) != item || count(word) <= 0) {
                continue;
            }
            int room = max - count(word);
            if (room <= 0) {
                continue;
            }
            int move = Math.min(room, left);
            target[slot] = stackWord(item, count(word) + move);
            left -= move;
        }
        for (int slot = 0; slot < 36 && left > 0; slot++) {
            if (slot == STAR || !target[slot].equals(ZERO)) {
                continue;
            }
            int move = Math.min(max, left);
            target[slot] = stackWord(item, move);
            left -= move;
        }
        return left == 0;
    }

    private boolean applyPlace(BigInteger[] target, PendingPlace pending) {
        if (pending.slot < 0 || pending.slot >= BAG) {
            return false;
        }
        BigInteger word = target[pending.slot];
        if (!isFungible(word) || itemId(word) != pending.item || count(word) < 1) {
            return false;
        }
        int next = count(word) - 1;
        target[pending.slot] = next == 0 ? ZERO : stackWord(pending.item, next);
        return true;
    }

    private boolean applyDrop(BigInteger[] target, PendingDrop pending) {
        if (pending.slot < 0 || pending.slot >= BAG) {
            return false;
        }
        BigInteger word = target[pending.slot];
        if (count(word) < pending.amount || itemId(word) == 0) {
            return false;
        }
        if (isAotv(word)) {
            return false;
        }
        int next = count(word) - pending.amount;
        target[pending.slot] = next <= 0 ? ZERO : stackWord(itemId(word), next);
        return true;
    }

    private int maxStack(int item) {
        ItemStack sample = HoldItems.stack(plugin, item, 1, 0);
        if (sample == null) {
            return 64;
        }
        return Math.max(1, Math.min(64, sample.getMaxStackSize()));
    }

    private int cobbleSlot(BigInteger[] words) {
        for (int slot = 0; slot < 36; slot++) {
            if (slot == STAR) {
                continue;
            }
            BigInteger word = words[slot];
            if (isFungible(word) && itemId(word) == COBBLE && count(word) >= 1) {
                return slot;
            }
        }
        return -1;
    }

    private int emptySlot(BigInteger[] words, BigInteger[] shown) {
        for (int slot = 0; slot < 36; slot++) {
            if (slot != STAR && words[slot].equals(ZERO) && shown[slot].equals(ZERO)) {
                return slot;
            }
        }
        return -1;
    }

    /**
     * Load-time sanity check (never trust the chain blindly): a word must be a known item with a sane count,
     * a SkyGear token of the configured collection, or a Voidstep Blade. Anything else is dropped from the view and logged;
     * the next signed write clears it onchain.
     */
    private BigInteger[] sanitize(Player player, BigInteger[] words) {
        BigInteger[] out = Arrays.copyOf(words, words.length);
        for (int i = 0; i < out.length; i++) {
            BigInteger word = out[i];
            if (word == null || word.signum() == 0) {
                out[i] = ZERO;
                continue;
            }
            boolean ok;
            if (isFungible(word)) {
                int item = itemId(word);
                int n = count(word);
                ok = n > 0 && n <= maxStack(item) && HoldItems.stack(plugin, item, 1, 0) != null
                        && word.shiftRight(48).and(MASK16).signum() == 0 && word.shiftRight(224).signum() == 0;
            } else if (isGear(word)) {
                // SkyGear tokens (tools, weapons, armor): one item with a serial, minted by the bag contract.
                ok = serial(word) > 0 && HoldItems.stack(plugin, itemId(word), 1, 0) != null;
            } else {
                ok = isAotv(word);
            }
            if (!ok) {
                plugin.getLogger().warning("Chain sanity: dropped slot " + i + " word 0x" + word.toString(16) + " for "
                        + player.getName() + " (not an item the server accepts).");
                out[i] = ZERO;
            }
        }
        return out;
    }

    /** /withdraw blade <address>: the Voidstep Blade in hand leaves the game for the player's main wallet (server-attested). */
    boolean withdrawNft(Player player, String to) {
        Seat seat = seats.get(player.getUniqueId());
        if (plugin.hold().offchain(player) || seat == null || !seat.loaded) {
            tell(player, "The chain inventory is still loading.", NamedTextColor.RED);
            return false;
        }
        int slot = player.getInventory().getHeldItemSlot();
        Long gear = gearSerial(player.getInventory().getItem(slot));
        if (gear != null && slot != STAR && isGear(seat.words[slot]) && serial(seat.words[slot]) == gear) {
            return withdrawGear(player, to, slot, gear);
        }
        return withdrawBlade(player, to);
    }

    boolean withdrawBlade(Player player, String to) {
        Seat seat = seats.get(player.getUniqueId());
        if (plugin.hold().offchain(player) || seat == null || !seat.loaded) {
            tell(player, "The chain inventory is still loading.", NamedTextColor.RED);
            return false;
        }
        if (busy(player)) {
            tell(player, "A signature is already in flight. Try again in a moment.", NamedTextColor.YELLOW);
            return false;
        }
        int slot = player.getInventory().getHeldItemSlot();
        Long serial = swordSerial(player.getInventory().getItem(slot));
        if (serial == null || slot == STAR || !isAotv(seat.words[slot]) || serial(seat.words[slot]) != serial) {
            tell(player, "Hold the Voidstep Blade you want to withdraw.", NamedTextColor.RED);
            return false;
        }
        seat.bagBusy = true;
        tell(player, "Signing the withdraw of Voidstep Blade #" + serial + " to " + WalletService.shortAddress(to) + ".", NamedTextColor.GRAY);
        UUID id = player.getUniqueId();
        Profile profile = plugin.profiles().get(id);
        plugin.getServer().getScheduler().runTaskAsynchronously(plugin, () -> {
            Exception failure = null;
            TransactionReceipt receipt = null;
            try {
                receipt = plugin.wallets().withdrawNft(profile, slot, to);
            } catch (Exception exception) {
                failure = exception;
            }
            Exception error = failure;
            String hash = receipt == null ? null : receipt.getTransactionHash();
            plugin.getServer().getScheduler().runTask(plugin, () -> {
                Seat now = seats.get(id);
                if (now == null) {
                    return;
                }
                now.bagBusy = false;
                Player online = plugin.getServer().getPlayer(id);
                if (error != null) {
                    if (online != null) {
                        tell(online, noGas(error) ? "Not enough STT for gas, use /deposit." : "Withdraw failed: " + blame(error), NamedTextColor.RED);
                    }
                    return;
                }
                now.words[slot] = ZERO;
                if (online != null) {
                    ItemStack held = online.getInventory().getItem(slot);
                    Long still = swordSerial(held);
                    if (still != null && still.longValue() == serial.longValue()) {
                        online.getInventory().setItem(slot, null);
                    } else {
                        paint(online, now.words);
                    }
                    online.sendMessage(plugin.realm().txLine("Voidstep Blade #" + serial + " is now on " + WalletService.shortAddress(to) + ". /deposit-nft " + serial + " brings it back.", hash));
                }
                if (online != null && (now.again || now.trustLocal || !now.breaks.isEmpty() || now.trusted != null)) {
                    schedule(online);
                }
            });
        });
        return true;
    }

    private boolean withdrawGear(Player player, String to, int slot, long serial) {
        Seat seat = seats.get(player.getUniqueId());
        if (busy(player)) {
            tell(player, "A signature is already in flight. Try again in a moment.", NamedTextColor.YELLOW);
            return false;
        }
        seat.bagBusy = true;
        tell(player, "Signing the withdraw of item #" + serial + " to " + WalletService.shortAddress(to) + ".", NamedTextColor.GRAY);
        UUID id = player.getUniqueId();
        Profile profile = plugin.profiles().get(id);
        plugin.getServer().getScheduler().runTaskAsynchronously(plugin, () -> {
            Exception failure = null;
            TransactionReceipt receipt = null;
            try {
                receipt = plugin.wallets().withdrawGear(profile, slot, to);
            } catch (Exception exception) {
                failure = exception;
            }
            Exception error = failure;
            String hash = receipt == null ? null : receipt.getTransactionHash();
            plugin.getServer().getScheduler().runTask(plugin, () -> {
                Seat now = seats.get(id);
                if (now == null) {
                    return;
                }
                now.bagBusy = false;
                Player online = plugin.getServer().getPlayer(id);
                if (error != null) {
                    if (online != null) {
                        tell(online, noGas(error) ? "Not enough STT for gas, use /deposit." : "Withdraw failed: " + blame(error), NamedTextColor.RED);
                    }
                    return;
                }
                now.words[slot] = ZERO;
                if (online != null) {
                    ItemStack held = online.getInventory().getItem(slot);
                    Long still = gearSerial(held);
                    if (still != null && still.longValue() == serial) {
                        online.getInventory().setItem(slot, null);
                    } else {
                        paint(online, now.words);
                    }
                    online.sendMessage(plugin.realm().txLine("Item #" + serial + " is now on " + WalletService.shortAddress(to) + ". /deposit-nft gear " + serial + " brings it back.", hash));
                }
                if (online != null && (now.again || now.trustLocal || !now.breaks.isEmpty() || now.trusted != null)) {
                    schedule(online);
                }
            });
        });
        return true;
    }

    /** /deposit-nft gear <serial>: a SkyGear token the game wallet owns again goes into a free slot. */
    boolean depositGear(Player player, long serial) {
        Seat seat = seats.get(player.getUniqueId());
        if (plugin.hold().offchain(player) || seat == null || !seat.loaded) {
            tell(player, "The chain inventory is still loading.", NamedTextColor.RED);
            return false;
        }
        if (busy(player)) {
            tell(player, "A signature is already in flight. Try again in a moment.", NamedTextColor.YELLOW);
            return false;
        }
        BigInteger[] base = base(seat);
        int slot = emptySlot(seat.words, base);
        if (slot < 0 || player.getInventory().getItem(slot) != null) {
            tell(player, "Free an inventory slot first.", NamedTextColor.RED);
            return false;
        }
        seat.bagBusy = true;
        UUID id = player.getUniqueId();
        Profile profile = plugin.profiles().get(id);
        tell(player, "Checking item #" + serial + " on Somnia.", NamedTextColor.GRAY);
        plugin.getServer().getScheduler().runTaskAsynchronously(plugin, () -> {
            Exception failure = null;
            TransactionReceipt receipt = null;
            try {
                String owner = plugin.wallets().gearOwner(serial);
                if (owner == null || !owner.equalsIgnoreCase(profile.wallet)) {
                    throw new IllegalStateException("That item is not in this game wallet.");
                }
                if (plugin.wallets().gearLocked(serial)) {
                    throw new IllegalStateException("That item is already in the game.");
                }
                receipt = plugin.wallets().depositGear(profile, slot, serial);
            } catch (Exception exception) {
                failure = exception;
            }
            Exception error = failure;
            String hash = receipt == null ? null : receipt.getTransactionHash();
            plugin.getServer().getScheduler().runTask(plugin, () -> {
                Seat now = seats.get(id);
                if (now == null) {
                    return;
                }
                now.bagBusy = false;
                Player online = plugin.getServer().getPlayer(id);
                if (error != null) {
                    if (online != null) {
                        tell(online, noGas(error) ? "Not enough STT for gas, use /deposit." : "Deposit failed: " + blame(error), NamedTextColor.RED);
                    }
                    return;
                }
                BigInteger word;
                try {
                    BigInteger[] onchain = plugin.wallets().wordsOf(profile.wallet);
                    word = onchain[slot];
                } catch (Exception exception) {
                    word = gearWord(serial, 0);
                }
                now.words[slot] = word == null ? ZERO : word;
                if (online != null) {
                    paint(online, now.words);
                    online.sendMessage(plugin.realm().txLine("Item #" + serial + " is back in your bag.", hash));
                }
                if (online != null && (now.again || now.trustLocal || !now.breaks.isEmpty() || now.trusted != null)) {
                    schedule(online);
                }
            });
        });
        return true;
    }

    /** /deposit-nft <serial>: a Voidstep Blade the game wallet owns again goes into a free slot (server-checked, attested). */
    boolean depositBlade(Player player, long serial) {
        Seat seat = seats.get(player.getUniqueId());
        if (plugin.hold().offchain(player) || seat == null || !seat.loaded) {
            tell(player, "The chain inventory is still loading.", NamedTextColor.RED);
            return false;
        }
        if (busy(player)) {
            tell(player, "A signature is already in flight. Try again in a moment.", NamedTextColor.YELLOW);
            return false;
        }
        BigInteger[] base = base(seat);
        int slot = emptySlot(seat.words, base);
        if (slot < 0 || player.getInventory().getItem(slot) != null) {
            tell(player, "Free an inventory slot first.", NamedTextColor.RED);
            return false;
        }
        seat.bagBusy = true;
        UUID id = player.getUniqueId();
        Profile profile = plugin.profiles().get(id);
        tell(player, "Checking Voidstep Blade #" + serial + " on Somnia.", NamedTextColor.GRAY);
        plugin.getServer().getScheduler().runTaskAsynchronously(plugin, () -> {
            String problem = null;
            TransactionReceipt receipt = null;
            Exception failure = null;
            try {
                String owner = plugin.wallets().aotvOwner(serial);
                if (owner == null || !owner.equalsIgnoreCase(profile.wallet)) {
                    problem = "Send the blade to your game wallet " + WalletService.shortAddress(profile.wallet) + " first (/deposit shows it).";
                } else if (plugin.wallets().aotvLocked(serial)) {
                    problem = "That blade is already in the game.";
                } else {
                    receipt = plugin.wallets().depositNft(profile, slot, serial);
                }
            } catch (Exception exception) {
                failure = exception;
            }
            String why = problem;
            Exception error = failure;
            String hash = receipt == null ? null : receipt.getTransactionHash();
            plugin.getServer().getScheduler().runTask(plugin, () -> {
                Seat now = seats.get(id);
                if (now == null) {
                    return;
                }
                now.bagBusy = false;
                Player online = plugin.getServer().getPlayer(id);
                if (why != null || error != null) {
                    if (online != null) {
                        tell(online, why != null ? why : noGas(error) ? "Not enough STT for gas, use /deposit." : "Deposit failed: " + blame(error), NamedTextColor.RED);
                    }
                    return;
                }
                now.words[slot] = aotvWord(serial);
                if (online != null) {
                    if (online.getInventory().getItem(slot) == null) {
                        online.getInventory().setItem(slot, aspect(serial));
                    } else {
                        paint(online, now.words);
                    }
                    online.sendMessage(plugin.realm().txLine("Voidstep Blade #" + serial + " is back in your inventory.", hash));
                }
                if (online != null && (now.again || now.trustLocal || !now.breaks.isEmpty() || now.trusted != null)) {
                    schedule(online);
                }
            });
        });
        return true;
    }

    /**
     * Slot 8 is the SkyBlock Menu star and is never an item slot. If chain data still maps an item to slot 8
     * (older layouts), show it in the first free slot (or on a matching stack) instead; the next write signs that move.
     * If the bag is truly full the word stays at 8 (kept on chain, hidden behind the star) until there is room.
     */
    static BigInteger[] reserve(BigInteger[] words, java.util.function.IntUnaryOperator maxStack) {
        BigInteger[] out = Arrays.copyOf(words, words.length);
        BigInteger word = out[STAR];
        if (word == null || word.signum() == 0) {
            return out;
        }
        if (isFungible(word)) {
            int item = itemId(word);
            int max = maxStack.applyAsInt(item);
            for (int slot = 0; slot < 36; slot++) {
                BigInteger other = out[slot];
                if (slot != STAR && isFungible(other) && itemId(other) == item && count(other) > 0
                        && count(other) + count(word) <= max) {
                    out[slot] = stackWord(item, count(other) + count(word));
                    out[STAR] = ZERO;
                    return out;
                }
            }
        }
        for (int slot = 0; slot < 36; slot++) {
            if (slot != STAR && out[slot].signum() == 0) {
                out[slot] = word;
                out[STAR] = ZERO;
                return out;
            }
        }
        return out;
    }

    private ItemStack starOrNull(ItemStack stack) {
        return SbMenu.isStar(plugin, stack) ? stack : null;
    }

    private BigInteger[] base(Seat seat) {
        return reserve(committed(seat), this::maxStack);
    }

    /** The bag as it will be once every pipelined write in flight has landed; the signed bag when nothing is in flight. */
    private static BigInteger[] committed(Seat seat) {
        return seat.pipeWords != null ? seat.pipeWords : seat.words;
    }

    private BigInteger[] liveWords(Player player) {
        BigInteger[] words = new BigInteger[BAG];
        Arrays.fill(words, ZERO);
        ItemStack[] storage = player.getInventory().getStorageContents();
        for (int i = 0; i < storage.length && i < 36; i++) {
            words[i] = pack(storage[i]);
        }
        ItemStack[] armor = player.getInventory().getArmorContents();
        for (int i = 0; i < armor.length && i < 4; i++) {
            words[36 + i] = pack(armor[i]);
        }
        words[40] = pack(player.getInventory().getItemInOffHand());
        // The star slot never carries item data; only a word that could not be moved out yet (full bag) stays there.
        Seat seat = seats.get(player.getUniqueId());
        words[STAR] = seat == null ? ZERO : seat.hidden8;
        return words;
    }

    private void paint(Player player, BigInteger[] words) {
        painting.add(player.getUniqueId());
        words = reserve(words, this::maxStack);
        Seat owner = seats.get(player.getUniqueId());
        if (owner != null) {
            owner.hidden8 = words[STAR] == null ? ZERO : words[STAR];
        }
        ItemStack[] storage = new ItemStack[36];
        ItemStack[] armor = new ItemStack[4];
        for (int i = 0; i < 36; i++) {
            // Never place chain items into the star slot: it belongs to the SkyBlock Menu star.
            storage[i] = i == STAR ? starOrNull(player.getInventory().getItem(STAR)) : unpack(words[i]);
        }
        for (int i = 0; i < 4; i++) {
            armor[i] = unpack(words[36 + i]);
        }
        player.getInventory().setStorageContents(storage);
        player.getInventory().setArmorContents(armor);
        player.getInventory().setItemInOffHand(unpack(words[40]));
        player.setItemOnCursor(null);
        UUID id = player.getUniqueId();
        plugin.getServer().getScheduler().runTask(plugin, () -> {
            painting.remove(id);
            plugin.menu().give(player);
        });
    }

    private BigInteger pack(ItemStack stack) {
        if (stack == null || stack.getType().isAir() || stack.getAmount() <= 0) {
            return ZERO;
        }
        if (stack.hasItemMeta() && stack.getItemMeta().getPersistentDataContainer().has(new NamespacedKey(plugin, "craft-display"), PersistentDataType.BYTE)) {
            return ZERO;
        }
        if (SbMenu.isStar(plugin, stack)) {
            return ZERO;
        }
        Long serial = swordSerial(stack);
        if (serial != null) {
            return aotvWord(serial);
        }
        Long gear = gearSerial(stack);
        int item = HoldItems.id(stack, plugin);
        if (gear != null && item != 0 && !plugin.wallets().gearContract().isBlank()) {
            return gearWord(gear, item);
        }
        if (item == 0) {
            return ZERO;
        }
        if (HoldItems.unique(stack) && !plugin.wallets().gearContract().isBlank()) {
            return gearMintWord(item);
        }
        return stackWord(item, Math.min(64, stack.getAmount()));
    }

    private ItemStack unpack(BigInteger word) {
        if (word == null || word.equals(ZERO)) {
            return null;
        }
        if (isAotv(word)) {
            return aspect(serial(word));
        }
        if (isGear(word)) {
            return gearStack(word);
        }
        if (!isFungible(word)) {
            return null;
        }
        ItemStack stack = HoldItems.stack(plugin, itemId(word), count(word), 0);
        if (stack != null) {
            HoldItems.makeUnbreakable(stack);
        }
        return stack;
    }

    private ItemStack aspect(long serial) {
        ItemStack stack = new ItemStack(Material.NETHERITE_SWORD);
        ItemMeta meta = stack.getItemMeta();
        meta.displayName(Lore.plain("Voidstep Blade", NamedTextColor.DARK_PURPLE));
        meta.lore(List.of(
                Lore.plain("Damage: ", NamedTextColor.GRAY).append(Component.text("+120", NamedTextColor.RED)),
                Lore.plain("Strength: ", NamedTextColor.GRAY).append(Component.text("+100", NamedTextColor.RED)),
                Component.empty(),
                Lore.plain("Ability: Void Step ", NamedTextColor.GOLD).append(Component.text("RIGHT CLICK", NamedTextColor.YELLOW).decoration(net.kyori.adventure.text.format.TextDecoration.BOLD, true)),
                Lore.plain("Blink 8 blocks ahead and gain", NamedTextColor.GRAY),
                Lore.plain("+50 Speed for 3 seconds.", NamedTextColor.GRAY),
                Lore.plain("Mana Cost: ", NamedTextColor.DARK_GRAY).append(Component.text("45", NamedTextColor.DARK_AQUA)),
                Component.empty(),
                Lore.plain("Serial #" + serial + " on Somnia", NamedTextColor.DARK_GRAY),
                Component.empty(),
                Lore.footer(Gear.Rarity.EPIC, "SWORD")
        ));
        meta.addItemFlags(org.bukkit.inventory.ItemFlag.HIDE_ATTRIBUTES, org.bukkit.inventory.ItemFlag.HIDE_UNBREAKABLE);
        meta.getPersistentDataContainer().set(new NamespacedKey(plugin, "aotv"), PersistentDataType.LONG, serial);
        stack.setItemMeta(meta);
        HoldItems.makeUnbreakable(stack);
        return stack;
    }

    private Long swordSerial(ItemStack stack) {
        if (stack == null || stack.getType() != Material.NETHERITE_SWORD || !stack.hasItemMeta()) {
            return null;
        }
        return stack.getItemMeta().getPersistentDataContainer().get(new NamespacedKey(plugin, "aotv"), PersistentDataType.LONG);
    }

    private Long gearSerial(ItemStack stack) {
        long gear = HoldItems.gearOf(plugin, stack);
        return gear > 0 ? gear : null;
    }

    private ItemStack gearStack(BigInteger word) {
        ItemStack stack = HoldItems.stack(plugin, itemId(word), 1, 0);
        if (stack == null) {
            return null;
        }
        long serial = serial(word);
        if (serial > 0) {
            HoldItems.stamp(plugin, stack, serial);
        }
        HoldItems.makeUnbreakable(stack);
        return stack;
    }

    private BigInteger gearMintWord(int item) {
        String contract = plugin.wallets().gearContract();
        BigInteger address = new BigInteger(contract.substring(2), 16);
        return BigInteger.valueOf(Integer.toUnsignedLong(item))
                .or(BigInteger.ONE.shiftLeft(32))
                .or(address.shiftLeft(64));
    }

    private BigInteger gearWord(long serial, int item) {
        return gearMintWord(item).or(BigInteger.valueOf(serial).shiftLeft(224));
    }

    private boolean isGear(BigInteger word) {
        if (word == null || word.equals(ZERO)) {
            return false;
        }
        String contract = plugin.wallets().gearContract();
        if (contract == null || contract.length() < 42) {
            return false;
        }
        BigInteger want = new BigInteger(contract.substring(2), 16);
        return word.shiftRight(64).and(MASK160).equals(want) && count(word) == 1 && itemId(word) != 0;
    }

    private BigInteger aotvWord(long serial) {
        String contract = plugin.wallets().aotvContract();
        BigInteger address = new BigInteger(contract.substring(2), 16);
        return BigInteger.ONE.shiftLeft(32)
                .or(address.shiftLeft(64))
                .or(BigInteger.valueOf(serial).shiftLeft(224));
    }

    private boolean isAotv(BigInteger word) {
        if (word == null || word.equals(ZERO)) {
            return false;
        }
        String contract = plugin.wallets().aotvContract();
        if (contract == null || contract.length() < 42) {
            return false;
        }
        BigInteger want = new BigInteger(contract.substring(2), 16);
        return word.shiftRight(64).and(MASK160).equals(want) && count(word) == 1 && serial(word) > 0;
    }

    private static boolean isFungible(BigInteger word) {
        return word.shiftRight(64).and(MASK160).equals(ZERO);
    }

    private static int itemId(BigInteger word) {
        return word.and(MASK32).intValue();
    }

    private static int count(BigInteger word) {
        return word.shiftRight(32).and(MASK16).intValue();
    }

    private static long serial(BigInteger word) {
        return word.shiftRight(224).and(MASK32).longValue();
    }

    private static BigInteger stackWord(int item, int count) {
        if (item <= 0 || count <= 0) {
            return ZERO;
        }
        return BigInteger.valueOf(item).or(BigInteger.valueOf(Math.min(count, 64)).shiftLeft(32));
    }

    private void show(Player player, Seat seat) {
        if (player == null || !player.isOnline() || plugin.hold().offchain(player)) {
            return;
        }
        paint(player, shown(seat));
    }

    private BigInteger[] shown(Seat seat) {
        BigInteger[] target = base(seat);
        for (PendingBreak pending : seat.breaks) {
            applyBreak(target, pending);
        }
        for (PendingPlace pending : seat.places) {
            applyPlace(target, pending);
        }
        for (PendingDrop pending : seat.drops) {
            applyDrop(target, pending);
        }
        return target;
    }

    /** Bottom half of a tall plant whose top half is being broken, or null. */
    private static Block lowerHalf(Block block) {
        if (!HubManager.isFlora(block.getType()) || !(block.getBlockData() instanceof org.bukkit.block.data.Bisected half)
                || half.getHalf() != org.bukkit.block.data.Bisected.Half.TOP) {
            return null;
        }
        Block lower = block.getRelative(BlockFace.DOWN);
        return lower.getType() == block.getType() ? lower : null;
    }

    /** Removes the bottom half quietly so vanilla never drops its loot as a world item (the bag write carries it). */
    private static void clearLowerHalf(Block lower) {
        if (lower != null) {
            lower.setType(Material.AIR, false);
        }
    }

    /**
     * The other half of a door, bed or tall plant. A place event only names the half the player clicked.
     * Breaking or popping the other half drops a second copy of the item the bag already spent.
     */
    private static Block otherHalf(Block block) {
        if (block == null) {
            return null;
        }
        org.bukkit.block.data.BlockData data = block.getBlockData();
        Block pair = null;
        if (data instanceof org.bukkit.block.data.type.Bed bed) {
            BlockFace face = bed.getPart() == org.bukkit.block.data.type.Bed.Part.HEAD
                    ? bed.getFacing().getOppositeFace()
                    : bed.getFacing();
            pair = block.getRelative(face);
        } else if (data instanceof org.bukkit.block.data.Bisected half) {
            pair = block.getRelative(half.getHalf() == org.bukkit.block.data.Bisected.Half.TOP ? BlockFace.DOWN : BlockFace.UP);
        }
        if (pair == null || pair.getType() != block.getType()) {
            return null;
        }
        if (data instanceof org.bukkit.block.data.type.Bed) {
            return pair.getBlockData() instanceof org.bukkit.block.data.type.Bed ? pair : null;
        }
        return pair.getBlockData() instanceof org.bukkit.block.data.Bisected ? pair : null;
    }

    /**
     * A failed place puts the old block back. The other half of a door, bed or tall plant would otherwise
     * pop and drop the item the bag is about to return.
     */
    private void undoPlace(PendingPlace pending) {
        if (pending.location != null && pending.location.getWorld() != null) {
            Block pair = otherHalf(pending.location.getBlock());
            if (pair != null) {
                pair.setType(Material.AIR, false);
            }
        }
        restoreBlock(pending.location, pending.replaced);
    }

    /** After a place settles, let a block that lost its support pop once. The bag already paid for it. */
    private static void refreshPlace(PendingPlace pending) {
        if (pending.location == null || pending.location.getWorld() == null) {
            return;
        }
        Block block = pending.location.getBlock();
        block.setBlockData(block.getBlockData(), true);
    }

    private void restoreBlock(Location location, String data) {
        if (location == null || data == null || data.isBlank()) {
            return;
        }
        try {
            BlockData restored = Bukkit.createBlockData(data);
            if (HubManager.isFlora(restored.getMaterial()) && restored instanceof org.bukkit.block.data.Bisected half) {
                // Tall grass / tall flowers: the vanilla break took both halves, put both back without physics.
                org.bukkit.block.data.Bisected other = (org.bukkit.block.data.Bisected) restored.clone();
                boolean top = half.getHalf() == org.bukkit.block.data.Bisected.Half.TOP;
                other.setHalf(top ? org.bukkit.block.data.Bisected.Half.BOTTOM : org.bukkit.block.data.Bisected.Half.TOP);
                Block pair = location.getBlock().getRelative(top ? BlockFace.DOWN : BlockFace.UP);
                if (pair.getType().isAir()) {
                    pair.setBlockData(other, false);
                }
                location.getBlock().setBlockData(restored, false);
                return;
            }
            location.getBlock().setBlockData(restored);
        } catch (IllegalArgumentException exception) {
            plugin.getLogger().warning("Could not restore block data " + data);
        }
    }

    private NamespacedKey recipeKey() {
        return new NamespacedKey(plugin, "aspect_of_the_void");
    }

    ItemStack voidResult() {
        ItemStack stack = new ItemStack(Material.NETHERITE_SWORD);
        ItemMeta meta = stack.getItemMeta();
        meta.displayName(Component.text("Voidstep Blade", NamedTextColor.DARK_PURPLE).decoration(net.kyori.adventure.text.format.TextDecoration.ITALIC, false));
        meta.lore(List.of(
                Component.text("Click to sign.", NamedTextColor.YELLOW).decoration(net.kyori.adventure.text.format.TextDecoration.ITALIC, false),
                Component.text("Spends 1 cobblestone.", NamedTextColor.GRAY).decoration(net.kyori.adventure.text.format.TextDecoration.ITALIC, false),
                Component.text("The number appears when the receipt lands.", NamedTextColor.DARK_GRAY).decoration(net.kyori.adventure.text.format.TextDecoration.ITALIC, false)
        ));
        meta.setEnchantmentGlintOverride(true);
        meta.getPersistentDataContainer().set(new NamespacedKey(plugin, "craft-display"), PersistentDataType.BYTE, (byte) 1);
        stack.setItemMeta(meta);
        HoldItems.makeUnbreakable(stack);
        return stack;
    }

    private boolean plainCobbleCraft(CraftingInventory inventory) {
        int stacks = 0;
        for (ItemStack item : inventory.getMatrix()) {
            if (item == null || item.getType().isAir() || item.getAmount() <= 0) {
                continue;
            }
            if (item.getType() != Material.COBBLESTONE || Items.isEnchanted(item, plugin) || swordSerial(item) != null) {
                return false;
            }
            stacks++;
        }
        return stacks == 1;
    }

    private boolean unpaid(Player player, List<Hop> hops, Location settle) {
        Location now = player.getLocation();
        if (near(now, settle)) {
            return false;
        }
        for (Hop hop : hops) {
            if (!hop.ok && near(now, hop.to)) {
                return true;
            }
        }
        return false;
    }

    private boolean near(Location now, Location there) {
        if (now == null || there == null || now.getWorld() == null || there.getWorld() == null) {
            return false;
        }
        if (!now.getWorld().equals(there.getWorld())) {
            return false;
        }
        return now.distanceSquared(there) <= 4.0;
    }

    private BigInteger spent(Seat seat) {
        int left = Math.max(0, manaNow(seat) - MANA_COST);
        long now = System.currentTimeMillis() / 1000L;
        long hp = 100;
        if (seat.combat != null && !seat.combat.equals(ZERO)) {
            long storedHp = seat.combat.shiftRight(96).and(MASK32).longValue();
            if (storedHp > 0) {
                hp = storedHp;
            }
        }
        long speedUntil = now + 3L;
        return BigInteger.valueOf(left)
                .or(BigInteger.valueOf(now).shiftLeft(32))
                .or(BigInteger.valueOf(hp).shiftLeft(96))
                .or(BigInteger.valueOf(speedUntil).shiftLeft(128));
    }

    private void reapplySpeed(Player player, BigInteger combat) {
        if (combat == null || combat.equals(ZERO)) {
            return;
        }
        long until = combat.shiftRight(128).and(MASK64).longValue();
        long now = System.currentTimeMillis() / 1000L;
        if (until <= now) {
            return;
        }
        if (plugin.stats() != null) {
            plugin.stats().setSpeedBoost(player, Math.min(until, now + 3L) * 1000L);
        }
    }

    private int manaNow(Seat seat) {
        if (seat.combat == null || seat.combat.equals(ZERO)) {
            return MAX_MANA;
        }
        int stored = seat.combat.and(MASK32).intValue();
        long stamp = seat.combat.shiftRight(32).and(MASK64).longValue();
        long grown = stored + Math.max(0, System.currentTimeMillis() / 1000L - stamp) * 2L;
        if (grown > MAX_MANA) {
            return MAX_MANA;
        }
        return (int) Math.max(0, grown);
    }

    private Location aim(Player player) {
        org.bukkit.util.Vector dir = player.getLocation().getDirection();
        if (dir.lengthSquared() < 1.0E-6) {
            return null;
        }
        dir.normalize();
        if (pathBlocked(player.getEyeLocation(), dir) || pathBlocked(player.getLocation().clone().add(0, 0.9, 0), dir)) {
            return null;
        }
        Location dest = player.getLocation().clone().add(dir.clone().multiply(8.0));
        if (solid(dest.getBlock())) {
            Block above = dest.getBlock().getRelative(BlockFace.UP);
            if (solid(above) || solid(above.getRelative(BlockFace.UP))) {
                return null;
            }
            dest.setY(above.getY());
        }
        if (solid(dest.getBlock()) || solid(dest.clone().add(0, 1, 0).getBlock())) {
            return null;
        }
        return dest;
    }

    private boolean pathBlocked(Location start, org.bukkit.util.Vector dir) {
        if (start.getWorld() == null) {
            return true;
        }
        var hit = start.getWorld().rayTraceBlocks(start, dir, 8.0, org.bukkit.FluidCollisionMode.NEVER, true);
        if (hit == null || hit.getHitBlock() == null) {
            return false;
        }
        if (hit.getHitBlockFace() != BlockFace.UP) {
            return true;
        }
        Block above = hit.getHitBlock().getRelative(BlockFace.UP);
        return solid(above) || solid(above.getRelative(BlockFace.UP));
    }

    private boolean solid(Block block) {
        Material type = block.getType();
        if (type == Material.LAVA || type == Material.FIRE || type == Material.MAGMA_BLOCK) {
            return true;
        }
        return !block.isPassable();
    }

    private boolean sameTotals(BigInteger[] left, BigInteger[] right) {
        return fungibleTotals(left).equals(fungibleTotals(right)) && uniqueKeys(left).equals(uniqueKeys(right));
    }

    private List<String> uniqueKeys(BigInteger[] words) {
        List<String> keys = new ArrayList<>();
        for (BigInteger word : words) {
            if (word == null || word.equals(ZERO) || isFungible(word)) {
                continue;
            }
            keys.add(word.shiftRight(64).and(MASK160).toString(16) + ":" + serial(word) + ":" + Integer.toUnsignedString(itemId(word)));
        }
        Collections.sort(keys);
        return keys;
    }

    private Map<Integer, Integer> fungibleTotals(BigInteger[] words) {
        Map<Integer, Integer> totals = new HashMap<>();
        for (BigInteger word : words) {
            if (!isFungible(word)) {
                continue;
            }
            int item = itemId(word);
            int amount = count(word);
            if (item == 0 || amount <= 0) {
                continue;
            }
            totals.merge(item, amount, Integer::sum);
        }
        return totals;
    }

    private Set<Long> serials(BigInteger[] words) {
        Set<Long> serials = new HashSet<>();
        for (BigInteger word : words) {
            if (isAotv(word)) {
                serials.add(serial(word));
            } else if (isGear(word)) {
                long serial = serial(word);
                // Keep two collections from colliding; mint sentinels (serial 0) key by item type and slot-independent count via a bag.
                serials.add(serial != 0 ? (serial | (1L << 40)) : (0x40000000000L | Integer.toUnsignedLong(itemId(word))));
            }
        }
        return serials;
    }

    private static List<Integer> dirty(BigInteger[] from, BigInteger[] to) {
        List<Integer> slots = new ArrayList<>();
        for (int slot = 0; slot < BAG; slot++) {
            if (!from[slot].equals(to[slot])) {
                slots.add(slot);
            }
        }
        return slots;
    }

    private static List<Batch> batches(BigInteger[] from, BigInteger[] to) {
        List<Integer> slots = dirty(from, to);
        List<Batch> batches = new ArrayList<>();
        if (slots.isEmpty()) {
            return batches;
        }
        if (slots.size() <= 8) {
            batches.add(batch(to, slots));
            return batches;
        }
        List<Integer> debits = new ArrayList<>();
        List<Integer> credits = new ArrayList<>();
        for (int slot : slots) {
            if (isDebit(from[slot], to[slot])) {
                debits.add(slot);
            } else {
                credits.add(slot);
            }
        }
        chunk(batches, to, debits);
        chunk(batches, to, credits);
        return batches;
    }

    private static boolean isDebit(BigInteger from, BigInteger to) {
        if (to.equals(ZERO)) {
            return true;
        }
        if (from.equals(ZERO)) {
            return false;
        }
        if (isFungible(from) && isFungible(to) && itemId(from) == itemId(to)) {
            return count(to) < count(from);
        }
        return true;
    }

    private static void chunk(List<Batch> batches, BigInteger[] to, List<Integer> slots) {
        for (int start = 0; start < slots.size(); start += 8) {
            batches.add(batch(to, slots.subList(start, Math.min(slots.size(), start + 8))));
        }
    }

    private static Batch batch(BigInteger[] to, List<Integer> slots) {
        int[] indexes = new int[slots.size()];
        BigInteger[] words = new BigInteger[slots.size()];
        for (int i = 0; i < slots.size(); i++) {
            indexes[i] = slots.get(i);
            words[i] = to[slots.get(i)];
        }
        return new Batch(indexes, words);
    }

    private static void applyBatch(BigInteger[] words, Batch batch) {
        for (int i = 0; i < batch.slots.length; i++) {
            words[batch.slots[i]] = batch.words[i];
        }
    }

    private String[][] gearMeta(Player player, int[] slots, BigInteger[] words) {
        int n = slots.length;
        String[] keys = new String[n];
        String[] labels = new String[n];
        String[] reforges = new String[n];
        String[] enchants = new String[n];
        for (int i = 0; i < n; i++) {
            keys[i] = "";
            labels[i] = "";
            reforges[i] = "";
            enchants[i] = "";
            if (!plugin.wallets().isGearMint(words[i])) {
                continue;
            }
            ItemStack stack = player == null || !player.isOnline() ? null : stackInSlot(player, slots[i]);
            if (stack == null || stack.getType().isAir()) {
                stack = HoldItems.stack(plugin, itemId(words[i]), 1, 0);
            }
            if (stack == null) {
                continue;
            }
            keys[i] = HoldItems.texture(stack, plugin);
            labels[i] = HoldItems.label(stack, plugin);
            reforges[i] = HoldItems.reforge(plugin, stack);
            enchants[i] = HoldItems.enchants(stack);
        }
        return new String[][]{keys, labels, reforges, enchants};
    }

    private static ItemStack stackInSlot(Player player, int slot) {
        if (slot < 0 || slot == STAR) {
            return null;
        }
        if (slot < 36) {
            return player.getInventory().getStorageContents()[slot];
        }
        if (slot < 40) {
            ItemStack[] armor = player.getInventory().getArmorContents();
            int i = slot - 36;
            return i < armor.length ? armor[i] : null;
        }
        if (slot == 40) {
            return player.getInventory().getItemInOffHand();
        }
        return null;
    }

    private long forgedSerial(TransactionReceipt receipt) {
        for (Log log : receipt.getLogs()) {
            List<String> topics = log.getTopics();
            if (topics.size() >= 3 && forgedTopic.equalsIgnoreCase(topics.get(0))) {
                return new BigInteger(topics.get(2).substring(2), 16).longValue();
            }
        }
        return -1L;
    }

    private boolean containerItem(Material type) {
        String name = type.name();
        return type == Material.CHEST
                || type == Material.TRAPPED_CHEST
                || type == Material.BARREL
                || type == Material.ENDER_CHEST
                || type == Material.HOPPER
                || type == Material.DROPPER
                || type == Material.DISPENSER
                || name.endsWith("SHULKER_BOX");
    }

    private boolean interactable(Block block) {
        if (block == null) {
            return false;
        }
        if (block.getState() instanceof Container || block.getType() == Material.ENDER_CHEST) {
            return true;
        }
        Material type = block.getType();
        return type == Material.CRAFTING_TABLE
                || type == Material.ENCHANTING_TABLE
                || type == Material.ANVIL
                || type == Material.CHIPPED_ANVIL
                || type == Material.DAMAGED_ANVIL
                || type == Material.SMITHING_TABLE
                || type == Material.GRINDSTONE
                || type == Material.STONECUTTER
                || type == Material.BREWING_STAND;
    }

    private long key(Block block) {
        int x = block.getX();
        int z = block.getZ();
        int y = block.getY();
        return ((long) x & 0x3FFFFFFL) << 38 | ((long) z & 0x3FFFFFFL) << 12 | (y & 0xFFFL);
    }

    private void tell(Player player, String text, NamedTextColor color) {
        player.sendMessage(Component.text(text, color));
    }

    private void tellNeedGas(UUID id, Seat seat, String message) {
        Player player = plugin.getServer().getPlayer(id);
        if (player == null || plugin.hold().offchain(player)) {
            return;
        }
        if (!message.equals(seat.bagFailTold)) {
            seat.bagFailTold = message;
            tell(player, message, NamedTextColor.RED);
            tellFaucet(player);
        }
        if (plugin.cookies() != null) {
            plugin.cookies().warnNeedGas(player);
        }
    }

    private void rollbackUnsent(UUID id, Seat seat) {
        List<Flight> keep = new ArrayList<>();
        List<Flight> failed = new ArrayList<>();
        for (Flight flight : seat.pipe) {
            if (flight.state == FLIGHT_FAILED) {
                failed.add(flight);
            } else {
                keep.add(flight);
            }
        }
        seat.pipe.clear();
        seat.pipe.addAll(keep);
        seat.flights = seat.pipe.size();
        if (seat.flights == 0) {
            seat.pipeWords = null;
            seat.pipeFail = false;
        }
        for (Flight flight : failed) {
            settleFlight(id, seat, flight);
        }
    }

    private void tellGas(Player player) {
        tell(player, "Not enough STT for gas, use /deposit.", NamedTextColor.RED);
        tellFaucet(player);
        if (plugin.cookies() != null) {
            plugin.cookies().warnNeedGas(player);
        }
    }

    /** Players without a Booster Cookie fund their own gas: name the official faucet (no link). Cookie purses are topped up. */
    void tellFaucet(Player player) {
        Profile profile = plugin.profiles().get(player.getUniqueId());
        if (plugin.cookies() != null && plugin.cookies().active(profile)) {
            return;
        }
        tell(player, "Free test STT for gas: the official Somnia testnet faucet.", NamedTextColor.GRAY);
    }

    private String gasFailMessage(UUID id, boolean bagOnly) {
        return bagOnly
                ? "Not enough STT for gas, use /deposit. Your items are safe; the bag layout will be signed on the next change."
                : "Not enough STT for gas, use /deposit. The block was put back.";
    }

    void rememberContainer(Player player, Inventory top) {
        if (!worldContainer(player, top)) {
            return;
        }
        Seat seat = seats.get(player.getUniqueId());
        if (seat == null || !seat.loaded) {
            return;
        }
        if (top.getType() == InventoryType.ENDER_CHEST) {
            rememberSnap(seat, WorldSnap.ender(player.getUniqueId(), top.getContents()));
            return;
        }
        // Chest boats, chest minecarts and llama/donkey chests are entities. A block snapshot would write
        // the rollback into whatever chest happens to share that block, or into nothing, and leave the copy.
        InventoryHolder holder = top.getHolder();
        if (holder instanceof Entity entity && !(entity instanceof Player)) {
            rememberSnap(seat, WorldSnap.carrier(entity, top.getContents()));
            return;
        }
        Location location = top.getLocation();
        if (location == null) {
            return;
        }
        rememberSnap(seat, WorldSnap.container(location, top.getContents()));
    }

    void rememberFrame(Player player, ItemFrame frame) {
        if (frame == null || plugin.hold().offchain(player)) {
            return;
        }
        Seat seat = seats.get(player.getUniqueId());
        if (seat == null || !seat.loaded) {
            return;
        }
        rememberSnap(seat, WorldSnap.frame(frame));
    }

    void rememberStand(Player player, ArmorStand stand) {
        if (stand == null || !stand.getScoreboardTags().isEmpty() || plugin.hold().offchain(player)) {
            return;
        }
        Seat seat = seats.get(player.getUniqueId());
        if (seat == null || !seat.loaded) {
            return;
        }
        rememberSnap(seat, WorldSnap.stand(stand));
    }

    void rememberSpawned(Player player, Entity entity) {
        if (entity == null || plugin.hold().offchain(player)) {
            return;
        }
        if (entity instanceof ArmorStand stand && !stand.getScoreboardTags().isEmpty()) {
            return;
        }
        Seat seat = seats.get(player.getUniqueId());
        if (seat == null || !seat.loaded) {
            return;
        }
        rememberSnap(seat, WorldSnap.spawned(entity));
    }

    /**
     * An arrow, trident, pearl, spawn-egg mob or bucket mob exists because an item left the bag.
     * A full rollback puts that item back, so the entity has to go too. Tagged combat mobs and NPCs
     * are never this: a spawn egg did not create them.
     */
    void rememberConsumed(Player player, Entity entity) {
        if (entity == null || entity instanceof Player || plugin.hold().offchain(player)) {
            return;
        }
        if (entity.getScoreboardTags().contains(Npcs.TAG) || entity.getScoreboardTags().contains(Mobs.TAG)) {
            return;
        }
        Seat seat = seats.get(player.getUniqueId());
        if (seat == null || !seat.loaded) {
            return;
        }
        rememberSnap(seat, WorldSnap.consumed(entity));
    }

    /** True while this seat's bag write can still roll the world back. */
    boolean writing(Player player) {
        if (player == null) {
            return false;
        }
        Seat seat = seats.get(player.getUniqueId());
        return seat != null && seatWriting(seat);
    }

    /**
     * A leash, frame or block snapshot must hold breaks and hoppers in this tick. Waiting for the next
     * tick's commit left a window where the knot or the lectern could be broken and the rollback
     * then put a second copy in the bag.
     */
    void armSnaps(Player player) {
        if (player == null || plugin.hold().offchain(player)) {
            return;
        }
        Seat seat = seats.get(player.getUniqueId());
        if (seat == null || !seat.loaded || seat.snaps.isEmpty()) {
            return;
        }
        seat.trustLocal = true;
    }

    /** The mob that just took a lead. A full rollback clears the leash without dropping another one. */
    void rememberLeash(Player player, Entity entity) {
        if (!(entity instanceof Leashable) || plugin.hold().offchain(player)) {
            return;
        }
        Seat seat = seats.get(player.getUniqueId());
        if (seat == null || !seat.loaded) {
            return;
        }
        rememberSnap(seat, WorldSnap.leash(entity));
    }

    /**
     * Lectern, jukebox, bookshelf, pot, campfire, composter, flower pot, hive, anchor, bucket and harvest.
     * The first click of a pending write remembers the block. A full rollback puts that block back, so the
     * item cannot sit in the block and in the bag.
     */
    /**
     * Right-click tack (saddle, chest, carpet, horse armor, wolf armor, harness) before vanilla moves it.
     * A horse, donkey, llama or nautilus keeps that gear in its inventory. A pig, strider, wolf or happy
     * ghast keeps it on the equipment slots. The first snapshot for this mob wins.
     */
    /**
     * The food is already leaving the bag. Remember the love timer from before this feed, so a failed
     * signature clears it instead of leaving a baby the bag did not pay for.
     */
    @EventHandler(priority = EventPriority.LOW, ignoreCancelled = true)
    public void onLove(org.bukkit.event.entity.EntityEnterLoveModeEvent event) {
        if (!(event.getHumanEntity() instanceof Player player) || plugin.hold().offchain(player)) {
            return;
        }
        org.bukkit.entity.Animals animal = event.getEntity();
        if (animal == null || pluginMarked(animal)) {
            return;
        }
        Seat seat = seats.get(player.getUniqueId());
        if (seat == null || !seat.loaded) {
            return;
        }
        rememberSnap(seat, WorldSnap.love(animal, animal.getLoveModeTicks()));
        armSnaps(player);
    }

    /** A baby born while the food's write can still roll back is removed with that rollback. */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onBred(org.bukkit.event.entity.EntityBreedEvent event) {
        if (!(event.getBreeder() instanceof Player player) || plugin.hold().offchain(player)) {
            return;
        }
        if (entitySnap(event.getMother(), WorldSnap.LOVE) == null && entitySnap(event.getFather(), WorldSnap.LOVE) == null) {
            return;
        }
        rememberConsumed(player, event.getEntity());
    }

    /**
     * A frog, turtle or sniffer does not spawn the baby here. The mate marks an egg instead.
     * That mark survives a failed feed: the food comes back and the egg is laid anyway.
     * Cancelling leaves them in love, so once the write lands the same pair mates for real.
     * A mate that already happened is marked on the love snapshot and undone if the write fails.
     */
    @EventHandler(priority = EventPriority.LOW, ignoreCancelled = true)
    public void onFertilize(EntityFertilizeEggEvent event) {
        WorldSnap mother = entitySnap(event.getMother(), WorldSnap.LOVE);
        WorldSnap father = entitySnap(event.getFather(), WorldSnap.LOVE);
        if (mother == null && father == null) {
            return;
        }
        event.setCancelled(true);
        if (mother != null) {
            mother.fertilized = true;
        }
        if (father != null) {
            father.fertilized = true;
        }
    }

    /**
     * The shard is still in the hand. Remember the cooldown from before the copy, so a failed
     * signature can put it back. The new allay is removed with the other consumed spawns.
     */
    void rememberAllay(Player player, org.bukkit.entity.Allay allay) {
        if (allay == null || plugin.hold().offchain(player) || pluginMarked(allay)) {
            return;
        }
        Seat seat = seats.get(player.getUniqueId());
        if (seat == null || !seat.loaded) {
            return;
        }
        rememberSnap(seat, WorldSnap.allay(allay));
    }

    /**
     * Giving or taking the held stack. The hand is snapshotted before vanilla moves it, and the allay
     * stays locked so it cannot die and drop that stack while the bag write can still roll back.
     */
    void rememberAllayHand(Player player, org.bukkit.entity.Allay allay) {
        if (allay == null || plugin.hold().offchain(player) || pluginMarked(allay)) {
            return;
        }
        Seat seat = seats.get(player.getUniqueId());
        if (seat == null || !seat.loaded) {
            return;
        }
        rememberSnap(seat, WorldSnap.allayHand(allay));
    }

    /**
     * The tag is still in the hand. Remember the name from before this click. This event runs
     * after the interact that queues the bag write, so arm the snapshot here.
     */
    void rememberName(Player player, org.bukkit.entity.LivingEntity living) {
        if (living == null || living instanceof Player || plugin.hold().offchain(player)) {
            return;
        }
        Seat seat = seats.get(player.getUniqueId());
        if (seat == null || !seat.loaded) {
            return;
        }
        rememberSnap(seat, WorldSnap.givenName(living));
        armSnaps(player);
    }

    /**
     * The dye is still in the hand. Remember the collar or the wool color from before this click.
     * The dye event runs after the interact that queues the bag write, so arm the snapshot here
     * or a shear in the next moment would not see it.
     */
    void rememberDye(Player player, Entity entity) {
        if (entity == null || entity instanceof Player || plugin.hold().offchain(player)) {
            return;
        }
        Seat seat = seats.get(player.getUniqueId());
        if (seat == null || !seat.loaded) {
            return;
        }
        WorldSnap snap = WorldSnap.dye(entity);
        if (snap == null) {
            return;
        }
        rememberSnap(seat, snap);
        armSnaps(player);
    }

    void rememberMount(Player player, Entity entity) {
        if (entity == null || entity instanceof Player || plugin.hold().offchain(player) || pluginMarked(entity)) {
            return;
        }
        Seat seat = seats.get(player.getUniqueId());
        if (seat == null || !seat.loaded) {
            return;
        }
        if (entity instanceof InventoryHolder holder
                && (entity instanceof org.bukkit.entity.AbstractHorse || entity instanceof org.bukkit.entity.AbstractNautilus)) {
            rememberSnap(seat, WorldSnap.carrier(entity, holder.getInventory().getContents()));
        }
        if (!(entity instanceof org.bukkit.entity.AbstractHorse) && entity instanceof org.bukkit.entity.LivingEntity living) {
            rememberSnap(seat, WorldSnap.tack(living));
        }
    }

    /** NPC bodies, combat mobs, minions and other plugin entities are not player tack. */
    private static boolean pluginMarked(Entity entity) {
        for (String tag : entity.getScoreboardTags()) {
            if (tag.startsWith("sb-") || tag.startsWith("sb_")) {
                return true;
            }
        }
        return false;
    }

    /**
     * Frogs and sniffers store the unpaid egg as a brain flag, not as a turtle's {@code hasEgg}.
     * The Bukkit key is missing on some builds; a miss leaves the cancel path to do the work.
     */
    @SuppressWarnings({"unchecked", "rawtypes"})
    private static void clearPregnant(org.bukkit.entity.LivingEntity living) {
        org.bukkit.entity.memory.MemoryKey key = org.bukkit.entity.memory.MemoryKey.getByKey(NamespacedKey.minecraft("is_pregnant"));
        if (key == null) {
            return;
        }
        try {
            living.setMemory(key, null);
        } catch (RuntimeException ignored) {
            // This build stores the flag as a unit, or refuses a null memory.
        }
    }

    void rememberBlock(Player player, Block block) {
        if (block == null || block.getWorld() == null || plugin.hold().offchain(player)) {
            return;
        }
        Seat seat = seats.get(player.getUniqueId());
        if (seat == null || !seat.loaded) {
            return;
        }
        rememberSnap(seat, WorldSnap.block(block));
    }

    private void rememberSnap(Seat seat, WorldSnap snap) {
        if (snap == null) {
            return;
        }
        for (WorldSnap have : seat.snaps) {
            if (have.key.equals(snap.key)) {
                return;
            }
        }
        seat.snaps.add(snap);
    }

    private void dropSnaps(Seat seat) {
        for (WorldSnap snap : seat.snaps) {
            snap.releaseWithheld();
        }
        seat.snaps.clear();
    }

    private void restoreSnaps(Seat seat, UUID playerId) {
        List<WorldSnap> snaps = new ArrayList<>(seat.snaps);
        seat.snaps.clear();
        snaps.sort(java.util.Comparator.comparingInt(s -> s.kind));
        for (WorldSnap snap : snaps) {
            try {
                snap.restore(this, playerId);
            } catch (RuntimeException exception) {
                plugin.getLogger().warning("Could not restore world snapshot " + snap.key + ": " + exception.getMessage());
            }
        }
    }

    private static ItemStack[] cloneContents(ItemStack[] in) {
        ItemStack[] out = new ItemStack[in == null ? 0 : in.length];
        for (int i = 0; i < out.length; i++) {
            ItemStack stack = in[i];
            out[i] = stack == null || stack.getType().isAir() ? null : stack.clone();
        }
        return out;
    }

    private static final class WorldSnap {
        static final int CONTAINER = 0;
        static final int ENDER = 1;
        static final int FRAME = 2;
        static final int STAND = 3;
        /** Before SPAWNED, so a rolled-back place unleashes before the entity is removed. */
        static final int LEASH = 4;
        static final int SPAWNED = 5;
        static final int BLOCK = 6;
        /** Saddle flag and body/saddle equipment that is not an inventory slot. */
        static final int MOUNT = 7;
        /** Love timer from before a feed. Restored without locking the animal. */
        static final int LOVE = 8;
        /** Duplication cooldown from before an amethyst shard. The copy itself is a consumed spawn. */
        static final int ALLAY = 9;
        /** Equipment hand and pickup slot from before a give or a take. */
        static final int HAND = 10;
        /** Custom name, visibility and despawn flag from before a name tag. Not a lock. */
        static final int NAME = 11;
        /** Collar or body color from before a dye. Not a lock. {@code data} is {@code c:COLOR} or {@code b:COLOR}. */
        static final int DYE = 12;
        final int kind;
        final String key;
        final Location location;
        final UUID entity;
        final UUID owner;
        final ItemStack[] items;
        final String data;
        /** A spawned mob or projectile that must disappear if the bag item comes back. */
        boolean discard;
        /** This feed's mate tried to mark an egg while the write was still open. */
        boolean fertilized;
        /** Cargo a chested animal dropped while this snapshot can still roll back. Spawned only if the write lands. */
        final List<ItemStack> withheld = new ArrayList<>();

        private WorldSnap(int kind, String key, Location location, UUID entity, UUID owner, ItemStack[] items) {
            this(kind, key, location, entity, owner, items, null);
        }

        private WorldSnap(int kind, String key, Location location, UUID entity, UUID owner, ItemStack[] items, String data) {
            this.kind = kind;
            this.key = key;
            this.location = location;
            this.entity = entity;
            this.owner = owner;
            this.items = items;
            this.data = data;
        }

        static WorldSnap container(Location location, ItemStack[] contents) {
            Location at = location.clone();
            return new WorldSnap(CONTAINER, "c:" + at.getWorld().getName() + ":" + at.getBlockX() + ":" + at.getBlockY() + ":" + at.getBlockZ(),
                    at, null, null, cloneContents(contents));
        }

        /** Entity inventory (chest boat, minecart, llama, donkey, horse). Keyed by the entity, not the block under it. */
        static WorldSnap carrier(Entity entity, ItemStack[] contents) {
            return new WorldSnap(CONTAINER, "v:" + entity.getUniqueId(), entity.getLocation().clone(), entity.getUniqueId(), null,
                    cloneContents(contents));
        }

        static WorldSnap ender(UUID owner, ItemStack[] contents) {
            return new WorldSnap(ENDER, "e:" + owner, null, null, owner, cloneContents(contents));
        }

        static WorldSnap frame(ItemFrame frame) {
            ItemStack item = frame.getItem();
            return new WorldSnap(FRAME, "f:" + frame.getUniqueId(), frame.getLocation().clone(), frame.getUniqueId(), null,
                    new ItemStack[]{item == null || item.getType().isAir() ? null : item.clone()});
        }

        static WorldSnap stand(ArmorStand stand) {
            EntityEquipment eq = stand.getEquipment();
            ItemStack[] items = new ItemStack[STAND_SLOTS.length];
            if (eq != null) {
                for (int i = 0; i < STAND_SLOTS.length; i++) {
                    ItemStack stack = eq.getItem(STAND_SLOTS[i]);
                    items[i] = stack == null || stack.getType().isAir() ? null : stack.clone();
                }
            }
            return new WorldSnap(STAND, "s:" + stand.getUniqueId(), stand.getLocation().clone(), stand.getUniqueId(), null, items);
        }

        static WorldSnap spawned(Entity entity) {
            return new WorldSnap(SPAWNED, "n:" + entity.getUniqueId(), entity.getLocation().clone(), entity.getUniqueId(), null, null);
        }

        /** Same as {@link #spawned}, and a rollback removes it even when it is not a placed boat or frame. */
        static WorldSnap consumed(Entity entity) {
            WorldSnap snap = spawned(entity);
            snap.discard = true;
            return snap;
        }

        static WorldSnap leash(Entity entity) {
            return new WorldSnap(LEASH, "l:" + entity.getUniqueId(), entity.getLocation().clone(), entity.getUniqueId(), null, null);
        }

        /**
         * Pig, strider, wolf, happy ghast, nautilus body piece. {@code data} is {@code 0}, {@code 1} or {@code x}
         * (not steerable), then {@code S} if the saddle equipment slot is restored and {@code B} if the body slot is.
         */
        static WorldSnap love(org.bukkit.entity.Animals animal, int ticks) {
            return new WorldSnap(LOVE, "o:" + animal.getUniqueId(), animal.getLocation().clone(), animal.getUniqueId(), null, null,
                    Integer.toString(Math.max(0, ticks)));
        }

        /** Cooldown and duplicate flag from before the shard. {@code data} is {@code ticks:0} or {@code ticks:1}. */
        static WorldSnap allay(org.bukkit.entity.Allay allay) {
            String data = allay.getDuplicationCooldown() + ":" + (allay.canDuplicate() ? "1" : "0");
            return new WorldSnap(ALLAY, "a:" + allay.getUniqueId(), allay.getLocation().clone(), allay.getUniqueId(), null, null, data);
        }

        /**
         * Index 0 is the equipment hand (the stack a player gave). Index 1 is pickup-slot 0.
         * A miss on either slot stores null and the restore clears only that slot.
         */
        static WorldSnap allayHand(org.bukkit.entity.Allay allay) {
            ItemStack worn = null;
            org.bukkit.inventory.EntityEquipment eq = allay.getEquipment();
            if (eq != null) {
                try {
                    ItemStack stack = eq.getItem(EquipmentSlot.HAND);
                    worn = stack == null || stack.getType().isAir() ? null : stack.clone();
                } catch (RuntimeException ignored) {
                    worn = null;
                }
            }
            ItemStack stored = null;
            Inventory inv = allay.getInventory();
            if (inv != null && inv.getSize() > 0) {
                ItemStack stack = inv.getItem(0);
                stored = stack == null || stack.getType().isAir() ? null : stack.clone();
            }
            return new WorldSnap(HAND, "h:" + allay.getUniqueId(), allay.getLocation().clone(), allay.getUniqueId(), null,
                    new ItemStack[]{worn, stored});
        }

        /**
         * Three leading flags, then the old name in section format. Flag 0 is visibility, flag 1 is
         * remove-when-far, flag 2 is whether a name was set. The text may be empty.
         */
        static WorldSnap givenName(org.bukkit.entity.LivingEntity living) {
            Component custom = living.customName();
            String legacy = custom == null ? "" : NAME_TEXT.serialize(custom);
            String data = (living.isCustomNameVisible() ? "1" : "0")
                    + (living.getRemoveWhenFarAway() ? "1" : "0")
                    + (custom == null ? "0" : "1")
                    + legacy;
            return new WorldSnap(NAME, "g:" + living.getUniqueId(), living.getLocation().clone(), living.getUniqueId(), null, null, data);
        }

        private static final net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer NAME_TEXT =
                net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer.legacySection();

        /** Collar first, then wool or shulker body. Null when this mob has no dye color to put back. */
        static WorldSnap dye(Entity entity) {
            String data;
            if (entity instanceof io.papermc.paper.entity.CollarColorable collar) {
                org.bukkit.DyeColor color = collar.getCollarColor();
                data = "c:" + (color == null ? "" : color.name());
            } else if (entity instanceof org.bukkit.material.Colorable colorable) {
                org.bukkit.DyeColor color = colorable.getColor();
                data = "b:" + (color == null ? "" : color.name());
            } else {
                return null;
            }
            return new WorldSnap(DYE, "d:" + entity.getUniqueId(), entity.getLocation().clone(), entity.getUniqueId(), null, null, data);
        }

        static WorldSnap tack(org.bukkit.entity.LivingEntity living) {
            boolean steer = living instanceof org.bukkit.entity.Steerable;
            boolean saddleSlot = canUse(living, EquipmentSlot.SADDLE);
            boolean bodySlot = canUse(living, EquipmentSlot.BODY);
            org.bukkit.inventory.EntityEquipment eq = living.getEquipment();
            ItemStack saddleItem = saddleSlot ? worn(eq, EquipmentSlot.SADDLE) : null;
            ItemStack body = bodySlot ? worn(eq, EquipmentSlot.BODY) : null;
            ItemStack[] items = new ItemStack[]{clean(saddleItem), clean(body)};
            String data = (steer ? (((org.bukkit.entity.Steerable) living).hasSaddle() ? "1" : "0") : "x")
                    + (saddleSlot ? "S" : "")
                    + (bodySlot ? "B" : "");
            return new WorldSnap(MOUNT, "m:" + living.getUniqueId(), living.getLocation().clone(), living.getUniqueId(), null, items, data);
        }

        private static boolean canUse(org.bukkit.entity.LivingEntity living, EquipmentSlot slot) {
            try {
                return living.canUseEquipmentSlot(slot);
            } catch (RuntimeException ignored) {
                return false;
            }
        }

        private static ItemStack worn(org.bukkit.inventory.EntityEquipment eq, EquipmentSlot slot) {
            if (eq == null) {
                return null;
            }
            try {
                return eq.getItem(slot);
            } catch (RuntimeException ignored) {
                return null;
            }
        }

        private static ItemStack clean(ItemStack stack) {
            return stack == null || stack.getType().isAir() || stack.getAmount() <= 0 ? null : stack.clone();
        }

        /**
         * Block data, plus the live inventory when the block holds items (lectern, jukebox, bookshelf, pot).
         * Campfire items live on the snapshot and are applied with {@code update}. Placed inventories
         * ({@code getInventory} when the state is placed) write through, so they are not updated again.
         */
        static WorldSnap block(Block block) {
            Location at = block.getLocation().clone();
            String data = block.getBlockData().getAsString();
            org.bukkit.block.BlockState state = block.getState();
            ItemStack[] items = null;
            if (state instanceof org.bukkit.inventory.BlockInventoryHolder holder) {
                items = cloneContents(holder.getInventory().getContents());
            } else if (state instanceof org.bukkit.block.Campfire camp) {
                items = new ItemStack[camp.getSize()];
                for (int i = 0; i < items.length; i++) {
                    ItemStack stack = camp.getItem(i);
                    items[i] = stack == null || stack.getType().isAir() ? null : stack.clone();
                }
            }
            return new WorldSnap(BLOCK, "b:" + at.getWorld().getName() + ":" + at.getBlockX() + ":" + at.getBlockY() + ":" + at.getBlockZ(),
                    at, null, null, items, data);
        }

        /** Entity ItemSync snapshotted because placing it took an item out of the bag. Tagged stands are minions and NPC labels. */
        private static boolean placedFromBag(Entity found) {
            if (found instanceof ArmorStand stand && !stand.getScoreboardTags().isEmpty()) {
                return false;
            }
            return found instanceof ItemFrame
                    || found instanceof ArmorStand
                    || found instanceof org.bukkit.entity.Vehicle
                    || found instanceof org.bukkit.entity.EnderCrystal
                    || found instanceof org.bukkit.entity.Hanging;
        }

        /** Cargo held back from a chest unequip. A landed write drops it once; a rollback puts it in the chest instead. */
        void releaseWithheld() {
            if (withheld.isEmpty()) {
                return;
            }
            Location at = location;
            if (entity != null) {
                Entity found = Bukkit.getEntity(entity);
                if (found != null) {
                    at = found.getLocation();
                }
            }
            if (at != null && at.getWorld() != null) {
                for (ItemStack stack : withheld) {
                    if (stack != null && !stack.getType().isAir()) {
                        at.getWorld().dropItemNaturally(at, stack.clone());
                    }
                }
            }
            withheld.clear();
        }

        void restore(WordChain words, UUID playerId) {
            if (kind == CONTAINER && entity != null) {
                Entity found = Bukkit.getEntity(entity);
                if (found == null) {
                    releaseWithheld();
                    return;
                }
                if (found instanceof InventoryHolder holder && items != null) {
                    // Unequipping the chest shrinks the inventory, which used to skip the restore and leave the drops.
                    // Equipping one grows it, and the same size check used to leave the new chest on the mob.
                    if (found instanceof org.bukkit.entity.ChestedHorse horse) {
                        int live = horse.getInventory().getSize();
                        if (!horse.isCarryingChest() && items.length > live) {
                            horse.setCarryingChest(true);
                        } else if (horse.isCarryingChest() && items.length < live) {
                            words.suppressCarrierDrop = true;
                            try {
                                horse.getInventory().clear();
                                horse.setCarryingChest(false);
                            } finally {
                                words.suppressCarrierDrop = false;
                            }
                        }
                    }
                    Inventory inv = holder.getInventory();
                    if (inv.getSize() == items.length) {
                        inv.setContents(cloneContents(items));
                        withheld.clear();
                    } else {
                        releaseWithheld();
                    }
                } else {
                    releaseWithheld();
                }
                return;
            }
            if (kind == CONTAINER && location != null && location.getWorld() != null) {
                if (!(location.getBlock().getState() instanceof Container container)) {
                    return;
                }
                Inventory inv = container.getInventory();
                if (items != null && inv.getSize() == items.length) {
                    inv.setContents(cloneContents(items));
                }
                return;
            }
            if (kind == ENDER && items != null) {
                UUID who = owner != null ? owner : playerId;
                Player online = who == null ? null : words.plugin.getServer().getPlayer(who);
                if (online != null && online.isOnline()) {
                    if (online.getEnderChest().getSize() == items.length) {
                        online.getEnderChest().setContents(cloneContents(items));
                    }
                } else if (who != null) {
                    words.pendingEnder.put(who, cloneContents(items));
                }
                return;
            }
            if (kind == FRAME && entity != null) {
                Entity found = Bukkit.getEntity(entity);
                if (found instanceof ItemFrame frame) {
                    frame.setItem(items != null && items.length > 0 ? items[0] : null, false);
                }
                return;
            }
            if (kind == STAND && entity != null) {
                Entity found = Bukkit.getEntity(entity);
                if (found instanceof ArmorStand stand && stand.getEquipment() != null && items != null) {
                    for (int i = 0; i < STAND_SLOTS.length && i < items.length; i++) {
                        stand.getEquipment().setItem(STAND_SLOTS[i], items[i] == null ? null : items[i].clone());
                    }
                }
                return;
            }
            if (kind == BLOCK && location != null && location.getWorld() != null) {
                Block block = location.getBlock();
                if (data != null) {
                    try {
                        block.setBlockData(Bukkit.createBlockData(data), false);
                    } catch (IllegalArgumentException ignored) {
                        // the saved string is no longer a block this server knows
                    }
                }
                if (items == null) {
                    return;
                }
                org.bukkit.block.BlockState state = block.getState();
                if (state instanceof org.bukkit.inventory.BlockInventoryHolder holder && holder.getInventory().getSize() == items.length) {
                    // Placed lectern / jukebox / bookshelf / pot: getInventory() is the live block entity.
                    holder.getInventory().setContents(cloneContents(items));
                    return;
                }
                if (state instanceof org.bukkit.block.Campfire camp) {
                    for (int i = 0; i < camp.getSize() && i < items.length; i++) {
                        camp.setItem(i, items[i] == null ? null : items[i].clone());
                    }
                    camp.update(true, false);
                }
                return;
            }
            if (kind == MOUNT && entity != null) {
                Entity found = Bukkit.getEntity(entity);
                if (!(found instanceof org.bukkit.entity.LivingEntity living) || data == null) {
                    return;
                }
                words.suppressCarrierDrop = true;
                try {
                    if (!data.startsWith("x") && living instanceof org.bukkit.entity.Steerable steerable) {
                        steerable.setSaddle(data.startsWith("1"));
                    }
                    org.bukkit.inventory.EntityEquipment eq = living.getEquipment();
                    if (eq != null && items != null) {
                        if (data.indexOf('S') >= 0 && items.length > 0) {
                            eq.setItem(EquipmentSlot.SADDLE, items[0] == null ? null : items[0].clone());
                        }
                        if (data.indexOf('B') >= 0 && items.length > 1) {
                            eq.setItem(EquipmentSlot.BODY, items[1] == null ? null : items[1].clone());
                        }
                    }
                } catch (RuntimeException ignored) {
                    // a slot this mob cannot wear
                } finally {
                    words.suppressCarrierDrop = false;
                }
                return;
            }
            if (kind == ALLAY && entity != null) {
                Entity found = Bukkit.getEntity(entity);
                if (found instanceof org.bukkit.entity.Allay allay && data != null) {
                    int colon = data.indexOf(':');
                    if (colon > 0) {
                        try {
                            allay.setDuplicationCooldown(Long.parseLong(data.substring(0, colon)));
                            allay.setCanDuplicate(data.charAt(data.length() - 1) == '1');
                        } catch (NumberFormatException | IndexOutOfBoundsException ignored) {
                            // the saved cooldown is not a number this server wrote
                        }
                    }
                }
                return;
            }
            if (kind == HAND && entity != null) {
                Entity found = Bukkit.getEntity(entity);
                if (!(found instanceof org.bukkit.entity.LivingEntity living) || items == null) {
                    return;
                }
                words.suppressCarrierDrop = true;
                try {
                    org.bukkit.inventory.EntityEquipment eq = living.getEquipment();
                    if (eq != null && items.length > 0) {
                        try {
                            eq.setItem(EquipmentSlot.HAND, items[0] == null ? null : items[0].clone());
                        } catch (RuntimeException ignored) {
                            // this mob cannot wear a hand item
                        }
                    }
                    if (found instanceof InventoryHolder holder && items.length > 1 && holder.getInventory().getSize() > 0) {
                        holder.getInventory().setItem(0, items[1] == null ? null : items[1].clone());
                    }
                } finally {
                    words.suppressCarrierDrop = false;
                }
                return;
            }
            if (kind == NAME && entity != null) {
                Entity found = Bukkit.getEntity(entity);
                if (!(found instanceof org.bukkit.entity.LivingEntity living) || data == null || data.length() < 3) {
                    return;
                }
                boolean hasName = data.charAt(2) == '1';
                living.customName(hasName ? NAME_TEXT.deserialize(data.substring(3)) : null);
                living.setCustomNameVisible(data.charAt(0) == '1');
                living.setRemoveWhenFarAway(data.charAt(1) == '1');
                return;
            }
            if (kind == DYE && entity != null) {
                Entity found = Bukkit.getEntity(entity);
                if (found == null || data == null || data.length() < 3) {
                    return;
                }
                org.bukkit.DyeColor color;
                try {
                    color = org.bukkit.DyeColor.valueOf(data.substring(2));
                } catch (IllegalArgumentException ignored) {
                    return;
                }
                if (data.startsWith("c:") && found instanceof io.papermc.paper.entity.CollarColorable collar) {
                    collar.setCollarColor(color);
                } else if (data.startsWith("b:") && found instanceof org.bukkit.material.Colorable colorable) {
                    colorable.setColor(color);
                }
                return;
            }
            if (kind == LOVE && entity != null) {
                Entity found = Bukkit.getEntity(entity);
                if (found instanceof org.bukkit.entity.Animals animal) {
                    int ticks = 0;
                    if (data != null) {
                        try {
                            ticks = Integer.parseInt(data);
                        } catch (NumberFormatException ignored) {
                            ticks = 0;
                        }
                    }
                    animal.setLoveModeTicks(Math.max(0, ticks));
                    // The mate was refused, but a server that marks the egg before the event
                    // would still lay it after the food is back. Clear that mark.
                    if (fertilized) {
                        if (animal instanceof org.bukkit.entity.Turtle turtle) {
                            turtle.setHasEgg(false);
                        }
                        clearPregnant(animal);
                    }
                }
                return;
            }
            if (kind == LEASH && entity != null) {
                Entity found = Bukkit.getEntity(entity);
                if (found instanceof Leashable leashable && leashable.isLeashed()) {
                    Entity holder = leashable.getLeashHolder();
                    words.suppressLeadDrop = true;
                    try {
                        leashable.setLeashHolder(null);
                        if (holder instanceof LeashHitch hitch && hitch.isValid()) {
                            hitch.remove();
                        }
                    } finally {
                        words.suppressLeadDrop = false;
                    }
                }
                return;
            }
            if (kind == SPAWNED && entity != null) {
                Entity found = Bukkit.getEntity(entity);
                // Placed from the bag: a failed write put the item back, so the entity must go too.
                // Frames and untagged stands were already covered. Boats, minecarts, crystals and paintings
                // were snapshotted by ItemSync and then left in the world (the item and the entity).
                // A consumed arrow, trident, spawn-egg mob or bucket mob is the same class, marked discard.
                if (found == null || found instanceof Player) {
                    return;
                }
                if (found.getScoreboardTags().contains(Npcs.TAG) || found.getScoreboardTags().contains(Mobs.TAG)) {
                    return;
                }
                if (discard || placedFromBag(found)) {
                    if (found instanceof org.bukkit.inventory.InventoryHolder holder) {
                        holder.getInventory().clear();
                    }
                    if (discard) {
                        for (Entity rider : new ArrayList<>(found.getPassengers())) {
                            if (!(rider instanceof Player)) {
                                rider.remove();
                            }
                        }
                    }
                    found.remove();
                }
            }
        }
    }

    /** The purse cannot pay the gas (WalletService precheck or the node's insufficient-funds error). */
    static boolean noGas(Exception exception) {
        String m = exception == null || exception.getMessage() == null ? "" : exception.getMessage().toLowerCase(java.util.Locale.ROOT);
        return m.contains("purse has") || m.contains("insufficient funds") || m.contains("insufficient balance");
    }

    static boolean overGasCap(Exception exception) {
        String m = exception == null || exception.getMessage() == null ? "" : exception.getMessage();
        return m.contains("needs more gas than the bag can sign");
    }

    private static boolean isPendingReceipt(Exception exception) {
        if (exception == null || exception.getMessage() == null) {
            return false;
        }
        String reason = exception.getMessage();
        return reason.contains("not returned a receipt") || reason.contains("still waiting for a receipt");
    }

    static boolean isNonceUsed(Exception exception) {
        String m = exception == null || exception.getMessage() == null ? "" : exception.getMessage();
        return m.contains("nonce was already used");
    }

    private static String blame(Exception exception) {
        if (exception == null || exception.getMessage() == null || exception.getMessage().isBlank()) {
            return "Shannon rejected that signature.";
        }
        return trim(exception.getMessage());
    }

    private static String trim(String message) {
        if (message == null || message.isBlank()) {
            return "Shannon rejected that signature.";
        }
        String clean = message.replaceAll("0x[0-9a-fA-F]{64}", "0x…");
        return clean.length() > 140 ? clean.substring(0, 140) : clean;
    }

    private static BigInteger[] copy(BigInteger[] words) {
        return Arrays.copyOf(words, words.length);
    }

    private static final class Seat {
        final BigInteger[] words = new BigInteger[BAG];
        BigInteger hidden8 = ZERO;
        BigInteger combat = ZERO;
        boolean loaded;
        boolean bagBusy;
        /** True while flush() is running for this seat; prevents a synchronous re-entry on the Server thread. */
        boolean flushing;
        boolean clearing;
        boolean castDrain;
        boolean again;
        int castTick = -1;
        boolean cursorNoted;
        /** Inputs in a grid that drops them on close. Cleared once that inventory closes. */
        final List<ItemStack> outside = new ArrayList<>();
        int spillTold = -1;
        int swordTold = -1000;
        int gasTold = -1000;
        /** Tick of the last inventory close: grid inputs that do not fit spill as drops in that tick. */
        int closeTick = -1;
        Location snapBack;
        int task = -1;
        final Set<Long> held = new HashSet<>();
        /** Places whose bag write has not settled. Physics must not pop them into a second item. */
        final Set<Long> placing = new HashSet<>();
        int loginTries;
        BigInteger[] trusted;
        boolean trustLocal;
        int trustFails;
        /** World inventories/entities snapshotted at the first interaction of the pending trusted write. */
        final List<WorldSnap> snaps = new ArrayList<>();
        /** Callbacks waiting for the next trusted write, and the ones riding the write in flight. */
        final List<java.util.function.Consumer<Boolean>> hooks = new ArrayList<>();
        List<java.util.function.Consumer<Boolean>> flying;
        final List<PendingBreak> breaks = new ArrayList<>();
        final List<PendingPlace> places = new ArrayList<>();
        final List<PendingDrop> drops = new ArrayList<>();
        /** Pipelined world writes (main thread): flights in order, the bag they will leave, and the failure latch. */
        final java.util.ArrayDeque<Flight> pipe = new java.util.ArrayDeque<>();
        int flights;
        BigInteger[] pipeWords;
        volatile boolean pipeFail;
        final ConcurrentLinkedQueue<Flight> sendQueue = new ConcurrentLinkedQueue<>();
        final ConcurrentLinkedQueue<Flight> confirmQueue = new ConcurrentLinkedQueue<>();
        final AtomicBoolean sending = new AtomicBoolean();
        final AtomicBoolean confirming = new AtomicBoolean();
        /** Last bag-fail chat line, so a pipe of failed writes does not spam the same message. */
        String bagFailTold;
        final List<Hop> hops = new ArrayList<>();
        final ConcurrentLinkedQueue<Hop> castQueue = new ConcurrentLinkedQueue<>();

        Seat() {
            Arrays.fill(words, ZERO);
        }
    }

    private static final class PendingBreak {
        final Location location;
        final int[] items;
        final int[] counts;
        final boolean islandResource;
        final boolean refill;
        final long key;
        final boolean forgetPlaced;
        final String rollback;
        boolean placeholder;

        PendingBreak(Location location, int[] items, int[] counts, boolean islandResource, boolean refill, long key, boolean forgetPlaced, String rollback) {
            this.location = location;
            this.items = items;
            this.counts = counts;
            this.islandResource = islandResource;
            this.refill = refill;
            this.key = key;
            this.forgetPlaced = forgetPlaced;
            this.rollback = rollback;
        }
    }

    private static final class PendingPlace {
        final Location location;
        final String data;
        final int slot;
        final int item;
        final long key;
        final boolean mark;
        final String replaced;

        PendingPlace(Location location, String data, int slot, int item, long key, boolean mark, String replaced) {
            this.location = location;
            this.data = data;
            this.slot = slot;
            this.item = item;
            this.key = key;
            this.mark = mark;
            this.replaced = replaced;
        }
    }

    private static final class PendingDrop {
        final int slot;
        final int amount;

        PendingDrop(int slot, int amount) {
            this.slot = slot;
            this.amount = amount;
        }
    }

    private static final class Hop {
        final Location from;
        final Location to;
        final int slot;
        boolean done;
        boolean ok;
        Exception error;

        Hop(Location from, Location to, int slot) {
            this.from = from;
            this.to = to;
            this.slot = slot;
        }
    }

    private static final class Flight {
        final Batch batch;
        final List<PendingBreak> breaks;
        final List<PendingPlace> places;
        final List<PendingDrop> drops;
        volatile int state;
        volatile Exception error;
        volatile String hash;

        Flight(Batch batch, List<PendingBreak> breaks, List<PendingPlace> places, List<PendingDrop> drops) {
            this.batch = batch;
            this.breaks = breaks;
            this.places = places;
            this.drops = drops;
        }
    }

    private static final class Batch {
        final int[] slots;
        final BigInteger[] words;

        Batch(int[] slots, BigInteger[] words) {
            this.slots = slots;
            this.words = words;
        }
    }
}
