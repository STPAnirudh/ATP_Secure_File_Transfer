"""Test 4: multiple concurrent clients sending to the phone host.

Each worker sends as the same paired desktop identity (one approval);
concurrency, not identity count, is what is exercised. Use
--same-filename to check that simultaneous transfers of identically
named files with different content do not collide (partial files are
keyed by transfer_id, not filename).
"""
import hashlib
import os
import tempfile
import threading
import time
from pathlib import Path

from atp_acceptance import (ensure_paired, parse_config, server_sha256,
                            tcp_client)


def client_worker(cfg, identity, client_id, file_size, same_filename,
                  results):
    filename = ("multi_client_same.bin" if same_filename
                else f"multi_client_{client_id}.bin")
    try:
        data = os.urandom(file_size)
        expected_hash = hashlib.sha256(data).hexdigest()
        with tempfile.TemporaryDirectory(prefix="atp-acceptance-") as tmp:
            path = Path(tmp) / filename
            path.write_bytes(data)
            print(f"[Client {client_id}] Sending '{filename}' "
                  f"({file_size / 1048576:.1f} MB)...")
            start = time.time()
            res = tcp_client(cfg, identity).send_file(str(path))
            elapsed = time.time() - start
        passed = server_sha256(res) == expected_hash
        print(f"[Client {client_id}] Done in {elapsed:.2f}s | "
              f"hash match: {passed}")
        results[client_id] = {"passed": passed, "filename": filename,
                              "elapsed": elapsed,
                              "server_hash": server_sha256(res)}
    except Exception as err:  # report, then assert in main
        print(f"[Client {client_id}] Error: {err}")
        results[client_id] = {"passed": False, "error": str(err)}


def main():
    def extra(parser):
        parser.add_argument("--clients", type=int, default=2)
        parser.add_argument("--size-mb", type=int, default=5)
        parser.add_argument("--same-filename", action="store_true",
                            help="all clients send the same filename "
                                 "with different content")
    cfg, args = parse_config(__doc__, extra)
    print("=== TEST 4: MULTIPLE CONCURRENT CLIENT TRANSFERS ===")
    identity = ensure_paired(cfg)
    results = {}
    threads = [
        threading.Thread(
            target=client_worker,
            args=(cfg, identity, i + 1, args.size_mb * 1024 * 1024,
                  args.same_filename, results))
        for i in range(args.clients)
    ]
    start_all = time.time()
    for t in threads:
        t.start()
    for t in threads:
        t.join()
    print(f"\nAll {args.clients} transfers finished in "
          f"{time.time() - start_all:.2f}s")
    for cid in sorted(results):
        r = results[cid]
        print(f"Client {cid}: {r.get('filename')} | "
              f"{'PASS' if r.get('passed') else 'FAIL'} | "
              f"SHA256 {r.get('server_hash')}")
        assert r.get("passed") is True, f"Client {cid} failed: {r}"
    print("[PASS] Test 4: concurrent clients verified")


if __name__ == "__main__":
    main()
