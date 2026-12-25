# Testing & Verification Guide

Verification status as of **25 December 2026** is summarised here and
recorded in [../IMPLEMENTATION_STATUS.md](../IMPLEMENTATION_STATUS.md).
Headline: backend pytest **48 passed**, Android JVM unit tests
**17/17**, Android lint **0 errors / 64 warnings**, frontend type-check
+ build and `npm ci` clean. The on-device acceptance suite has been
parameterised and extended but **not yet run on physical hardware** —
that remains the outstanding verification step.

## 1. Backend automated tests (48)

```text
backend/tests/
├── test_crypto.py                  # 5: X25519, AES-GCM round-trip, ciphertext/tag tamper rejection, SHA-256
├── test_protocol.py                # 3: framing, chunk packing, magic-header validation
├── test_tcp_transfer.py            # 4: multi-chunk stream, empty file, vault download, TCP token auth
├── test_resumable.py               # 1: socket-drop fault injection, resume from verified offset
├── test_tampering.py               # 1: in-flight bit-flip rejection + audit logging
├── test_concurrency.py             # 1: 5 simultaneous concurrent client transfers
├── test_api.py                     # 8: health, transfers/files/activity/security/settings, network info, path traversal
├── test_devices_and_deletions.py   # 5: heartbeat/presence expiry, rename, history clear, cascade delete
└── test_pairing_acl.py             # 20: pairing lifecycle, ACLs, broadcast snapshot, per-party delete, legacy migration, presence agreement, TCP auth/download ACL, pairing cancel
```

### Running

From the repository root, in the project virtualenv (see the README
quickstart; `requirements.txt` includes `pytest` and `httpx`):

```powershell
pip install -r requirements.txt
python -m pytest backend/tests -q        # full suite: 48 tests
python -m pytest backend/tests/test_pairing_acl.py -v   # pairing/privacy/cancel only
python -m pytest backend/tests/test_crypto.py backend/tests/test_tampering.py -v
```

The suite was verified in a fresh virtualenv on Python 3.12:
`pip install -r requirements.txt` followed by
`python -m pytest backend/tests -q` passes. Tests use temporary
directories/ports and do not need a phone or a running server.

What the pairing/ACL file covers, specifically: pending devices cannot
access the API until approved and claimed; deny → re-request; revoke →
access fails → re-pair; a third user cannot list/inspect/download a
direct transfer; send validation; broadcast snapshot with late-joiner
exclusion; per-party delete and final purge; clear-mine-only; legacy
broadcast/direct migration and host-only vault orphans; presence counts
agreeing between endpoints with the host present; minimal public
health vs authenticated health; activity/security/settings ACLs;
broadcast with no online recipients rejected; TCP token authentication
and download ACL; and pairing cancel (pending succeeds and deletes the
row, wrong secret `403`, unknown device `404`, denied request
cancellable, approved/unclaimed `409`).

## 2. Android JVM unit tests (17)

```text
android/app/src/test/java/com/atp/transfer/
├── auth/PairingLogicTest.kt        # 8: pairing/ACL decision logic
├── protocol/PartFilesTest.kt       # 5: transfer-ID-keyed .part naming
└── settings/HostSettingsLogicTest.kt  # 4: host-settings validation/persistence logic
```

Run on a normal development machine:

```powershell
cd android
.\gradlew.bat testDebugUnitTest
.\gradlew.bat lintDebug
```

Recorded result (25 December 2026): **17/17 passed** when run via
JUnitCore, because the Gradle test worker could not execute inside
the verification sandbox; lint reported **0 errors, 64 warnings**.
Re-run `testDebugUnitTest` through Gradle on a dev machine to close
that loop. There are no instrumented (`androidTest`) tests; on-device
behaviour is covered by the acceptance suite below.

## 3. Frontend checks

```powershell
cd frontend
npm ci            # clean install from the regenerated package-lock.json
npm run build     # tsc type-check + Vite production bundle
npm run dev       # dev server on :5173, /api proxied to 127.0.0.1:8000
```

Recorded result (25 December 2026): `npm ci` clean, `tsc` + Vite build
clean. Remember that the Android app bundles a prebuilt copy of the
console (`android/app/src/main/assets/web/`); rebuild and copy
`frontend/dist/` there after frontend changes.

## 4. Android acceptance tests (real device, pending)

`android_acceptance_tests/` contains standalone scripts that run from
the desktop against a phone **hosting** ATP on the same Wi-Fi. They are
not pytest tests and need a physical phone. They have been
parameterised (CLI flags override environment variables, which
override defaults; shared helpers in `atp_acceptance.py`) and
syntax/import-checked, but **not yet executed on hardware** for the
current build. Full instructions: `android_acceptance_tests/README.md`.

| Script | Scenario |
|---|---|
| `test1_desktop_to_android.py` | Desktop → phone TCP transfers (default 1/100/200 MB; `--sizes-mb` to shrink), SHA-256 verified |
| `test2_android_to_desktop.py` | Upload addressed to the desktop device, download back into `<repo>/data/received`, hash verified (received-path fixed in Phase 3) |
| `test3_pairing_privacy.py` | Unapproved device blocked (HTTP `401`, TCP auth refused, pending request cancellable via `POST /api/pairing/cancel`), approved direct transfer, third-device isolation (`404`) |
| `test4_multiple_devices.py` | Concurrent clients to the phone (`--clients`, `--size-mb`; `--same-filename` checks same-name transfers do not collide in progress) |
| `test5_resumable_transfers.py` | Drop mid-transfer, resume from checkpoint with the same transfer ID, hash verified |
| `test6_background_operation.py` | ADB: leave the app, lock the screen; foreground-service notification, health, and a transfer while locked |
| `test7_security.py` | Tampered ciphertext, tampered AEAD tag, and whole-file SHA-256 mismatch are all rejected |

### Before running them

1. Install the app, enable **host mode** on the phone, and put phone
   and computer on the same Wi-Fi. Note the phone's LAN IP.
2. Install Python dependencies from the repo root
   (`pip install -r requirements.txt`). The scripts use only the
   standard library plus the repo's `backend` package; test 6 also
   needs USB debugging and `adb`.
3. Pairing applies: on first run each script requests pairing as
   "ATP Acceptance (desktop)" — **approve it on the phone**. The
   claimed token is cached in `~/.atp-acceptance.json` (mode `0600`)
   and reused until revoked. Test 3 pairs a second identity unless
   `ATP_THIRD_DEVICE_ID` / `ATP_THIRD_DEVICE_TOKEN` are set.
4. Configure via flags or environment, for example:

   ```powershell
   $env:ATP_PHONE_IP = "192.168.1.42"
   python android_acceptance_tests\test1_desktop_to_android.py --sizes-mb 1,10
   python android_acceptance_tests\test3_pairing_privacy.py --help   # all flags
   ```

   Key settings: `--phone-ip`/`ATP_PHONE_IP`,
   `--phone-http-port`/`ATP_PHONE_HTTP_PORT`,
   `--phone-tcp-port`/`ATP_PHONE_TCP_PORT`,
   `--desktop-ip`/`ATP_DESKTOP_IP`, `--adb-path`/`ATP_ADB_PATH`,
   `--received-dir`/`ATP_RECEIVED_DIR`.

Run in numeric order; test 1 establishes the cached pairing the rest
reuse. Record results in
[../IMPLEMENTATION_STATUS.md](../IMPLEMENTATION_STATUS.md) §3 and
update §4 once the suite has passed on hardware.

## 5. Benchmarks

Desktop loopback throughput/resumption figures are in
[benchmarking.md](benchmarking.md) (`python -m backend.benchmark`).
They predate the December 2026 phases and there is no Android
benchmark yet; treat them as historical desktop numbers, not current
guarantees.
