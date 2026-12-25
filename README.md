# ATP — Secure Multi-Client File Transfer Network

**Chunk-verified file transfer over a custom TCP protocol, with AES-256-GCM
authenticated encryption on the transfer leg, host-approved device pairing,
per-user transfer privacy, and resumable transfers.**

ATP runs as a desktop node (Python backend + React web console) and as a
native Android app. Both speak the same `ATP1` wire protocol and enforce the
same pairing and privacy rules, so a phone can connect to a desktop host,
host a node itself, or transfer with another ATP node on the same Wi-Fi
network. No cloud service is involved; everything stays on the local network.

> **Read the security model before relying on it.** File payloads on the TCP
> leg are encrypted with AES-256-GCM, but the web console and HTTP API run
> over plain HTTP on the LAN, so pairing tokens and metadata are observable
> by other devices on that network. Use ATP on Wi-Fi you trust. See
> [Security model and limitations](#6-security-model-and-limitations) and
> [docs/security.md](docs/security.md).

Inspired closely by the visual language of the
[Agnos Design Studio](https://agnos-wbs.framer.website/).

---

## 1. Features

- **Custom TCP transfer engine** (`ATP1`, port 9000)
  - Explicit 9-byte length-prefix framing (magic `ATP1`, 1-byte message
    type, 4-byte big-endian body length) so message boundaries survive TCP
    stream fragmentation. Message types run `0x01`–`0x10`; see
    [docs/tcp-protocol.md](docs/tcp-protocol.md).
  - Bounded 64 KB chunks streamed from disk, so large files are not loaded
    into memory.
  - Concurrent clients with isolated per-connection session state
    (desktop: `asyncio`; Android: coroutine per client).

- **Encrypted, integrity-checked payloads**
  - Every chunk is encrypted with AES-256-GCM (96-bit nonce, 128-bit tag)
    and the tag is verified before any plaintext is written to disk. A
    tampered chunk terminates the connection and is logged.
  - Session keys come from an ephemeral X25519 exchange plus HKDF-SHA256,
    so recorded sessions are not decryptable from a later key compromise
    (forward secrecy against a passive observer). The exchange is **not**
    certificate-authenticated; see §6.
  - After reassembly, the whole file's SHA-256 is compared with the digest
    announced at transfer start before the transfer is marked complete.
  - Resumable transfers: SQLite checkpoints record every verified chunk
    offset, cross-checked against the partial file on disk, so an
    interrupted transfer resumes from the last verified offset instead of
    restarting.

- **Host-approval pairing** (both hosting modes)
  - A new device requests access; the host approves or denies it. Only then
    does the guest claim a Bearer token, of which the host stores only a
    SHA-256 hash. Tokens are sent in the `Authorization` header, never in
    URLs. The host can revoke a device at any time.
  - A pending request can be withdrawn by the guest itself
    (`POST /api/pairing/cancel`).
  - The hosting device is a normal user, not an all-seeing admin: it sees
    its own transfers, plus host-admin actions (approving devices, server
    settings, security audit log).

- **Per-user privacy**
  - Sends are direct-to-recipient by default; only sender and recipient can
    list, inspect, download, or delete a direct transfer. Non-parties get
    `404`, as if it did not exist.
  - Broadcast is explicit opt-in. Recipients are snapshotted from the
    approved devices online when the broadcast starts, with a delivery
    record per recipient; devices that join later get no access.
  - Deleting removes your own access and history entry; the physical file
    is purged only once the sender and every recipient have deleted it.
  - Presence is unified across PC and phone hosting: a device counts as
    active if it has heartbeat within the last 60 seconds, the host itself
    included. Lists are newest-first.

- **Native Android app** (`android/`, version 1.1.0)
  - **Connect mode**: find a host by QR scan, manual address, or subnet
    auto-discovery, then use its console in the in-app WebView.
  - **Host mode**: the phone becomes a full ATP node — HTTP console on
    port 8000 and TCP engine on port 9000 — running as a foreground service
    with a persistent notification, WakeLock, and WifiLock so hosting
    continues with the screen off. A live QR code encodes the phone's
    `http://<phone-ip>:8000` URL.
  - A settable device name, a received-files Vault tab (open / share /
    delete), and host settings that persist (`chunk_size`, `max_clients`,
    `socket_timeout`).
  - See [docs/android.md](docs/android.md).

- **Web console** (React): Overview, Transfers, Send File, Received Files,
  Activity, Security, and Settings pages, with a pairing gate for guests
  and an offline state when the host is unreachable. The same console is
  served by the desktop node and bundled into the Android app for host mode.

## 2. Architecture summary

Each node has two planes:

| Plane | Port | Desktop | Android host |
|---|---|---|---|
| HTTP control plane (console + `/api/*`, plain HTTP) | 8000 | FastAPI + Uvicorn | NanoHTTPD, bundled console |
| TCP data plane (`ATP1`, AES-256-GCM chunks) | 9000 | `asyncio` socket engine | Coroutine-per-client engine |
| Checkpoint / identity database | — | `data/atp_transfers.db` (SQLite, WAL) | `atp_transfers.db` (app-private SQLite) |
| Received-files vault | — | `data/received/` | App-specific external storage, `atp/received/` |

HTTP handles management and telemetry (pairing, listings, settings) and
bridges browser uploads into the TCP engine; the file bytes themselves move
over the encrypted TCP leg. Identity comes from the pairing token (or
loopback, for the host itself) and is enforced on every API call and on the
TCP `AUTH_REQ` step — completing the X25519 handshake alone does not
authenticate a client. Full detail: [docs/architecture.md](docs/architecture.md)
and [docs/pairing-and-privacy.md](docs/pairing-and-privacy.md).

**Technology stack**

- Frontend: React 19, TypeScript, Vite, Tailwind CSS v4, React Router.
- Desktop backend: Python (3.12 is the tested version), FastAPI, Uvicorn,
  SQLite3; `cryptography` for X25519/HKDF/AES-GCM.
- Android: Kotlin, AndroidX/Material, Kotlin Coroutines, NanoHTTPD,
  Bouncy Castle (X25519/HKDF), ZXing (QR), SQLite.
  `minSdk 26` (Android 8.0), `compileSdk`/`targetSdk 36`, Java 17.

## 3. Quickstart — desktop node

Prerequisites: Python 3.12 (the pinned dependencies in `requirements.txt`
are verified against it) and Node.js 20+ (only needed to build the frontend
bundle if `frontend/dist` is missing).

```bash
python -m venv .venv
# Windows: .venv\Scripts\activate     macOS/Linux: source .venv/bin/activate
pip install -r requirements.txt
python start.py
```

`start.py` is the single-command launcher: it creates the `data/`
directories, builds the frontend bundle if `frontend/dist/index.html` is
missing, detects the LAN IP, starts the HTTP console and the TCP engine,
and opens the console in your browser. (`backend/run_server.py` is a thin
alias that delegates to the same launcher.)

- On the hosting PC: <http://localhost:8000> — this loopback console is the
  host-admin view where you approve pairing requests.
- From other devices on the same Wi-Fi: `http://<your-lan-ip>:8000`, or
  scan the QR code shown in the console.
- API reference (Swagger UI): <http://localhost:8000/docs>
- Ports can be overridden with `ATP_HTTP_PORT` / `ATP_TCP_PORT`
  (see `.env.example`); the host's display name with `ATP_DEVICE_NAME`.

### Frontend development

```bash
cd frontend
npm ci            # install exactly the locked dependencies
npm run dev       # Vite dev server on :5173, proxying /api to 127.0.0.1:8000
npm run build     # type-check (tsc) + production bundle into frontend/dist
```

After changing the frontend, rebuild and copy `frontend/dist/` over
`android/app/src/main/assets/web/` before building the APK, or the phone
will host the older bundled console — no Gradle task does this for you.

## 4. Quickstart — Android app

Prerequisites: Android Studio, or a JDK 17+ with the Gradle wrapper in
`android/`.

```powershell
cd android
.\gradlew.bat assembleDebug    # debug APK: app\build\outputs\apk\debug\app-debug.apk
.\gradlew.bat installDebug     # build and install on a connected device
```

(On macOS/Linux use `./gradlew`.) Android Studio works too: open the
`android/` folder, let Gradle sync, and run the `app` configuration.

Release builds enable R8 minification and resource shrinking
(`android/app/proguard-rules.pro`). Signing is opt-in via
`android/keystore.properties` — copy `android/keystore.properties.example`,
create a keystore with the `keytool` command shown there, and fill in your
own values. Until that file exists, `assembleRelease` produces an
**unsigned** APK, which cannot be installed as an update or published.
`keystore.properties` and keystore files must never be committed.

## 5. Pairing how-to

Pairing works the same whichever device hosts. The host approves each new
device once; after that the device reconnects with its token.

### Hosting on the PC

1. Start the desktop node (§3) and open <http://localhost:8000> on the PC
   itself. This loopback console acts as the host user — it is the only
   browser that can approve devices. (A browser on the same PC opened via
   the LAN IP is treated as a guest.)
2. On the guest device, open `http://<pc-lan-ip>:8000` (or scan the QR code
   in the console / connect from the Android app). Enter a recognisable
   device name and request access.
3. Back on the PC console's Settings page, approve the request. The guest
   then claims its token automatically and the console unlocks.
4. Changed your mind while waiting? The guest can cancel its own pending
   request from the pairing screen. To remove an approved device later,
   revoke it from the same Settings page; its token stops working
   immediately.

### Hosting on the phone

1. In the Android app's **Host** tab, set the device name if you like, then
   turn hosting on. The tab shows the phone's URL and a QR code for it.
2. Guests open that URL (browser or ATP app) and request access as above.
3. Approve or deny from the app's Host tab (a notification is posted for
   new requests) or from the in-app console's Settings page. The in-app
   console is the host-admin channel, equivalent to `localhost` on the PC.
4. Revoking works the same way. Received files land in the **Vault** tab.

Notes that apply to both modes:

- A token belongs to one host origin (scheme + IP + port) in the browser.
  If the host's LAN IP changes, the browser will not find its stored token
  for the new address; revoke the stale entry on the host and pair again.
  A lost token likewise means revoke + re-pair — tokens are never re-issued
  or rotated silently.
- A direct recipient may be offline when you send; the delivery stays
  pending until that device downloads the file.
- If a guest cannot reach the host at all, check both devices are on the
  same Wi-Fi (not a guest network with client isolation) and that the
  host's firewall allows ports 8000 and 9000.

## 6. Security model and limitations

What ATP does:

- **Pairing-gated access.** Every API endpoint beyond minimal health and
  the pairing handshake itself requires a valid token (or loopback host
  identity). Per-user ACLs are enforced server-side on list, detail,
  download, delete, resume, and activity; non-parties receive `404`.
- **Token hygiene.** Guests send only a hash of their pairing secret; the
  host stores only a hash of each issued token; tokens travel in the
  `Authorization` header, never in URLs.
- **Encrypted transfer leg.** TCP chunks are AES-256-GCM encrypted under an
  ephemeral X25519 + HKDF-SHA256 session key, with per-chunk tag
  verification before disk write and a whole-file SHA-256 check at the end.
  `AUTH_REQ` with the pairing token is mandatory after the handshake; the
  handshake alone authenticates nobody.

Known limitations — please do not deploy around these by assumption:

- **The HTTP control plane is cleartext.** The console and `/api/*` run
  over plain HTTP on the LAN, so a device on the same network can observe
  pairing tokens and transfer metadata (names, sizes, who sent to whom)
  and could replay a token. File contents on the TCP leg remain encrypted,
  but treat the LAN as trusted: home/office Wi-Fi, not public or shared
  networks. A design sketch for closing this with pinned self-signed TLS
  is in [docs/security.md](docs/security.md); it is **not implemented**.
- **The X25519 exchange is not certificate-authenticated.** It protects
  against passive observers; an active attacker on the LAN who can
  intercept the TCP connection could man-in-the-middle the handshake.
  Pairing-token authentication limits who the host will serve, but does
  not bind the session key to a verified host identity.
- **Token-per-origin in browsers.** If the host's IP changes, stored
  browser tokens do not carry over; revoke and re-pair (see §5).
- **Broadcast snapshot timing.** Broadcast recipients are the approved
  devices online when the transfer is initiated on the TCP leg; a device
  that comes online moments later is not added.
- **Same-filename vault files.** Two completed transfers with the same
  filename share the final vault filename (in-progress `.part` files are
  transfer-id-keyed and do not collide). The later completion overwrites
  the earlier file's contents at that path.
- **Release APK unsigned by default** until you create your own keystore
  (§4).
- **On-device verification pending.** The pairing/privacy behaviour is
  covered by automated backend tests and Android JVM unit tests, but the
  current build has not yet been through the on-device acceptance suite
  (§7) on physical hardware.

## 7. Testing

Verified on 25 December 2026 (detail in [docs/testing.md](docs/testing.md)
and [IMPLEMENTATION_STATUS.md](IMPLEMENTATION_STATUS.md)):

| Suite | Result | How to run |
|---|---|---|
| Backend pytest | **48 passed** | `python -m pytest backend/tests -q` |
| Android JVM unit tests | **17/17 passed** (JUnitCore; the Gradle test worker could not run in the verification sandbox) | `cd android && .\gradlew.bat testDebugUnitTest` on a normal dev machine |
| Android lint | 0 errors, 64 warnings | `cd android && .\gradlew.bat lintDebug` |
| Frontend | `tsc` + Vite build clean; `npm ci` clean against the regenerated lockfile | `cd frontend && npm ci && npm run build` |
| Acceptance suite (real phone) | Parameterised scripts `test1`–`test7`, **not yet run on hardware** | See `android_acceptance_tests/README.md` |

The acceptance scripts run from the desktop against a phone hosting ATP.
Configuration is via CLI flags or environment variables (for example
`ATP_PHONE_IP`); the desktop pairs as a normal device on first run and you
approve it on the phone. `test3_pairing_privacy.py` covers the pairing and
isolation behaviour. Benchmarks (desktop loopback) are in
[docs/benchmarking.md](docs/benchmarking.md): `python -m backend.benchmark`.

## 8. Project structure

```text
.
├── start.py                    # Single-command desktop launcher
├── requirements.txt            # Pinned Python dependencies (runtime + tests)
├── LICENSE                     # MIT (see §10)
├── backend/
│   ├── run_server.py           # Alias delegating to start.py
│   ├── benchmark.py            # Throughput / resumption benchmarks
│   ├── app/
│   │   ├── main.py             # FastAPI app; starts the TCP engine
│   │   ├── config.py           # Ports, paths, protocol constants
│   │   ├── auth.py             # Pairing identity, presence, host-admin
│   │   ├── database.py         # SQLite schema + migrations (WAL mode)
│   │   ├── routers/            # /api: pairing, transfers, files, devices, ...
│   │   └── tcp_engine/         # ATP1 protocol, crypto, TCP client/server
│   └── tests/                  # 48 pytest tests
├── frontend/                   # React + TypeScript web console (Vite)
├── android/
│   ├── keystore.properties.example  # Release signing template
│   └── app/src/
│       ├── main/java/com/atp/transfer/
│       │   ├── ui/             # MainActivity (tabs, connect/host), QR scanner
│       │   ├── service/        # Host-mode foreground service
│       │   ├── server/         # Android HTTP (NanoHTTPD) + TCP servers
│       │   ├── client/         # Android ATP1 TCP client
│       │   ├── auth/           # Pairing/ACL decision logic
│       │   ├── settings/       # Persisted host settings
│       │   ├── identity/       # Device identity / name
│       │   ├── crypto/         # X25519/HKDF/AES-GCM (Bouncy Castle)
│       │   ├── protocol/       # ATP1 framing, chunk packing, .part naming
│       │   └── db/             # SQLite: transfers, deliveries, devices, audit
│       ├── main/assets/web/    # Prebuilt web console served in host mode
│       └── test/               # 17 JVM unit tests
├── android_acceptance_tests/   # On-device acceptance scripts test1–test7
├── data/                       # Desktop runtime data (uploads, received, db)
└── docs/                       # Architecture, protocol, security, testing
```

## 9. Documentation

- [Architecture & System Design](docs/architecture.md)
- [Android App (Connect / Host modes)](docs/android.md)
- [Pairing & Per-User Privacy](docs/pairing-and-privacy.md)
- [TCP Wire Protocol Specification](docs/tcp-protocol.md)
- [Security & Cryptography Reference](docs/security.md)
- [Testing & Verification Guide](docs/testing.md)
- [Performance Benchmarks](docs/benchmarking.md)
- [Implementation Status](IMPLEMENTATION_STATUS.md)

## 10. License

MIT — see [LICENSE](LICENSE). The copyright line in that file currently
reads "ATP Secure File Transfer contributors" as a placeholder holder name;
replace it with the actual copyright holder before publishing.
