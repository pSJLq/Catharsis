// SPDX-License-Identifier: MIT
pragma solidity ^0.8.24;

import "../SkyKeys.sol";
import "../SkyWord3.sol";

interface VmW3 {
    function prank(address) external;
    function warp(uint256) external;
    function addr(uint256) external returns (address);
    function sign(uint256, bytes32) external returns (uint8, bytes32, bytes32);
    function expectRevert() external;
    function expectRevert(bytes4) external;
}

contract SkyWord3Test {
    VmW3 constant vm = VmW3(address(uint160(uint256(keccak256("hevm cheat code")))));
    bytes32 constant TYPEHASH =
        keccak256("Attest(address player,address target,bytes32 call,uint256 value,uint256 nonce,uint256 deadline)");
    uint256 constant SIGNER_PK = 0x5151;
    uint256 constant COBBLE = 1851776868;
    uint256 constant SWORD = 1225076804;
    SkyKeys keys;
    Aotv2 blades;
    SkyGear2 gears;
    SkyItems stacks;
    SkyWord3 word;
    address signer;
    address player = address(0xA1);
    uint64 nonce = 1;

    function setUp() public {
        vm.warp(1_800_000_000);
        signer = vm.addr(SIGNER_PK);
        keys = new SkyKeys(signer);
        blades = new Aotv2();
        gears = new SkyGear2();
        stacks = new SkyItems();
        word = new SkyWord3(address(blades), address(gears), address(stacks), COBBLE, signer, address(keys));
        blades.setHold(address(word));
        gears.setHold(address(word));
        stacks.setHold(address(word));
        word.closeMigration();
    }

    function _cobble(uint256 count) internal pure returns (uint256) {
        return COBBLE | (count << 32);
    }

    function _pack1(uint8 slot, uint256 w) internal pure returns (bytes32) {
        return bytes32((uint256(1) << 248) | (uint256(slot) << 240) | (w << 192));
    }

    function _pack2(uint8 s0, uint256 w0, uint8 s1, uint256 w1) internal pure returns (bytes32) {
        return bytes32((uint256(2) << 248) | (uint256(s0) << 240) | (w0 << 192) | (uint256(s1) << 184) | (w1 << 136));
    }

    function _gearMintWord(uint256 item) internal view returns (uint256) {
        return (uint256(1) << 32) | (uint256(uint160(address(gears))) << 64) | item;
    }

    function _attested(bytes memory body) internal returns (bytes memory) {
        address target = address(word);
        uint64 n = nonce++;
        uint32 deadline = uint32(block.timestamp + 300);
        bytes32 digest = keccak256(
            abi.encodePacked(
                hex"1901",
                word.domainSeparator(),
                keccak256(abi.encode(TYPEHASH, player, target, keccak256(body), uint256(0), uint256(n), uint256(deadline)))
            )
        );
        (uint8 v, bytes32 r, bytes32 s) = vm.sign(SIGNER_PK, digest);
        bytes32 vs = bytes32(uint256(s) | (uint256(v - 27) << 255));
        return abi.encodePacked(body, n, deadline, r, vs);
    }

    function _do(bytes memory body) internal {
        bytes memory data = _attested(body);
        vm.prank(player);
        (bool ok, bytes memory ret) = address(word).call(data);
        require(ok, _why(ret));
    }

    function _why(bytes memory ret) internal pure returns (string memory) {
        if (ret.length >= 4) {
            bytes4 s;
            assembly {
                s := mload(add(ret, 32))
            }
            if (s == SkyWord3.NeedWriteGear.selector) return "NeedWriteGear";
            if (s == SkyWord3.StarSlot.selector) return "StarSlot";
            if (s == Attested.NoAttestation.selector) return "NoAttestation";
        }
        return "call failed";
    }

    function testWritePackedMints1155() public {
        vm.prank(player);
        word.writePacked(_pack1(0, _cobble(8)));
        require(word.wordsOf(player)[0] == _cobble(8), "slot");
        require(stacks.balanceOf(player, COBBLE) == 8, "balance");
        require(stacks.lockedOf(player, COBBLE) == 8, "locked");
    }

    function testWritePackedTwoSlotsNets1155() public {
        vm.prank(player);
        word.writePacked(_pack2(0, _cobble(8), 2, _cobble(1)));
        require(stacks.balanceOf(player, COBBLE) == 9, "sum");
        vm.prank(player);
        word.writePacked(_pack1(0, _cobble(3)));
        require(word.wordsOf(player)[0] == _cobble(3), "slot0");
        require(word.wordsOf(player)[2] == _cobble(1), "slot2");
        require(stacks.balanceOf(player, COBBLE) == 4, "net");
    }

    function testWritePackedIdempotentSameValue() public {
        vm.prank(player);
        word.writePacked(_pack1(0, _cobble(8)));
        vm.prank(player);
        word.writePacked(_pack1(0, _cobble(8)));
        require(stacks.balanceOf(player, COBBLE) == 8, "no extra mint");
    }

    function testWritePackedRejectsTrailingBits() public {
        bytes32 dirty = bytes32(uint256(_pack1(0, _cobble(1))) | 1);
        vm.prank(player);
        vm.expectRevert();
        word.writePacked(dirty);
    }

    function testWriteStillHandlesEightFungibleSlots() public {
        uint8[] memory slots = new uint8[](8);
        uint256[] memory words = new uint256[](8);
        for (uint256 i = 0; i < 8; i++) {
            uint8 slot = uint8(i == 8 ? 9 : i);
            if (slot == 8) slot = 9;
            slots[i] = slot == 8 ? 9 : uint8(i < 8 ? (i == 8 ? 9 : i) : i);
        }
        // slots 0-7 but 8 is STAR; use 0-7 except 8 is not in 0-7. 0-7 includes 8? 0..7 is 0,1,2,3,4,5,6,7 — no 8. OK.
        slots[0] = 0;
        slots[1] = 1;
        slots[2] = 2;
        slots[3] = 3;
        slots[4] = 4;
        slots[5] = 5;
        slots[6] = 6;
        slots[7] = 7;
        for (uint256 i = 0; i < 8; i++) {
            words[i] = _cobble(i + 1);
        }
        vm.prank(player);
        word.write(slots, words);
        require(stacks.balanceOf(player, COBBLE) == 36, "1+..+8");
    }

    function testWriteRejectsGearMintSentinel() public {
        uint8[] memory slots = new uint8[](1);
        uint256[] memory words = new uint256[](1);
        slots[0] = 0;
        words[0] = _gearMintWord(SWORD);
        vm.prank(player);
        vm.expectRevert(SkyWord3.NeedWriteGear.selector);
        word.write(slots, words);
    }

    function testWriteGearMintsUniqueAndRetryIsIdempotent() public {
        uint8[] memory slots = new uint8[](1);
        uint256[] memory words = new uint256[](1);
        string[] memory keyNames = new string[](1);
        string[] memory labels = new string[](1);
        string[] memory reforges = new string[](1);
        string[] memory enchants = new string[](1);
        slots[0] = 0;
        words[0] = _gearMintWord(SWORD);
        keyNames[0] = "iron_sword";
        labels[0] = "Barrow Blade";
        _do(abi.encodeCall(SkyWord3.writeGear, (slots, words, keyNames, labels, reforges, enchants)));
        uint256 stored = word.wordsOf(player)[0];
        uint256 serial = uint32(stored >> 224);
        require(serial == 1, "serial");
        require(gears.ownerOf(serial) == player, "owner");
        require(gears.locked(serial), "locked");
        require(gears.itemOf(serial) == uint32(SWORD), "item");
        require(stacks.balanceOf(player, SWORD) == 0, "no 1155 for unique");
        // resend the mint sentinel: must keep serial 1
        _do(abi.encodeCall(SkyWord3.writeGear, (slots, words, keyNames, labels, reforges, enchants)));
        require(word.wordsOf(player)[0] == stored, "same word");
        require(gears.nextId() == 2, "no second mint");
    }

    function testPlayerCannotTransferLocked1155() public {
        vm.prank(player);
        word.writePacked(_pack1(0, _cobble(4)));
        vm.prank(player);
        vm.expectRevert(SkyItems.Short.selector);
        stacks.safeTransferFrom(player, address(0xB0), COBBLE, 1, "");
    }

    function testCraftBurnsCobbleAndMintsBlade() public {
        vm.prank(player);
        word.writePacked(_pack1(0, _cobble(3)));
        _do(abi.encodeCall(SkyWord3.craft, (uint8(0), uint8(1))));
        require(word.wordsOf(player)[0] == _cobble(2), "left");
        uint256 bladeWord = word.wordsOf(player)[1];
        require(address(uint160(bladeWord >> 64)) == address(blades), "aotv");
        require(uint32(bladeWord >> 224) == 1, "blade 1");
        require(stacks.balanceOf(player, COBBLE) == 2, "burn one");
        require(blades.ownerOf(1) == player && blades.locked(1), "locked blade");
    }
}
