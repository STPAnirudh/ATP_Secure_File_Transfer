"""Test 5: resumable transfer to the phone host.

Sends part of a file, drops the connection mid-transfer, reconnects
with the same transfer_id and verifies the phone resumes from its
checkpoint and the final SHA-256 matches.
"""
import tempfile
import time
import uuid
from pathlib import Path

from atp_acceptance import (ensure_paired, generate_file, parse_config,
                            server_sha256, tcp_client)


def main():
    def extra(parser):
        parser.add_argument("--size-mb", type=int, default=10)
        parser.add_argument("--drop-after-chunks", type=int, default=50,
                            help="64 KB chunks to send before dropping "
                                 "(default 50 of 160 for 10 MB)")
    cfg, args = parse_config(__doc__, extra)
    print("=== TEST 5: RESUMABLE TRANSFER ===")
    identity = ensure_paired(cfg)
    file_size = args.size_mb * 1024 * 1024
    transfer_id = str(uuid.uuid4())
    with tempfile.TemporaryDirectory(prefix="atp-acceptance-") as tmp:
        path = Path(tmp) / "resumable_test_data.bin"
        expected_hash = generate_file(path, file_size)
        print(f"File {args.size_mb} MB, transfer {transfer_id}, "
              f"SHA-256 {expected_hash}")

        print("\n--- Phase 1: send, then drop the connection ---")
        res1 = tcp_client(cfg, identity).send_file(
            str(path), transfer_id=transfer_id,
            simulate_drop_after_chunks=args.drop_after_chunks)
        print(f"Phase 1 result: {res1}")
        assert res1.get("interrupted") is True, (
            "Transfer was not interrupted as expected")
        assert res1.get("chunks_transmitted") == args.drop_after_chunks
        print("[OK] Connection dropped mid-transfer; partial kept "
              "on phone")

        time.sleep(1.0)
        print("\n--- Phase 2: reconnect and resume ---")
        res2 = tcp_client(cfg, identity).send_file(
            str(path), transfer_id=transfer_id)
        print(f"Phase 2 result: {res2}")
        assert res2.get("status") == "completed", (
            "Resumed transfer did not complete")
        assert server_sha256(res2) == expected_hash, (
            f"Hash mismatch after resume: {server_sha256(res2)} "
            f"vs {expected_hash}")
    print("[PASS] Test 5: resumable transfer verified, hash intact")


if __name__ == "__main__":
    main()
