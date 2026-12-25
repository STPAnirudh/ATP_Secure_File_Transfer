"""Test 7: cryptographic security / tamper rejection on the phone host.

Each case handshakes AND authenticates as the paired desktop (Phase 2:
handshake alone is not authentication), then sends corrupted data:
  7.3A tampered ciphertext   -> rejected (AEAD tag failure)
  7.3B tampered auth tag     -> rejected
  7.4  whole-file SHA-256 mismatch -> completion reported unsuccessful
"""
import hashlib
import json
import uuid

from atp_acceptance import ensure_paired, parse_config, tcp_client


def _open_transfer(cfg, identity, filename, sha256_hash):
    """Handshake + AUTH + TRANSFER_INIT; returns (client, key, id)."""
    from backend.app.tcp_engine.protocol import MsgType, ProtocolEngine
    client = tcp_client(cfg, identity)
    client.connect()
    key = client.perform_handshake()
    auth = client.authenticate()
    assert auth.get("authenticated"), f"TCP auth failed: {auth}"
    transfer_id = str(uuid.uuid4())
    client.sock.sendall(ProtocolEngine.pack_json(MsgType.TRANSFER_INIT, {
        "transfer_id": transfer_id,
        "filename": filename,
        "file_size": 1024,
        "total_chunks": 1,
        "sha256_hash": sha256_hash,
    }))
    msg_type, body = ProtocolEngine.read_message_sync(client.sock)
    assert msg_type == MsgType.TRANSFER_ACK, (
        f"Expected TRANSFER_ACK, got {msg_type}: {body}")
    return client, key, transfer_id


def _send_chunk(client, key, transfer_id, plaintext, tamper=None):
    from backend.app.tcp_engine.crypto import CryptographyEngine
    from backend.app.tcp_engine.protocol import ProtocolEngine
    nonce = CryptographyEngine.generate_nonce(0, client.client_salt)
    ciphertext, tag = CryptographyEngine.encrypt_chunk(
        key, plaintext, nonce)
    if tamper == "ciphertext":
        mutated = bytearray(ciphertext)
        mutated[10] ^= 0xFF
        ciphertext = bytes(mutated)
    elif tamper == "tag":
        mutated = bytearray(tag)
        mutated[0] ^= 0x01
        tag = bytes(mutated)
    client.sock.sendall(ProtocolEngine.pack_chunk(
        transfer_id=transfer_id, chunk_index=0, byte_offset=0,
        nonce=nonce, tag=tag, ciphertext=ciphertext))


def _expect_rejection(client, label):
    from backend.app.tcp_engine.protocol import MsgType, ProtocolEngine
    try:
        msg_type, body = ProtocolEngine.read_message_sync(client.sock)
        print(f"Server response ({label}): type={msg_type} body={body}")
        assert msg_type == MsgType.ERROR or any(
            word in body.lower()
            for word in (b"tamper", b"tag", b"failed", b"error")), (
            f"Server did not reject {label}")
        print(f"[PASS] Server rejected {label}")
    except (EOFError, ConnectionResetError):
        print(f"[PASS] Server dropped connection on {label}")


def test_tampered_ciphertext(cfg, identity):
    print("\n--- Test 7.3A: tampered ciphertext ---")
    client, key, tid = _open_transfer(cfg, identity, "tamper_test.bin",
                                      "a" * 64)
    try:
        _send_chunk(client, key, tid, b"A" * 1024, tamper="ciphertext")
        _expect_rejection(client, "tampered ciphertext")
    finally:
        client.close()


def test_tampered_tag(cfg, identity):
    print("\n--- Test 7.3B: tampered authentication tag ---")
    client, key, tid = _open_transfer(cfg, identity, "tag_tamper.bin",
                                      "b" * 64)
    try:
        _send_chunk(client, key, tid, b"B" * 1024, tamper="tag")
        _expect_rejection(client, "tampered tag")
    finally:
        client.close()


def test_whole_file_hash_mismatch(cfg, identity):
    print("\n--- Test 7.4: whole-file SHA-256 mismatch ---")
    from backend.app.tcp_engine.protocol import MsgType, ProtocolEngine
    plaintext = b"X" * 1024
    wrong_hash = hashlib.sha256(b"not the content").hexdigest()
    client, key, tid = _open_transfer(cfg, identity, "hash_mismatch.bin",
                                      wrong_hash)
    try:
        _send_chunk(client, key, tid, plaintext)
        ack_type, ack_body = ProtocolEngine.read_message_sync(client.sock)
        assert ack_type == MsgType.CHUNK_ACK, (
            f"Expected CHUNK_ACK, got {ack_type}: {ack_body}")
        client.sock.sendall(ProtocolEngine.pack_json(
            MsgType.COMPLETE, {"transfer_id": tid}))
        comp_type, comp_body = ProtocolEngine.read_message_sync(
            client.sock)
        print(f"Completion response: type={comp_type} body={comp_body}")
        payload = json.loads(comp_body.decode())
        assert payload.get("success") is False, (
            "Server marked a hash-mismatched file successful!")
        print("[PASS] Server caught the SHA-256 integrity violation")
    finally:
        client.close()


def main():
    cfg, _args = parse_config(__doc__)
    print("=== TEST 7: CRYPTOGRAPHIC SECURITY & INTEGRITY ===")
    identity = ensure_paired(cfg)
    test_tampered_ciphertext(cfg, identity)
    test_tampered_tag(cfg, identity)
    test_whole_file_hash_mismatch(cfg, identity)
    print("\n[PASS] All security / tamper-rejection tests passed")


if __name__ == "__main__":
    main()
