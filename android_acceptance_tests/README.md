# ATP Android acceptance tests

On-device acceptance scripts, run from the desktop against a phone that
is **hosting** ATP (Android app in hosting mode, same Wi-Fi/LAN as the
PC). They exercise the real phone host over HTTP + the ATP TCP engine;
they are not part of the backend pytest suite and need a physical phone.

## Prerequisites

- Phone hosting ATP; note its LAN IP from the app / web UI.
- Python 3.12 with the repo dependencies: `pip install -r requirements.txt`
  (from the repo root). The scripts themselves use only the standard
  library plus the repo's `backend` package.
- Test 6 also needs USB debugging and `adb`.

## Pairing (Phase 2)

The desktop is just another paired device — there is no unauthenticated
path. On first run each script requests pairing as
"ATP Acceptance (desktop)"; **approve it on the phone** when prompted.
The claimed token is cached in `~/.atp-acceptance.json` (mode 0600) and
reused until the host revokes it. To use a pre-paired identity instead,
set `ATP_DEVICE_ID` and `ATP_DEVICE_TOKEN`. Test 3 additionally pairs a
second identity ("ATP Acceptance (third device)") unless
`ATP_THIRD_DEVICE_ID` / `ATP_THIRD_DEVICE_TOKEN` are set.

## Configuration

CLI flags override environment variables, which override defaults.
Every script accepts the common flags (`--help` lists them):

| Setting | Flag | Env var | Default |
| --- | --- | --- | --- |
| Phone LAN IP | `--phone-ip` | `ATP_PHONE_IP` | `192.168.1.6` |
| Phone HTTP port | `--phone-http-port` | `ATP_PHONE_HTTP_PORT` | `8000` |
| Phone TCP port | `--phone-tcp-port` | `ATP_PHONE_TCP_PORT` | `9000` |
| Desktop LAN IP | `--desktop-ip` | `ATP_DESKTOP_IP` | auto-detected |
| adb executable | `--adb-path` | `ATP_ADB_PATH` | `adb` on PATH, else the usual Windows SDK path |
| Downloaded-file dir (test 2) | `--received-dir` | `ATP_RECEIVED_DIR` | `<repo>/data/received` |
| Pre-paired identity | — | `ATP_DEVICE_ID`, `ATP_DEVICE_TOKEN` | — |
| Pairing request name | — | `ATP_DEVICE_NAME` | `ATP Acceptance (desktop)` |
| Token cache file | — | `ATP_ACCEPTANCE_STATE` | `~/.atp-acceptance.json` |
| Approval wait (s) | — | `ATP_PAIRING_TIMEOUT` | `180` |

Example (PowerShell):

```powershell
$env:ATP_PHONE_IP = "192.168.1.42"
python android_acceptance_tests\test1_desktop_to_android.py --sizes-mb 1,10
```

## Run order

Run in numeric order; each is independent, but test 1 establishes the
cached pairing the rest reuse.

1. `test1_desktop_to_android.py` — desktop → phone TCP transfers
   (default 1/100/200 MB; `--sizes-mb` to shrink), SHA-256 verified.
2. `test2_android_to_desktop.py` — phone vault → desktop download.
   Only the on-phone UI/loopback can act as the phone host, so the
   script uploads addressed to this desktop device and downloads it
   back into `<repo>/data/received`, verifying the hash. For a true
   phone-initiated send, use the Android app to send to this desktop
   and check the desktop UI / `data/received` (desktop hosting) — see
   the script docstring.
3. `test3_pairing_privacy.py` — unapproved device blocked (HTTP 401,
   TCP auth refused, pending request cancellable via
   `POST /api/pairing/cancel`), approved direct transfer, and
   third-device isolation (not listed; detail/download 404).
4. `test4_multiple_devices.py` — concurrent clients to the phone
   (`--clients`, `--size-mb`; `--same-filename` checks same-name
   transfers with different content do not collide).
5. `test5_resumable_transfers.py` — drop mid-transfer, resume from
   checkpoint with the same transfer_id, hash verified.
6. `test6_background_operation.py` — ADB: leave the app, lock the
   screen, foreground-service notification + health + transfer while
   locked.
7. `test7_security.py` — tampered ciphertext, tampered AEAD tag, and
   whole-file SHA-256 mismatch are all rejected.

## Notes

- Shared config/pairing/HTTP helpers live in `atp_acceptance.py`.
- Test 3 was added in Phase 3 (the suite previously jumped from test 2
  to test 4); pairing/privacy is the Phase 2 behaviour that had no
  on-device coverage.
- These scripts were syntax/import-checked in CI-like conditions but
  can only be fully executed against a real phone on the LAN.
