// SPDX-License-Identifier: MIT
pragma solidity ^0.8.24;

import "../SkyKeys.sol";
import "../SkyWord2.sol";

interface VmW {
    function prank(address) external;
    function addr(uint256) external returns (address);
    function sign(uint256, bytes32) external returns (uint8, bytes32, bytes32);
    function expectRevert() external;
    function expectRevert(bytes4) external;
}

contract SkyWord2Test {
    VmW constant vm = VmW(address(uint160(uint256(keccak256("hevm cheat code")))));
    uint256 constant SIGNER_PK = 0x5151;
    uint256 constant COBBLE = 1851776868;
    SkyKeys keys;
    Aotv2 blades;
    SkyWord2 word;
    address signer;
    address player = address(0xA1);

    function setUp() public {
        signer = vm.addr(SIGNER_PK);
        keys = new SkyKeys(signer);
        blades = new Aotv2();
        word = new SkyWord2(address(blades), COBBLE, signer, address(keys));
        blades.setHold(address(word));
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

    function testWritePackedOneSlot() public {
        vm.prank(player);
        word.writePacked(_pack1(0, _cobble(8)));
        uint256[] memory bag = word.wordsOf(player);
        require(bag[0] == _cobble(8), "slot0");
        require(bag[1] == 0, "slot1 empty");
    }

    function testWritePackedTwoSlots() public {
        vm.prank(player);
        word.writePacked(_pack2(0, _cobble(8), 2, _cobble(1)));
        uint256[] memory bag = word.wordsOf(player);
        require(bag[0] == _cobble(8), "slot0");
        require(bag[2] == _cobble(1), "slot2");
    }

    function testWritePackedMatchesWrite() public {
        uint8[] memory slots = new uint8[](1);
        uint256[] memory words = new uint256[](1);
        slots[0] = 3;
        words[0] = _cobble(4);
        vm.prank(player);
        word.write(slots, words);
        uint256 viaWrite = word.wordsOf(player)[3];
        slots[0] = 4;
        vm.prank(player);
        word.writePacked(_pack1(4, _cobble(4)));
        require(word.wordsOf(player)[4] == viaWrite, "same word");
    }

    function testWritePackedRejectsTrailingBits() public {
        // Collection/serial bits cannot be expressed in the 48-bit word field.
        // Leftover bytes in the unused tail of the bytes32 must revert.
        bytes32 dirty = bytes32(uint256(_pack1(0, _cobble(1))) | 1);
        vm.prank(player);
        (bool ok,) = address(word).call(abi.encodeCall(SkyWord2.writePacked, (dirty)));
        require(!ok, "trailing bits must revert");
    }

    function testWritePackedRejectsStar() public {
        vm.prank(player);
        (bool ok,) = address(word).call(abi.encodeCall(SkyWord2.writePacked, (_pack1(8, _cobble(1)))));
        require(!ok, "star must revert");
    }

    function testWriteStillHandlesEightSlots() public {
        uint8[] memory slots = new uint8[](8);
        uint256[] memory words = new uint256[](8);
        slots[0] = 0; slots[1] = 1; slots[2] = 2; slots[3] = 3;
        slots[4] = 4; slots[5] = 5; slots[6] = 6; slots[7] = 7;
        for (uint256 i = 0; i < 8; i++) words[i] = _cobble(i + 1);
        vm.prank(player);
        word.write(slots, words);
        uint256[] memory bag = word.wordsOf(player);
        require(bag[0] == _cobble(1) && bag[7] == _cobble(8), "eight");
    }
}
