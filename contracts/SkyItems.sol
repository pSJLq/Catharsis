// SPDX-License-Identifier: MIT
pragma solidity ^0.8.24;

/// Fungible SkyBlock bag stacks. One id per item type, balance = count, held by the player's purse.
/// While the tokens are in the game they are locked: only the bag contract (hold) can mint, burn, or move them.
/// Ordinary transfers can only move the unlocked remainder (after a withdraw).
contract SkyItems {
    string public constant name = "Catharsis Items";
    string public constant symbol = "CITEM";

    address public hold;
    address public admin;
    string public baseURI;

    mapping(address => mapping(uint256 => uint256)) private _balance;
    mapping(address => mapping(uint256 => uint256)) public lockedOf;
    mapping(address => mapping(address => bool)) private operators;

    event TransferSingle(address indexed operator, address indexed from, address indexed to, uint256 id, uint256 value);
    event TransferBatch(address indexed operator, address indexed from, address indexed to, uint256[] ids, uint256[] values);
    event ApprovalForAll(address indexed account, address indexed operator, bool approved);
    event URI(string value, uint256 indexed id);

    error Forbidden();
    error Short();
    error Zero();
    error Length();

    constructor() {
        admin = msg.sender;
        baseURI = "https://playcatharsis.xyz/item/";
    }

    /// Admin import of an existing stack (before setHold). Tokens are minted locked in the game.
    function migrateMint(address to, uint256 id, uint256 amount) external {
        if (msg.sender != admin || hold != address(0) || to == address(0) || id == 0 || amount == 0) revert Forbidden();
        _mintLocked(to, id, amount);
    }

    function setHold(address next) external {
        require(msg.sender == admin && hold == address(0) && next != address(0), "hold");
        hold = next;
        admin = address(0);
    }

    function mint(address to, uint256 id, uint256 amount) external {
        if (msg.sender != hold || to == address(0) || id == 0 || amount == 0) revert Forbidden();
        _mintLocked(to, id, amount);
    }

    function burn(address from, uint256 id, uint256 amount) external {
        if (msg.sender != hold || from == address(0) || amount == 0) revert Forbidden();
        uint256 locked = lockedOf[from][id];
        if (locked < amount || _balance[from][id] < amount) revert Short();
        lockedOf[from][id] = locked - amount;
        _balance[from][id] -= amount;
        emit TransferSingle(msg.sender, from, address(0), id, amount);
    }

    /// Hold may unlock a withdrawn amount so the player can move it as a normal ERC-1155.
    function setLocked(address player, uint256 id, uint256 next) external {
        if (msg.sender != hold) revert Forbidden();
        if (next > _balance[player][id]) revert Short();
        lockedOf[player][id] = next;
    }

    function balanceOf(address account, uint256 id) public view returns (uint256) {
        return _balance[account][id];
    }

    function balanceOfBatch(address[] calldata accounts, uint256[] calldata ids) external view returns (uint256[] memory out) {
        if (accounts.length != ids.length) revert Length();
        out = new uint256[](accounts.length);
        for (uint256 i = 0; i < accounts.length; i++) {
            out[i] = _balance[accounts[i]][ids[i]];
        }
    }

    function setApprovalForAll(address operator, bool ok) external {
        operators[msg.sender][operator] = ok;
        emit ApprovalForAll(msg.sender, operator, ok);
    }

    function isApprovedForAll(address account, address operator) external view returns (bool) {
        return operators[account][operator];
    }

    function safeTransferFrom(address from, address to, uint256 id, uint256 amount, bytes calldata) external {
        _transfer(from, to, id, amount);
    }

    function safeBatchTransferFrom(address from, address to, uint256[] calldata ids, uint256[] calldata amounts, bytes calldata) external {
        if (ids.length != amounts.length) revert Length();
        for (uint256 i = 0; i < ids.length; i++) {
            _transfer(from, to, ids[i], amounts[i]);
        }
        emit TransferBatch(msg.sender, from, to, ids, amounts);
    }

    function supportsInterface(bytes4 id) external pure returns (bool) {
        return id == 0xd9b67a26 || id == 0x0e89341c || id == 0x01ffc9a7;
    }

    function uri(uint256 id) external view returns (string memory) {
        return string.concat(baseURI, _num(id));
    }

    function _mintLocked(address to, uint256 id, uint256 amount) private {
        _balance[to][id] += amount;
        lockedOf[to][id] += amount;
        emit TransferSingle(msg.sender, address(0), to, id, amount);
    }

    function _transfer(address from, address to, uint256 id, uint256 amount) private {
        if (from == address(0) || to == address(0) || amount == 0) revert Zero();
        if (msg.sender != hold) {
            if (msg.sender != from && !operators[from][msg.sender]) revert Forbidden();
            uint256 bal = _balance[from][id];
            uint256 locked = lockedOf[from][id];
            if (bal < locked || bal - locked < amount) revert Short();
        } else {
            uint256 locked = lockedOf[from][id];
            if (locked >= amount) {
                lockedOf[from][id] = locked - amount;
            } else {
                lockedOf[from][id] = 0;
            }
        }
        if (_balance[from][id] < amount) revert Short();
        _balance[from][id] -= amount;
        _balance[to][id] += amount;
        emit TransferSingle(msg.sender, from, to, id, amount);
    }

    function _num(uint256 value) private pure returns (string memory) {
        if (value == 0) return "0";
        bytes memory buf = new bytes(78);
        uint256 i = 78;
        while (value != 0) {
            unchecked {
                i -= 1;
            }
            buf[i] = bytes1(uint8(48 + (value % 10)));
            value /= 10;
        }
        bytes memory out = new bytes(78 - i);
        for (uint256 j = 0; j < out.length; j++) {
            out[j] = buf[i + j];
        }
        return string(out);
    }
}
