# Android App — Connect Mode & Host Mode

The Android app in `android/` is a native Kotlin ATP node. It is not a
thin wrapper around the desktop: it implements the same `ATP1` wire
protocol, cryptographic handshake, HTTP control plane, pairing/privacy
rules, and SQLite checkpointing as the Python backend, so a phone can
act as a guest of a desktop host, as a host for other devices, or both.
Presence, pairing, and ACL behaviour match the PC host (see
[pairing-and-privacy.md](pairing-and-privacy.md)).

- **Package / applicationId**: `com.atp.transfer`
- **Version**: `versionName 1.1.0` (`versionCode 2`)
- **SDK levels**: `minSdk 26` (Android 8.0), `compileSdk` / `targetSdk 36`
- **Build**: Gradle wrapper (Gradle 9.9.0), Java 17 compile options

---

## 1. The two modes

The app has five tabs — **Overview**, **Connect**, **Host**, **Console**,
and **Vault** — built around two modes. Both assume all devices share
one Wi-Fi network; there is no internet relay. If no host is reachable,
the app says so and guides you to check the network instead of failing
silently.

### Connect mode (guest of another host)

The phone joins an existing ATP host (normally the desktop node started
with `python start.py`, or another phone hosting):

1. **Scan QR** — Point the camera at the QR code in the host console.
   The code encodes the host URL (`http://<host-ip>:8000`); the app
   parses it, remembers it, and opens it.
2. **Manual address** — Type the host IP/hostname; port 8000 is
   appended if omitted.
3. **Subnet auto-discovery** — The app probes every other address in
   its own `/24` subnet (`<prefix>1`–`<prefix>254`, in parallel batches
   of 25, 400 ms timeouts) with `GET http://<ip>:8000/api/health` and
   lists the ATP nodes that answer.

The phone then **pairs** like any guest: it requests access under its
device name, the host approves, and the phone claims its token. While
the request is pending, the app shows a cancel bar so you can withdraw
the request (`POST /api/pairing/cancel`) instead of leaving it hanging
on the host. Once approved, the host's web console opens in the
**Console** tab (an in-app WebView with a native file chooser), so
sending files and downloading happen through the same console UI as on
desktop. Under the hood those transfers run over the encrypted `ATP1`
TCP plane on port 9000; HTTP is only the control plane.

### Host mode (phone as the ATP node)

Toggling hosting on in the **Host** tab starts `AtpHostingService`, a
foreground service that turns the phone into a full ATP node:

- **Device name**: settable in the app; the phone appears under that
  name in presence lists and pairing screens, and counts itself in its
  own active-device list (60-second heartbeat rule, same as PC).
- **HTTP control plane on port 8000** (`AtpHttpServer`, NanoHTTPD):
  serves the bundled web console from `assets/web/` and implements the
  same `/api/*` surface as the desktop — `health`, `network-info`,
  `pairing` (request/status/claim/cancel/devices/approve/deny/revoke),
  `devices` (+ heartbeat/rename), `transfers` (list/delete,
  `send-client` upload bridge), `files` (list/download/delete),
  `activity`, `security/status`, and `settings` — with the same
  token authentication and per-user ACLs (non-parties get `404`).
- **Pairing approvals**: new requests post a notification and appear
  in the Host tab (and the in-app console's Settings page, which acts
  as the loopback host-admin channel). Approve, deny, or revoke there.
- **TCP transfer engine on port 9000** (`AtpTcpServer`): accepts
  concurrent `ATP1` clients (coroutine per connection), performs the
  X25519 handshake, requires `AUTH_REQ` token authentication, receives
  and resumes encrypted chunk streams, and serves party-only vault
  downloads (`DOWNLOAD_INIT`).
- **Host settings that persist**: `chunk_size`, `max_clients`, and
  `socket_timeout` are stored in SharedPreferences, survive hosting
  and app restarts, and are honoured by the servers. Ports (8000/9000),
  storage directories, and the cipher suite are fixed on Android; the
  settings endpoint reports them as fixed rather than accepting values
  nothing would honour.
- **Background operation**: persistent foreground notification (with a
  Stop action), partial WakeLock (up to 24 hours), and a WifiLock
  (`WIFI_MODE_FULL_LOW_LATENCY` on Android 10+), so hosting continues
  with the screen off or the app backgrounded.
- **QR sharing**: the Host tab shows a live QR code encoding
  `http://<phone-ip>:8000`, plus copy/open actions for the URL.
- **Outbound sends**: when a browser uploads a file through the
  phone-hosted console, `POST /api/transfers/send-client` bridges it
  onwards with `AtpTcpClient` to the target node's TCP port,
  addressed direct-to-recipient by default or as an explicit
  broadcast.

Received files appear in the **Vault** tab, where they can be opened
or shared via `FileProvider`, or deleted (per-party delete: the
physical file is purged only when every party has deleted it).

---

## 2. How Android interoperates with the desktop

Interoperability is by construction: the Kotlin and Python
implementations share every wire-level constant and rule.

| Aspect | Shared definition |
|---|---|
| Framing | 9-byte header: magic `ATP1`, 1-byte message type, 4-byte big-endian body length |
| Message types | `0x01`–`0x10`, including `DOWNLOAD_INIT` (`0x0F`) / `DOWNLOAD_ACK` (`0x10`) — see [tcp-protocol.md](tcp-protocol.md) |
| Authentication | `AUTH_REQ` `{device_id, token}` mandatory after the handshake, both directions; handshake alone authenticates nobody |
| Chunk packet | 60-byte header (UUID, index, offset, nonce, tag, ciphertext length) + AES-GCM ciphertext; 64 KB default chunks |
| Key exchange | Ephemeral X25519; handshake bodies are 32-byte public key + 4-byte salt |
| Key derivation | HKDF-SHA256, info `ATP-v1-session-key-derivation`, salt = client salt ‖ server salt, 32-byte output |
| Chunk encryption | AES-256-GCM, 128-bit tag, nonce = 4-byte sender session salt ‖ 8-byte big-endian chunk index |
| Integrity | SHA-256 of the complete file, verified after reassembly |
| Resume | Server reports a validated resume offset in `TRANSFER_ACK` / `RESUME_RESP`, cross-checked against SQLite checkpoints and the partial file on disk; resume is sender-only |
| Privacy | Direct-by-default addressing, broadcast snapshot + delivery records, per-party delete, `404` for non-parties |
| Presence | Active = heartbeat within 60 seconds, host included, both host types |
| Ports | HTTP 8000, TCP 9000 on both node types |

The only cryptographic difference is the library: Bouncy Castle
(`bcprov-jdk18on`) provides X25519/HKDF on Android, while the desktop
uses the Python `cryptography` package; AES-GCM and SHA-256 use the
platform JCE on Android.

One transport fact to know: the console/API are plain HTTP on the LAN
on both node types, so tokens and metadata are observable on that
network while file payloads on the TCP leg are encrypted. See
[security.md](security.md).

---

## 3. Code layout

```text
android/app/src/main/java/com/atp/transfer/
├── AtpApplication.kt        # Bouncy Castle provider, DB singleton, notification channel
├── ui/
│   ├── MainActivity.kt      # Tabs, connect/discovery, host toggle/QR, WebView console, vault, guest pairing-cancel
│   └── QrScannerActivity.kt # ZXing camera scanner
├── service/
│   └── AtpHostingService.kt # Host-mode foreground service, WakeLock/WifiLock, notifications
├── server/
│   ├── AtpHttpServer.kt     # NanoHTTPD control plane (:8000), /api/*, static console
│   └── AtpTcpServer.kt      # ATP1 TCP server (:9000), auth, receive/resume/download
├── client/
│   └── AtpTcpClient.kt      # ATP1 TCP client: handshake, auth, send with resume + progress
├── auth/
│   └── PairingLogic.kt      # Pairing/ACL decision logic (unit-tested)
├── settings/
│   └── HostSettings.kt      # Persisted chunk_size/max_clients/socket_timeout
├── identity/
│   └── DeviceIdentity.kt    # Persistent device ID + display name
├── crypto/
│   └── AtpCrypto.kt         # X25519, HKDF-SHA256, AES-256-GCM, SHA-256
├── protocol/
│   ├── AtpProtocol.kt       # ATP1 framing, message types, chunk pack/unpack
│   └── PartFiles.kt         # Transfer-ID-keyed .part naming
└── db/
    └── AtpDatabase.kt       # SQLite: transfers, deliveries, chunks, activity, security, devices
```

Key dependencies (from `android/app/build.gradle.kts`): AndroidX
Core/AppCompat/Material/ConstraintLayout/Lifecycle, Kotlin Coroutines,
NanoHTTPD 2.3.1, Bouncy Castle 1.79, ZXing (`zxing-android-embedded` +
`core`), JUnit 4 for JVM unit tests.

### Storage on the phone

- **Vault / partial files**: app-specific external storage under
  `atp/received/` (falling back to internal storage), e.g.
  `Android/data/com.atp.transfer/files/atp/received/`. In-progress
  transfers are `<transferId>__<filename>.part` in the same folder —
  keyed by transfer ID so concurrent same-named transfers do not
  collide — until SHA-256 verification passes and they are renamed to
  the final filename. Two completed transfers with the same filename
  share that final name (later completion overwrites).
- **Database**: `atp_transfers.db` (app-private SQLite) mirroring the
  desktop schema: transfers, per-recipient deliveries, chunk
  checkpoints, activity, security audit, and paired devices (token
  hashes only).
- **Settings / identity**: SharedPreferences (host settings, device
  name/ID).

### Permissions

Declared in `AndroidManifest.xml`: internet/network/Wi-Fi state and
multicast, WakeLock, foreground service (`dataSync`) and
notifications, camera (QR scanning, optional hardware), and
legacy/media storage reads. Camera and notification permissions are
requested at runtime when the relevant feature is first used. The
manifest sets `usesCleartextTraffic="true"` because the LAN console is
plain HTTP (see [security.md](security.md)).

---

## 4. Building and running

**Android Studio**: open the `android/` directory, sync Gradle, and run
the `app` configuration on a device/emulator running Android 8.0+.

**Command line** (JDK 17+):

```powershell
cd android
.\gradlew.bat assembleDebug     # APK: app\build\outputs\apk\debug\app-debug.apk
.\gradlew.bat installDebug      # install on a connected device
.\gradlew.bat testDebugUnitTest # JVM unit tests (17 tests)
.\gradlew.bat lintDebug         # Android lint
```

(On macOS/Linux use `./gradlew`.)

**Release builds** enable R8 minification and resource shrinking
(`android/app/proguard-rules.pro` keeps the by-name/reflection
libraries — Bouncy Castle provider, NanoHTTPD, ZXing — intact).
Signing is opt-in: copy `android/keystore.properties.example` to
`android/keystore.properties`, create a keystore with the `keytool`
command in that file, and fill in your own values (never commit the
properties file or keystore). Without it, `assembleRelease` produces
an **unsigned** APK that cannot be installed as an update or
published.

> **Stale-console warning**: host mode serves the prebuilt web bundle
> committed in `android/app/src/main/assets/web/`. Nothing rebuilds it
> automatically. After changing `frontend/`, rebuild it
> (`npm run build` in `frontend/`) and copy `frontend/dist/` over
> `assets/web/` before building the APK, or the phone will host an
> outdated console.

---

## 5. Tests

- **JVM unit tests** (`android/app/src/test/`): 17 tests —
  `PairingLogicTest` (pairing/ACL decisions), `PartFilesTest`
  (transfer-ID-keyed `.part` naming), `HostSettingsLogicTest`
  (settings validation/persistence logic). Verified 17/17 via
  JUnitCore on 25 December 2026; the Gradle test worker could not run
  in that verification sandbox, so run `testDebugUnitTest` on a
  normal dev machine to confirm through Gradle.
- **Lint**: 0 errors, 64 warnings (25 December 2026).
- **Acceptance scripts** (`android_acceptance_tests/`): manual,
  real-device scripts `test1`–`test7` run from the desktop against a
  phone hosting ATP. They are parameterised by CLI flags /
  environment variables (shared `atp_acceptance.py`); the desktop
  pairs as a normal device on first run, so approve it on the phone.
  `test3_pairing_privacy.py` covers unapproved-device blocking,
  pairing cancel, and third-device isolation. The suite has **not
  yet been run on hardware** for the current build. See
  [testing.md](testing.md) and `android_acceptance_tests/README.md`.
