# Architecture & System Design

## 1. System overview

The **Secure Multi-Client File Transfer Network (ATP)** separates five
concerns, and every plane exists twice: once in the desktop node
(Python + React) and once in the Android node (Kotlin). The two
implementations share the wire protocol, cryptographic parameters, and
pairing/privacy rules, so either node can host and either can be a
guest on the same LAN. PC-host and phone-host behaviour is intended to
be at parity — same presence rule, same ACLs, same pairing flow.

- **TCP data plane**: framed, chunked, authenticated byte transmission
  (`ATP1`, port 9000).
- **Cryptographic plane**: ephemeral X25519 key establishment,
  HKDF-SHA256 session-key derivation, AES-256-GCM chunk encryption.
- **Identity & privacy plane**: host-approval pairing, Bearer tokens
  (hash-only storage), per-user ACLs, 60-second presence.
- **State & checkpoint plane**: SQLite tracking chunk receipts, byte
  offsets, transfers, per-recipient deliveries, devices, and audit
  trails.
- **HTTP control plane + presentation**: REST endpoints and the React
  console (port 8000, plain HTTP — see [security.md](security.md)),
  plus the native Android UI.

```mermaid
flowchart TD
    subgraph Guest ["Guest device"]
        UI["Web console / Android app"]
        TCP_CLI["TCP transfer client"]
    end

    subgraph Host ["ATP host (PC or phone)"]
        API["HTTP control API (:8000)"]
        TCP_SRV["TCP server (:9000)"]
        AUTH["Pairing + ACL checks"]
        LEDGER[("SQLite: devices, transfers, deliveries, checkpoints")]
        VAULT[("Received-files vault")]
    end

    UI -->|"Pairing request / Bearer token"| API
    API --> AUTH
    AUTH --> LEDGER
    UI -->|"Send / download (bridged)"| API
    TCP_CLI <-->|"1. X25519 handshake"| TCP_SRV
    TCP_CLI -->|"2. AUTH_REQ (device_id + token)"| TCP_SRV
    TCP_SRV --> AUTH
    TCP_CLI -->|"3. Framed AES-GCM chunks"| TCP_SRV
    TCP_SRV -->|"4. Verify AEAD tag, write plaintext"| VAULT
    TCP_SRV -->|"5. Checkpoint offset + delivery state"| LEDGER
    TCP_SRV -->|"6. CHUNK_ACK"| TCP_CLI
```

## 2. Component separation

### 2.1 HTTP control plane vs TCP data plane

Ordinary web uploads buffer large byte streams and offer no fine-grained
resumption when Wi-Fi drops. In ATP, HTTP is for management and
telemetry — pairing, listings, settings, activity — and bridges browser
uploads/downloads into the TCP engine. The file bytes move over raw TCP
on port 9000 under the custom binary framing in
[tcp-protocol.md](tcp-protocol.md). The console/API run over plain HTTP
on the LAN; only the TCP leg is encrypted. That asymmetry is the main
known limitation and is documented in [security.md](security.md).

### 2.2 Identity, presence, and privacy

- **Pairing**: a guest requests access (sending only a hash of its
  pairing secret), the host approves, and the guest claims a Bearer
  token in a one-time claim; the host stores only the token's hash.
  Guests can cancel a pending request; the host can deny or revoke.
- **Loopback host-admin**: requests from `localhost` (PC browser) or
  the Android native/in-app console act as the host user. Everything
  else needs a token. The host is otherwise a normal user with its own
  transfers only.
- **ACLs**: identity is derived server-side from the token on every
  HTTP call and on TCP `AUTH_REQ`; direct transfers are visible only
  to sender + recipient, broadcasts only to sender + snapshot
  recipients, and non-parties get `404`. See
  [pairing-and-privacy.md](pairing-and-privacy.md).
- **Presence**: one rule everywhere — active means heartbeat within
  60 seconds, host included — so active counts agree between the
  device list, health, PC host, and phone host. Lists are
  newest-first.

### 2.3 Client isolation & concurrency

- Desktop: `asyncio` socket loop, a dedicated session context per
  connection, ephemeral keys/nonces isolated per session.
- Android: coroutine per client with a concurrent session map.
- Partial files are segregated per transfer: desktop staging under
  `data/uploads/`, Android `.part` files keyed by transfer ID
  (`<transferId>__<filename>.part`) so same-named concurrent transfers
  cannot overwrite each other. (Completed same-filename transfers
  still share the final vault filename — a known limitation.)

### 2.4 Storage and path security

- **Staging/uploads** (desktop): `data/uploads/` holds active and
  interrupted partials; `data/received/` is the verified vault.
- **Android vault**: app-specific external storage under
  `atp/received/`; incoming filenames are reduced to their base name.
- **Path traversal protection**: file requests canonicalize paths and
  enforce that accessed files stay inside the vault directory.
- **Database**: SQLite (WAL on desktop) holds devices/pairing state,
  transfers, delivery records, chunk checkpoints, activity, and
  security audit. Pre-pairing data is migrated in place without
  inventing recipients (see [pairing-and-privacy.md](pairing-and-privacy.md)).

### 2.5 The Android node

The Android app (`android/`, Kotlin) mirrors the desktop planes
on-device; see [android.md](android.md) for the full breakdown.

- **Connect mode**: the phone is a guest. It finds a host by QR scan,
  manual address, or probing its `/24` subnet for `GET /api/health`
  on port 8000, pairs like any guest (including cancelling a pending
  request from the app UI), then loads the host console in an in-app
  WebView. Transfers still flow over the encrypted TCP plane.
- **Host mode**: a foreground service (`AtpHostingService`, WakeLock /
  WifiLock, persistent notification) runs the full node on the phone:
  `AtpHttpServer` (NanoHTTPD, port 8000) serves the bundled web
  console and the same `/api/*` surface, and `AtpTcpServer`
  (port 9000) accepts concurrent `ATP1` clients. Pairing approvals
  happen in the native Host tab or the in-app console.
- **Settings**: `chunk_size`, `max_clients`, and `socket_timeout`
  persist (SharedPreferences) and are honoured by the host; ports,
  directories, and cipher are fixed on Android and reported as fixed.
- **Crypto/protocol**: `AtpCrypto` (Bouncy Castle X25519/HKDF, JCE
  AES-GCM) and `AtpProtocol` reproduce the desktop framing, message
  types, HKDF info/salt construction, and nonce scheme, which is what
  makes desktop ↔ Android transfers interoperable in both directions.

### 2.6 Desktop node

- `start.py` (repo root) is the single-command launcher;
  `backend/run_server.py` delegates to it. It prepares `data/`, builds
  the frontend bundle if missing, and serves the console/API and TCP
  engine in one process.
- `backend/app/` holds the FastAPI app (`main.py`), configuration
  (`config.py`), identity/presence (`auth.py`), SQLite schema and
  migrations (`database.py`), `/api` routers (`routers/`: pairing,
  transfers, files, devices, activity, security, settings), and the
  TCP engine (`tcp_engine/`: protocol, crypto, client, server,
  storage).
- Desktop settings updates are in-memory for the running process
  (unlike Android's persisted host settings).
