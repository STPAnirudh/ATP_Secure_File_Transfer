"""Test 2: Android (phone hosting) -> desktop file delivery.

Phase 2 model: a file sent on the phone lands in the phone vault
addressed to a recipient device, and the recipient downloads it. Only
the on-phone UI / loopback can act as the phone host itself, so this
script drives the same path with the desktop's paired identity:
upload to the phone's /api/transfers/send-client addressed to this
desktop device, then download it back from /api/files/{id}/download
and verify the hash. The downloaded copy is saved under the repo-root
data/received directory (override with --received-dir /
ATP_RECEIVED_DIR) -- the old script wrongly looked in
android_acceptance_tests/data/received.

Manual variant for a true phone-initiated send: in the Android app,
send a file to this desktop device, then check it appears in the
desktop web UI / data/received when the desktop is hosting, or
download it from the phone UI's file list.
"""
import hashlib
import os
import tempfile
import time
from pathlib import Path

from atp_acceptance import (ensure_paired, http_download, http_json,
                            http_upload_file, parse_config, sha256_file)


def main():
    def extra(parser):
        parser.add_argument("--size-mb", type=int, default=2)
        parser.add_argument("--keep", action="store_true",
                            help="keep the downloaded file and the "
                                 "transfer record on the phone")
    cfg, args = parse_config(__doc__, extra)
    print("=== TEST 2: ANDROID TO DESKTOP TRANSFER ===")
    identity = ensure_paired(cfg)
    token = identity["token"]

    filename = "from_android_file.bin"
    data = os.urandom(args.size_mb * 1024 * 1024)
    expected_hash = hashlib.sha256(data).hexdigest()
    print(f"Generated '{filename}' ({args.size_mb} MB), "
          f"SHA-256 {expected_hash}")

    with tempfile.TemporaryDirectory(prefix="atp-acceptance-") as tmp:
        src = Path(tmp) / filename
        src.write_bytes(data)
        start = time.time()
        result = http_upload_file(
            f"{cfg.phone_base_url}/api/transfers/send-client", src,
            form_fields={"target_device_id": identity["device_id"]},
            token=token)
        elapsed = time.time() - start
    transfer_id = result.get("transfer_id") or (
        result.get("transfer") or {}).get("id")
    assert transfer_id, f"No transfer_id in send-client response: {result}"
    speed = args.size_mb / elapsed if elapsed > 0 else 0
    print(f"Uploaded to phone vault in {elapsed:.2f}s ({speed:.2f} MB/s), "
          f"transfer {transfer_id}")

    dest = cfg.received_dir / filename
    http_download(
        f"{cfg.phone_base_url}/api/files/{transfer_id}/download",
        dest, token=token)
    print(f"Downloaded to {dest}")
    actual_hash = sha256_file(dest)
    assert actual_hash == expected_hash, (
        f"Hash mismatch: downloaded={actual_hash} "
        f"expected={expected_hash}")
    print(f"[PASS] Android-to-desktop delivery verified "
          f"({args.size_mb} MB, SHA-256 match)")

    if not args.keep:
        dest.unlink(missing_ok=True)
        http_json("DELETE",
                  f"{cfg.phone_base_url}/api/transfers/{transfer_id}",
                  token=token)


if __name__ == "__main__":
    main()
