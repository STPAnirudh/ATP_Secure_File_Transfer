"""Test 1: desktop -> Android (phone hosting) file transfers over TCP.

Sends files of increasing size to the phone host and verifies the
SHA-256 the phone reports for each reconstructed file. The desktop
pairs with the phone first (Phase 2); approve it on the phone if
prompted. See README.md / atp_acceptance.py for configuration.
"""
import tempfile
import time
from pathlib import Path

from atp_acceptance import (ensure_paired, generate_file, parse_config,
                            server_sha256, tcp_client)


def test_file_transfer(cfg, identity, filename, size_bytes):
    with tempfile.TemporaryDirectory(prefix="atp-acceptance-") as tmp:
        path = Path(tmp) / filename
        expected_hash = generate_file(path, size_bytes)
        print(f"Generating '{filename}' ({size_bytes / 1048576:.2f} MB), "
              f"SHA-256 {expected_hash}")
        client = tcp_client(cfg, identity)
        start = time.time()
        res = client.send_file(str(path))
        elapsed = time.time() - start
    speed = (size_bytes / 1048576) / elapsed if elapsed > 0 else 0
    print(f"Elapsed: {elapsed:.2f}s | Speed: {speed:.2f} MB/s | {res}")
    assert server_sha256(res) == expected_hash, (
        f"Hash mismatch: server={server_sha256(res)} "
        f"expected={expected_hash}")
    print(f"[PASS] {filename} verified on phone\n")
    return {"file": filename, "size_bytes": size_bytes,
            "elapsed_s": elapsed, "speed_mbps": speed,
            "sha256": expected_hash, "status": "PASS"}


def main():
    def extra(parser):
        parser.add_argument("--sizes-mb", default="1,100,200",
                            help="comma-separated sizes (default 1,100,200)")
    cfg, args = parse_config(__doc__, extra)
    print("=== TEST 1: DESKTOP TO ANDROID FILE TRANSFERS ===")
    print(f"Phone host: {cfg.phone_ip}:{cfg.phone_tcp_port} (TCP)")
    identity = ensure_paired(cfg)
    results = []
    for size_mb in [int(s) for s in args.sizes_mb.split(",") if s.strip()]:
        results.append(test_file_transfer(
            cfg, identity, f"test_{size_mb}mb.bin", size_mb * 1024 * 1024))
    print("=== TEST 1 SUMMARY ===")
    for r in results:
        print(f"File: {r['file']} | {r['size_bytes'] / 1048576:.1f} MB | "
              f"{r['speed_mbps']:.2f} MB/s | SHA256 {r['sha256'][:16]}... "
              f"| {r['status']}")


if __name__ == "__main__":
    main()
