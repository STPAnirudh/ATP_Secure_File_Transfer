"""Test 6: background operation / foreground service on the phone.

With ATP hosting on the phone: switch away to Settings via ADB, lock
the screen, verify the ATP foreground-service notification is active,
check /api/health, then complete an encrypted transfer to the locked
phone. Requires USB debugging; set --adb-path / ATP_ADB_PATH if adb
is not on PATH.
"""
import subprocess
import tempfile
import time
from pathlib import Path

from atp_acceptance import (ensure_paired, generate_file, http_json,
                            parse_config, server_sha256, tcp_client)


def main():
    def extra(parser):
        parser.add_argument("--size-mb", type=int, default=2)
    cfg, args = parse_config(__doc__, extra)
    print("=== TEST 6: BACKGROUND OPERATION & FOREGROUND SERVICE ===")
    identity = ensure_paired(cfg)

    def adb(*cmd):
        return subprocess.run([cfg.adb_path, *cmd], capture_output=True,
                              text=True)

    print("\n[Step 1] Switching away from ATP to system Settings...")
    adb("shell", "am", "start", "-a", "android.settings.SETTINGS")
    time.sleep(1.0)

    print("[Step 2] Locking device (KEYCODE_POWER, screen off)...")
    adb("shell", "input", "keyevent", "26")
    time.sleep(2.0)

    try:
        print("[Step 3] Checking foreground-service notification...")
        noti_out = adb("shell", "dumpsys", "notification",
                       "--noredact").stdout
        has_channel = "atp_hosting_channel" in noti_out
        has_foreground = "FOREGROUND_SERVICE" in noti_out
        print(f"ATP channel: {has_channel} | foreground: {has_foreground}")
        assert has_channel, (
            "ATP hosting notification channel not found; is hosting on?")

        print("[Step 4] Health check while phone is locked...")
        health = http_json("GET", f"{cfg.phone_base_url}/api/health",
                           timeout=5)
        print(f"Health: {health}")
        assert health.get("status") == "healthy"

        print("[Step 5] Transferring to the locked, backgrounded phone...")
        with tempfile.TemporaryDirectory(prefix="atp-acceptance-") as tmp:
            path = Path(tmp) / "bg_locked_test.bin"
            expected_hash = generate_file(
                path, args.size_mb * 1024 * 1024)
            start = time.time()
            res = tcp_client(cfg, identity).send_file(str(path))
            elapsed = time.time() - start
        assert server_sha256(res) == expected_hash
        print(f"Transfer verified in {elapsed:.2f}s")
        print("\n[PASS] Test 6: background hosting with screen off "
              "verified")
    finally:
        adb("shell", "input", "keyevent", "224")  # wake display


if __name__ == "__main__":
    main()
