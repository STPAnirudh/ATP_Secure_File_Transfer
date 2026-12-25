# Implementation Status — ATP Secure File Transfer Network

**Status as of 25 December 2026**: The desktop node and Android app are
implemented with unified presence (Phase 1), host-approval pairing and
per-user privacy (Phase 2), and the Phase 3 hardening/packaging pass.
Automated verification is green (see §3); the on-device acceptance suite
has been parameterised and extended but **not yet run on physical
hardware**, and that checklist is the main outstanding item (§4).

Phase numbering note: Phases 1–3 below are the December 2026
presence/pairing/hardening programme. They sit on top of the earlier
foundation work (web console, TCP engine, crypto/resumability,
integration, benchmarks, and the original Android app), which is
summarised in §2 rather than renumbered.

---

## 1. Phase summary (December 2026)

| Phase | Scope | Status |
|---|---|---|
| **Phase 1 — Presence & identity parity** | Unified 60-second active-device presence with PC/mobile parity (host included in its own count); Android device-name setting and self-presence; device-rename race fixed; newest-first transfer/activity lists; guidance when no LAN/host is reachable; console offline state instead of a broken page. | Implemented; covered by backend tests (`test_presence_expiry_and_health_count_agree`, `test_presence_counts_agree_and_host_present`, device heartbeat/rename tests). On-device check pending (§4). |
| **Phase 2 — Pairing & per-user privacy** | Host-approval pairing (guest sends SHA-256 hash of its pairing secret → host approves → one-time claim of a Bearer token; host stores only the token hash; tokens never in URLs); loopback = host-admin (Android native/in-app console; PC `localhost` browser); per-user ACLs with non-parties receiving `404`; direct-to-recipient default; broadcast recipient snapshot with per-recipient delivery records; late joiners get no access; per-party delete with physical purge only when all parties have deleted; legacy migration that invents no recipients; TCP `AUTH_REQ` token authentication (handshake alone is not authentication). | Implemented on desktop backend and Android host; covered by `backend/tests/test_pairing_acl.py` and Android `PairingLogicTest`. On-device check pending (§4). See [docs/pairing-and-privacy.md](docs/pairing-and-privacy.md). |
| **Phase 3 — Hardening & packaging** | Pairing cancel (`POST /api/pairing/cancel`) on desktop, Android host, web console, and Android guest UI; Android host settings persist and are honoured (`chunk_size`/`max_clients`/`socket_timeout`; ports/directories/cipher fixed and reported as such); Android `.part` files keyed by transfer ID; honest security copy throughout (no inflated claims; plain-HTTP console and unauthenticated X25519 stated plainly); pinned `requirements.txt`; MIT `LICENSE`; Android `versionName 1.1.0` / `versionCode 2`, R8 minify + resource shrink, `proguard-rules.pro`, opt-in release signing via `android/keystore.properties`; regenerated frontend `package-lock.json`; parameterised acceptance tests with shared `atp_acceptance.py`, new `test3_pairing_privacy.py`, and the `test2` received-path fix. | Implemented; automated verification in §3. Acceptance suite not yet run on hardware; release build unsigned until a keystore is created (§4). |

## 2. Capability matrix (whole system)

| Capability | Status |
|---|---|
| **TCP file transmission** | `ATP1` framing, message types `0x01`–`0x10`, on desktop (`TcpTransferServer`/`TcpTransferClient`, :9000) and Android (`AtpTcpServer`/`AtpTcpClient`, :9000), including `DOWNLOAD_INIT`/`DOWNLOAD_ACK`. See [docs/tcp-protocol.md](docs/tcp-protocol.md). |
| **Multi-client handling** | Desktop `asyncio` loop with per-connection session isolation (`test_concurrency.py`, 5 simultaneous clients); Android coroutine-per-client (on-device coverage via `test4_multiple_devices.py`, pending). |
| **Chunked transmission** | Default 64 KB (65,536 B) bounded chunks on both platforms; Android chunk size is a persisted host setting. |
| **AES-256-GCM encryption** | 256-bit key, 96-bit nonce (4-byte session salt + 8-byte chunk index), 128-bit tag verified before disk write, both platforms. |
| **Tamper rejection** | Desktop verified in `test_tampering.py` / `test_crypto.py`; Android rejects on AEAD tag failure (acceptance `test7_security.py`, pending on device). |
| **Key establishment** | Ephemeral X25519 + HKDF-SHA256 (info `ATP-v1-session-key-derivation`, combined client+server salt) on both platforms. Not certificate-authenticated — see [docs/security.md](docs/security.md). |
| **Authentication** | Pairing token required on HTTP API and TCP `AUTH_REQ` on both host types; loopback acts as host-admin. Legacy username/password TCP auth is rejected. |
| **Per-user privacy** | Direct/broadcast ACLs, delivery records, per-party delete/purge, legacy migration — Phase 2 above. |
| **Presence** | 60-second heartbeat window, identical counting on PC and phone hosts, host included; newest-first lists — Phase 1 above. |
| **Resumable transfers** | SQLite checkpoints + on-disk partial validation; desktop verified in `test_resumable.py`; Android `.part` files are transfer-ID-keyed (acceptance `test5_resumable_transfers.py`, pending). |
| **Whole-file SHA-256** | Reassembled file hashed and compared before a transfer is marked complete, both platforms. |
| **Received-files vault** | Desktop `data/received/` with path-traversal checks; Android app-specific external storage `atp/received/`, filenames reduced to base name. Same-filename completions share the final vault filename (§4). |
| **Android connect mode** | QR scan (ZXing), manual address, `/24` subnet discovery via `GET /api/health`; host console in an in-app WebView; guest pairing-cancel UI. |
| **Android host mode** | Foreground service (`dataSync`) with persistent notification, WakeLock, WifiLock; NanoHTTPD console/API on :8000, TCP engine on :9000, live QR code, pairing approval in the Host tab, persisted host settings. |
| **Web console** | React SPA (Overview, Transfers, Send, Received, Activity, Security, Settings), pairing gate, offline state; same bundle served by desktop and bundled into the Android app. |
| **Packaging** | Pinned `requirements.txt` (fresh-venv verified), MIT `LICENSE`, frontend lockfile regenerated (`npm ci` verified), Android R8/shrink + opt-in signing (unsigned until keystore exists). |

## 3. Verification record

All entries 25 December 2026 unless noted.

| Check | Result |
|---|---|
| Backend test suite | `python -m pytest backend/tests -q` → **48 passed** (includes 20 pairing/ACL/cancel tests in `test_pairing_acl.py`). |
| Fresh-venv install | Clean virtualenv, `pip install -r requirements.txt`, then the backend suite passes (Python 3.12). |
| Android JVM unit tests | **17/17 passed** via JUnitCore (`PairingLogicTest` 8, `PartFilesTest` 5, `HostSettingsLogicTest` 4). The Gradle test worker could not run inside the verification sandbox, so `testDebugUnitTest` still needs a confirmation run on a normal dev machine. |
| Android lint | 0 errors, 64 warnings. |
| Android build | Debug and release (R8-minified, unsigned) builds compile; `versionName 1.1.0` / `versionCode 2`. |
| Frontend | `tsc` + Vite production build clean; `npm ci` clean against the regenerated `package-lock.json`. |
| Acceptance suite (`android_acceptance_tests/`, `test1`–`test7`) | Parameterised (CLI flags / environment variables, shared `atp_acceptance.py`), `test3_pairing_privacy.py` added, `test2` path fixed; scripts syntax/import-checked only — **not yet run against a real phone**. |
| Benchmarks | Desktop loopback numbers recorded earlier (up to 4.64 MB/s; resumption 1.62 s) — see [docs/benchmarking.md](docs/benchmarking.md). Not re-measured for Phases 1–3; no Android benchmark exists. |

## 4. Known gaps and limitations

1. **No on-device verification yet for Phases 1–3.** Neither an emulator
   nor a physical phone has run the current build. The acceptance suite
   (`test1`–`test7`, see `android_acceptance_tests/README.md`) plus a
   manual checklist — pairing approve/deny/cancel/revoke in both hosting
   modes, presence counts on PC vs phone, direct/broadcast privacy with a
   third device, screen-off hosting — is pending on real hardware.
2. **Cleartext HTTP control plane.** Console and `/api/*` are plain HTTP
   on the LAN (Android sets `usesCleartextTraffic="true"`); pairing tokens
   and metadata are observable/replayable by other LAN devices. File
   payloads on the TCP leg are AES-256-GCM encrypted, and the X25519
   exchange is not certificate-authenticated. Trusted Wi-Fi only; a
   pinned-TLS design sketch (not implemented) is in
   [docs/security.md](docs/security.md).
3. **Browser token is per-origin.** If the host's LAN IP changes, the
   browser's stored token does not apply to the new address; revoke the
   stale device entry and pair again.
4. **Broadcast snapshot timing.** Recipients are snapshotted at TCP
   transfer initiation; devices coming online afterwards are not added.
5. **Same-filename vault collision.** Completed transfers with the same
   filename share the final vault filename (later completion overwrites).
   In-progress `.part` files are transfer-ID-keyed and do not collide.
6. **Release APK unsigned** until `android/keystore.properties` and a
   keystore are created (template: `android/keystore.properties.example`).
   The `LICENSE` copyright holder is the placeholder "ATP Secure File
   Transfer contributors" and should be replaced before publishing.
7. **Bundled web console is a prebuilt snapshot.** Android host mode
   serves `android/app/src/main/assets/web/`; frontend changes must be
   rebuilt and copied there manually.
8. **Desktop settings are in-memory.** The desktop settings endpoint
   updates runtime values for the running process only; Android host
   settings (`chunk_size`/`max_clients`/`socket_timeout`) persist across
   restarts. Ports, directories, and cipher are fixed on Android and
   reported honestly rather than pretending to be editable.
9. **No Android benchmarks**, and desktop benchmark figures predate
   Phases 1–3.
