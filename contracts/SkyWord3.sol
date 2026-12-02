// SPDX-License-Identifier: MIT
pragma solidity ^0.8.24;

import "./Attested.sol";
import "./SkyWord2.sol";
import "./SkyGear2.sol";
import "./SkyItems.sol";

/// Bag word: bits 0-31 item, 32-47 count, 64-223 collection, 224-255 serial.
/// Combat word: bits 0-31 mana, 32-95 stamp, 96-127 hp, 128-191 speedUntil.
/// Fungible stacks are also ERC-1155 balances on SkyItems (locked while in the bag).
/// Unique tools, weapons and armor are SkyGear2 tokens; Voidstep Blades stay on Aotv2.
/// writePacked stays for one or two plain stacks. New unique items use writeGear (mints in the same tx).
contract SkyWord3 is Attested {
    Aotv2 public immutable aotv;
    SkyGear2 public immutable gears;
    SkyItems public immutable items;
    uint256 public immutable cobble;
    uint256 public constant MAX_MANA = 100;
    uint256 public constant REGEN = 2;
    uint256 public constant MANA_COST = 45;
    uint256 public constant BAG = 41;
    uint8 public constant STAR = 8;

    mapping(address => mapping(uint8 => uint256)) public bag;
    mapping(address => uint256) public combat;
    mapping(address => mapping(uint256 => uint8)) private placedAotv;
    mapping(address => mapping(uint256 => uint8)) private placedGear;

    event Forged(address indexed player, uint256 indexed serial, uint8 slot);
    event Cast(address indexed player, uint256 indexed serial);
    event Withdrawn(address indexed player, uint256 indexed serial, address to);
    event Deposited(address indexed player, uint256 indexed serial, uint8 slot);
    event GearMinted(address indexed player, uint256 indexed serial, uint8 slot);
    event GearWithdrawn(address indexed player, uint256 indexed serial, address to);
    event GearDeposited(address indexed player, uint256 indexed serial, uint8 slot);

    error StarSlot();
    error NeedWriteGear();

    constructor(
        address collection,
        address gears_,
        address items_,
        uint256 cobbleId,
        address signer_,
        address keys_
    ) Attested(signer_, keys_) {
        require(gears_ != address(0) && items_ != address(0), "deps");
        aotv = Aotv2(collection);
        gears = SkyGear2(gears_);
        items = SkyItems(items_);
        cobble = cobbleId;
    }

    function wordsOf(address player) external view returns (uint256[] memory words) {
        words = new uint256[](BAG);
        for (uint256 i = 0; i < BAG; i++) {
            words[i] = bag[player][uint8(i)];
        }
    }

    function manaOf(address player) public view returns (uint256) {
        uint256 packedWord = combat[player];
        if (packedWord == 0) {
            return MAX_MANA;
        }
        uint256 stored = uint32(packedWord);
        uint256 stamp = uint64(packedWord >> 32);
        uint256 grown = stored + (block.timestamp - stamp) * REGEN;
        if (grown > MAX_MANA) {
            return MAX_MANA;
        }
        return grown;
    }

    function write(uint8[] calldata slots, uint256[] calldata words) external guarded {
        uint256 count = slots.length;
        require(count == words.length && count > 0 && count <= 8);
        for (uint256 i = 0; i < count; i++) {
            if (_isGearMint(words[i])) revert NeedWriteGear();
        }
        _write(slots, words, new string[](count), new string[](count), new string[](count), new string[](count));
    }

    /// Same slot rules as write(), but a word with the gear collection and serial 0 mints a SkyGear token
    /// in this transaction (key/label/reforge/enchants at the matching index). Always attested.
    function writeGear(
        uint8[] calldata slots,
        uint256[] calldata words,
        string[] calldata keys,
        string[] calldata labels,
        string[] calldata reforges,
        string[] calldata enchants
    ) external attested {
        uint256 count = slots.length;
        require(
            count == words.length && count == keys.length && count == labels.length && count == reforges.length
                && count == enchants.length && count > 0 && count <= 8
        );
        _write(slots, words, keys, labels, reforges, enchants);
    }

    /// Packed write of one or two plain fungible slots. Calldata is 36 bytes (selector + one
    /// bytes32) instead of 196/260 for write(uint8[],uint256[]), which matters on Somnia (160 gas/byte).
    /// Layout (big-endian): byte 0 = n (1 or 2); byte 1 = slot0; bytes 2-7 = word0 as uint48
    /// (item in bits 0-31, count in 32-47); if n==2, byte 8 = slot1 and bytes 9-14 = word1 as uint48.
    /// Remaining bytes must be zero. Collection/serial bits are rejected (use write() or writeGear()).
    function writePacked(bytes32 packed) external guarded {
        uint256 p = uint256(packed);
        uint256 n = p >> 248;
        require(n == 1 || n == 2);
        if (n == 1) {
            require(p & ((uint256(1) << 192) - 1) == 0);
        } else {
            require(p & ((uint256(1) << 136) - 1) == 0);
        }
        uint8 slot0 = uint8(p >> 240);
        uint256 word0 = uint256(uint48(p >> 192));
        uint256[] memory ids = new uint256[](4);
        int256[] memory deltas = new int256[](4);
        uint256 nIds;
        nIds = _writePlain(slot0, word0, ids, deltas, nIds);
        if (n == 2) {
            uint8 slot1 = uint8(p >> 184);
            uint256 word1 = uint256(uint48(p >> 136));
            require(slot0 != slot1);
            nIds = _writePlain(slot1, word1, ids, deltas, nIds);
        }
        _flushItems(msg.sender, ids, deltas, nIds);
    }

    function craft(uint8 fromSlot, uint8 toSlot) external attested {
        require(fromSlot < BAG && toSlot < BAG);
        if (toSlot == STAR) revert StarSlot();
        uint256 from = bag[msg.sender][fromSlot];
        require(address(uint160(from >> 64)) == address(0));
        require(uint32(from) == uint32(cobble));
        uint256 count = uint16(from >> 32);
        require(count >= 1);
        count -= 1;
        uint256 left = count == 0 ? 0 : (uint256(uint32(cobble)) | (count << 32));
        if (toSlot == fromSlot) {
            require(left == 0);
        } else {
            require(bag[msg.sender][toSlot] == 0);
            bag[msg.sender][fromSlot] = left;
        }
        uint256[] memory ids = new uint256[](1);
        int256[] memory deltas = new int256[](1);
        ids[0] = cobble;
        deltas[0] = -1;
        uint256 serial = aotv.mint(msg.sender);
        uint256 forged = (uint256(1) << 32) | (uint256(uint160(address(aotv))) << 64) | (serial << 224);
        _clear(msg.sender, bag[msg.sender][toSlot], toSlot);
        _put(msg.sender, toSlot, forged, "", "", "", "", 0);
        _flushItems(msg.sender, ids, deltas, 1);
        emit Forged(msg.sender, serial, toSlot);
    }

    /// Mana spend only; it cannot create or move items, so it needs no attestation.
    function cast(uint8 handSlot) external {
        require(handSlot < BAG);
        uint256 word = bag[msg.sender][handSlot];
        require(address(uint160(word >> 64)) == address(aotv));
        uint256 serial = uint32(word >> 224);
        require(aotv.ownerOf(serial) == msg.sender);
        _spend(MANA_COST);
        emit Cast(msg.sender, serial);
    }

    /// /withdraw: the blade leaves the bag and goes to the player's main wallet as a free NFT.
    function withdrawNft(uint8 slot, address to) external attested {
        require(slot < BAG && to != address(0));
        uint256 word = bag[msg.sender][slot];
        require(address(uint160(word >> 64)) == address(aotv) && uint16(word >> 32) == 1);
        uint256 serial = uint32(word >> 224);
        require(aotv.ownerOf(serial) == msg.sender && aotv.locked(serial));
        _clear(msg.sender, word, slot);
        bag[msg.sender][slot] = 0;
        aotv.setLocked(serial, false);
        aotv.transferFrom(msg.sender, to, serial);
        emit Withdrawn(msg.sender, serial, to);
    }

    /// /deposit-nft: a blade the game wallet received back goes into an empty bag slot and is locked again.
    function depositNft(uint8 slot, uint256 serial) external attested {
        require(slot < BAG && bag[msg.sender][slot] == 0);
        if (slot == STAR) revert StarSlot();
        require(aotv.ownerOf(serial) == msg.sender && !aotv.locked(serial));
        aotv.setLocked(serial, true);
        _put(msg.sender, slot, (uint256(1) << 32) | (uint256(uint160(address(aotv))) << 64) | (serial << 224), "", "", "", "", 0);
        emit Deposited(msg.sender, serial, slot);
    }

    /// /withdraw nft: a SkyGear tool, weapon or armor piece leaves the bag as a free NFT.
    function withdrawGear(uint8 slot, address to) external attested {
        require(slot < BAG && to != address(0));
        uint256 word = bag[msg.sender][slot];
        require(address(uint160(word >> 64)) == address(gears) && uint16(word >> 32) == 1);
        uint256 serial = uint32(word >> 224);
        require(serial != 0 && gears.ownerOf(serial) == msg.sender && gears.locked(serial));
        _clear(msg.sender, word, slot);
        bag[msg.sender][slot] = 0;
        gears.setLocked(serial, false);
        gears.transferFrom(msg.sender, to, serial);
        emit GearWithdrawn(msg.sender, serial, to);
    }

    /// /deposit-nft: a SkyGear token the game wallet received back goes into an empty slot and is locked again.
    function depositGear(uint8 slot, uint256 serial) external attested {
        require(slot < BAG && bag[msg.sender][slot] == 0 && serial != 0);
        if (slot == STAR) revert StarSlot();
        require(gears.ownerOf(serial) == msg.sender && !gears.locked(serial));
        uint32 item = gears.itemOf(serial);
        require(item != 0);
        gears.setLocked(serial, true);
        _put(
            msg.sender,
            slot,
            (uint256(1) << 32) | (uint256(uint160(address(gears))) << 64) | (uint256(item)) | (serial << 224),
            "",
            "",
            "",
            "",
            0
        );
        emit GearDeposited(msg.sender, serial, slot);
    }

    /// One-time import of a player's bag and combat word (admin, before closeMigration).
    /// ERC-1155 balances and NFT serials must already have been migrateMinted; this only lays out slots.
    function migrate(address player, uint8[] calldata slots, uint256[] calldata words, uint256 combatWord) external migration {
        require(slots.length == words.length);
        for (uint256 i = 0; i < slots.length; i++) {
            require(slots[i] < BAG);
            if (slots[i] == STAR && words[i] != 0) revert StarSlot();
            require(!_isGearMint(words[i]));
            _clear(player, bag[player][slots[i]], slots[i]);
            _put(player, slots[i], words[i], "", "", "", "", 0);
        }
        combat[player] = combatWord;
    }

    function _write(
        uint8[] calldata slots,
        uint256[] calldata words,
        string[] memory keys,
        string[] memory labels,
        string[] memory reforges,
        string[] memory enchants
    ) private {
        uint256 count = slots.length;
        uint256[] memory ids = new uint256[](16);
        int256[] memory deltas = new int256[](16);
        uint256[] memory prevs = new uint256[](count);
        uint256 nIds;
        for (uint256 i = 0; i < count; i++) {
            require(slots[i] < BAG);
            if (slots[i] == STAR && words[i] != 0) revert StarSlot();
            for (uint256 j = 0; j < i; j++) {
                require(slots[i] != slots[j]);
            }
            uint256 prev = bag[msg.sender][slots[i]];
            prevs[i] = prev;
            nIds = _noteFungible(prev, -1, ids, deltas, nIds);
            _clear(msg.sender, prev, slots[i]);
            bag[msg.sender][slots[i]] = 0;
        }
        for (uint256 i = 0; i < count; i++) {
            _put(msg.sender, slots[i], words[i], keys[i], labels[i], reforges[i], enchants[i], prevs[i]);
            nIds = _noteFungible(bag[msg.sender][slots[i]], 1, ids, deltas, nIds);
        }
        _flushItems(msg.sender, ids, deltas, nIds);
    }

    function _writePlain(uint8 slot, uint256 word, uint256[] memory ids, int256[] memory deltas, uint256 nIds)
        private
        returns (uint256)
    {
        require(slot < BAG);
        if (slot == STAR && word != 0) revert StarSlot();
        require(word >> 64 == 0);
        nIds = _noteFungible(bag[msg.sender][slot], -1, ids, deltas, nIds);
        _clear(msg.sender, bag[msg.sender][slot], slot);
        bag[msg.sender][slot] = 0;
        _put(msg.sender, slot, word, "", "", "", "", 0);
        nIds = _noteFungible(bag[msg.sender][slot], 1, ids, deltas, nIds);
        return nIds;
    }

    function _put(
        address player,
        uint8 slot,
        uint256 word,
        string memory key,
        string memory label,
        string memory reforge,
        string memory enchants,
        uint256 prev
    ) internal {
        if (word == 0) {
            bag[player][slot] = 0;
            return;
        }
        address collection = address(uint160(word >> 64));
        uint256 count = uint16(word >> 32);
        if (collection == address(0)) {
            require(uint32(word) != 0 && count > 0 && count <= 64);
            bag[player][slot] = word;
            return;
        }
        if (collection == address(gears)) {
            require(count == 1 && uint32(word) != 0);
            uint256 serial = uint32(word >> 224);
            if (serial == 0) {
                if (
                    address(uint160(prev >> 64)) == address(gears) && uint32(prev) == uint32(word) && uint16(prev >> 32) == 1
                        && uint32(prev >> 224) != 0
                ) {
                    word = prev;
                    serial = uint32(prev >> 224);
                } else {
                serial = gears.mint(player, uint32(word), 0, key, label, reforge, enchants);
                word = (uint256(1) << 32) | (uint256(uint160(address(gears))) << 64) | uint32(word) | (serial << 224);
                emit GearMinted(player, serial, slot);
                }
            } else {
                require(gears.ownerOf(serial) == player && gears.locked(serial) && gears.itemOf(serial) == uint32(word));
            }
            uint8 mark = placedGear[player][serial];
            require(mark == 0 || mark == slot + 1);
            placedGear[player][serial] = slot + 1;
            bag[player][slot] = word;
            return;
        }
        require(collection == address(aotv) && count == 1);
        uint256 blade = uint32(word >> 224);
        require(blade != 0 && aotv.ownerOf(blade) == player && aotv.locked(blade));
        uint8 seen = placedAotv[player][blade];
        require(seen == 0 || seen == slot + 1);
        placedAotv[player][blade] = slot + 1;
        bag[player][slot] = word;
    }

    function _clear(address player, uint256 previous, uint8 slot) internal {
        address collection = address(uint160(previous >> 64));
        if (collection == address(aotv)) {
            uint256 serial = uint32(previous >> 224);
            if (placedAotv[player][serial] == slot + 1) {
                placedAotv[player][serial] = 0;
            }
            return;
        }
        if (collection == address(gears)) {
            uint256 serial = uint32(previous >> 224);
            if (placedGear[player][serial] == slot + 1) {
                placedGear[player][serial] = 0;
            }
        }
    }

    function _isGearMint(uint256 word) private view returns (bool) {
        return address(uint160(word >> 64)) == address(gears) && uint16(word >> 32) == 1 && uint32(word >> 224) == 0;
    }

    function _noteFungible(uint256 word, int256 sign, uint256[] memory ids, int256[] memory deltas, uint256 nIds)
        private
        pure
        returns (uint256)
    {
        if (word == 0 || address(uint160(word >> 64)) != address(0)) {
            return nIds;
        }
        uint256 item = uint32(word);
        int256 delta = sign * int256(uint256(uint16(word >> 32)));
        if (item == 0 || delta == 0) {
            return nIds;
        }
        for (uint256 i = 0; i < nIds; i++) {
            if (ids[i] == item) {
                deltas[i] += delta;
                return nIds;
            }
        }
        ids[nIds] = item;
        deltas[nIds] = delta;
        return nIds + 1;
    }

    function _flushItems(address player, uint256[] memory ids, int256[] memory deltas, uint256 nIds) private {
        for (uint256 i = 0; i < nIds; i++) {
            int256 delta = deltas[i];
            if (delta > 0) {
                items.mint(player, ids[i], uint256(delta));
            } else if (delta < 0) {
                items.burn(player, ids[i], uint256(-delta));
            }
        }
    }

    function _spend(uint256 cost) internal {
        uint256 have = manaOf(msg.sender);
        require(have >= cost);
        uint256 packedWord = combat[msg.sender];
        uint256 hp = uint32(packedWord >> 96);
        if (hp == 0) {
            hp = 100;
        }
        uint256 left = have - cost;
        uint256 speedUntil = block.timestamp + 3;
        combat[msg.sender] = left | (block.timestamp << 32) | (hp << 96) | (speedUntil << 128);
    }
}
