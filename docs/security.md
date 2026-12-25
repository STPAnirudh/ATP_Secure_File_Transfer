# Security Architecture & Cryptographic Specification

This document describes what ATP's security mechanisms do, what they do
not do, and the assumptions they rest on. The short version: **file
payloads on the TCP leg are encrypted and integrity-checked, and access
is gated by host-approved pairing — but the web console and HTTP API
run over plain HTTP on the LAN, and the X25519 exchange is not
certificate-authenticated.** Use ATP on Wi-Fi you trust.

## 1. Cryptographic suite (TCP leg)

| Component | Standard | Parameter | Role |
|---|---|---|---|
| Symmetric cipher | AES-GCM (RFC 5116) | 256-bit key, 128-bit tag | Authenticated chunk encryption |
| Key exchange | X25519 (RFC 7748) | Curve25519 | Ephemeral Diffie-Hellman per session |
| Key derivation | HKDF-SHA256 (RFC 5869) | SHA-256, 32-byte output, info `ATP-v1-session-key-derivation`, salt = client salt ‖ server salt | Derives the AES key from the ECDH secret |
| Nonce | NIST SP 800-38D | 96-bit: 4-byte session salt + 8-byte big-endian chunk index | Unique per chunk under a session key |
| Integrity digest | FIPS 180-4 | SHA-256 | Whole-file check after reassembly |

## 2. What each layer does

### 2.1 Ephemeral key establishment

Raw symmetric keys are never transmitted or stored in configuration.
Client and server generate single-use X25519 keypairs per session and
derive the session key with HKDF-SHA256. A passive observer who records
traffic cannot decrypt it later by compromising long-term material,
because there is no long-term key in the exchange (forward secrecy
against passive observation).

**Limit:** the exchange is unauthenticated Diffie-Hellman. Nothing
binds the peer's ephemeral public key to a verified host identity, so
an active attacker positioned on the LAN path could man-in-the-middle
the handshake. Pairing-token authentication (§2.3) decides who the
host will serve, but it does not authenticate the session key itself.

### 2.2 AES-GCM authenticated encryption

Each 64 KB chunk is encrypted under the session key with its own nonce
and a 128-bit authentication tag. The receiver verifies the tag
**before writing any plaintext to disk**; a single flipped bit in
ciphertext or tag fails verification, terminates the connection, and
is recorded in the security audit log. This detects in-flight
tampering of the payload leg; it does not hide that a transfer is
happening, its size, or its timing.

### 2.3 Pairing, authentication, and authorization

Access control is separate from transport encryption:

- A new device must be **approved by the host** before it can use the
  console/API or the TCP engine. The guest proves possession of its
  pairing secret (only its SHA-256 hash was sent at request time) and
  claims a Bearer token once; the host stores only the token's
  SHA-256 hash. Tokens travel in the `Authorization` header, never in
  URLs, and revocation takes effect immediately.
- TCP `AUTH_REQ` carries `{device_id, token}` and is mandatory after
  the handshake on both desktop and Android hosts — completing the
  X25519 handshake alone authenticates nobody. Legacy
  username/password TCP authentication is rejected.
- Loopback is the host-admin channel (PC `localhost` browser; Android
  native UI / in-app console). The host is otherwise a normal user.
- Per-user ACLs are enforced server-side on every list/detail/
  download/delete/resume/activity operation: direct transfers are
  party-only, broadcasts are limited to the sender plus the snapshot
  recipients, and non-parties get `404`. See
  [pairing-and-privacy.md](pairing-and-privacy.md).

### 2.4 Whole-file SHA-256 vs per-chunk tags

Per-chunk GCM tags authenticate each chunk as received. In addition,
the sender announces the file's SHA-256 at `TRANSFER_INIT`, and the
receiver hashes the fully reassembled file on disk and compares
digests before marking the transfer complete. That catches reassembly
errors (missing/reordered chunks, disk corruption) that per-chunk
checks alone would not. It is an integrity check against the digest
the sender announced — if an attacker could substitute both file and
digest, the comparison would still pass, which is why §2.1's limit
matters.

### 2.5 Nonce uniqueness

AES-GCM fails badly if a nonce repeats under the same key. ATP derives
each chunk nonce deterministically as the sender's 4-byte random
session salt followed by the 8-byte big-endian chunk index, under a
session key that is itself single-use. Within a session, indices are
strictly increasing, so nonces do not repeat; across sessions, both
key and salt change.

## 3. Trust assumptions & threat model

1. **Trusted LAN.** The console and `/api/*` are served over plain
   HTTP by both node types (the Android manifest sets
   `usesCleartextTraffic="true"`). Another device on the same network
   can observe pairing tokens and transfer metadata (device names,
   filenames, sizes, sender/recipient relationships) and could replay
   an observed token to impersonate that device until it is revoked.
   File contents on the TCP leg remain encrypted as described above.
   Do not host ATP on public, guest, or otherwise untrusted networks.
2. **Active-attacker limit on the TCP leg.** As in §2.1, the X25519
   exchange is not certificate-authenticated; an active on-path
   attacker is out of scope for the current design.
3. **Endpoint integrity.** The hosting and guest devices themselves
   are assumed uncompromised. Tokens in browser/WebView storage and
   session keys in process memory are only as safe as the device and
   OS protecting them. Anyone with physical access to the host device
   can approve devices and read its vault.
4. **Host as a normal user.** The host cannot read other users'
   transfers through the API, but the host operator controls the
   machine and its disk, so this is an application-level privacy
   boundary, not protection against the host operator.
5. **Storage isolation.** Vault files live in `data/received/`
   (desktop) or app-specific external storage `atp/received/`
   (Android). Path-traversal sanitization keeps file access inside
   the vault; Android reduces incoming filenames to their base name.
   Completed transfers with the same filename share the final vault
   filename (later completion overwrites); in-progress `.part` files
   are transfer-ID-keyed.
6. **Browser token scope.** Tokens are stored per origin; a host IP
   change strands the stored token and requires revoke + re-pair.
   This is an availability/usability limit, not a confidentiality one.

## 4. Future work: pinned TLS for the control plane (not implemented)

Nothing in this section exists in the current build. It is a design
sketch for closing the cleartext-HTTP limitation (§3.1) and binding
pairing to a verified host identity, without requiring a public CA —
which cannot issue certificates for LAN IP addresses anyway.

### Design sketch

1. **Per-host identity key and self-signed certificate.** On first
   run, each host generates a long-term identity keypair and a
   self-signed TLS certificate for its console/API (desktop: stored
   under `data/`; Android: app-private storage / Android Keystore).
   The certificate is stable across restarts and IP changes; rotating
   it is an explicit host action that invalidates existing pins.
2. **QR code carries the fingerprint.** The host QR code encodes the
   console URL **plus** the SHA-256 fingerprint of the certificate
   (for example `https://<host-ip>:8000/#fp=<base64url-fingerprint>`).
   Scanning the QR is the out-of-band trust step, equivalent to
   comparing a fingerprint in person. Manual address entry shows the
   fingerprint on the host screen for comparison before first use
   (trust-on-first-use with a visible fingerprint, not silent TOFU).
3. **Clients pin the fingerprint.** The Android app (connect mode)
   stores the pin per host identity and refuses a mismatched
   certificate. Browser guests are the hard case: a browser will warn
   on a self-signed certificate and offers no pinning API to the page,
   so the browser flow would rely on the user verifying the
   fingerprint in the browser's certificate viewer against the host
   screen/QR, then accepting the exception for that origin. That is
   workable for a home LAN but must be documented honestly as a
   manual step, not presented as seamless.
4. **Pairing token bound to the pinned host.** The guest records the
   host fingerprint alongside its token and only ever sends the token
   over a connection presenting the pinned certificate. The host, in
   turn, can bind the issued token record to its own identity
   generation, so a certificate rotation forces re-pairing rather
   than silently carrying trust over. Optionally, the TCP handshake
   can be authenticated by having the host sign its ephemeral X25519
   public key with the identity key, closing the §2.1 active-attacker
   gap for clients that have pinned the fingerprint.
5. **Migration path.**
   - *Desktop*: serve the console/API over HTTPS with the generated
     certificate (Uvicorn TLS options), keep plain HTTP only as a
     redirect/notice page or behind an explicit opt-in flag during
     transition, and update QR generation, `start.py` banner URLs,
     and the Vite dev proxy.
   - *Android host*: NanoHTTPD supports TLS via an `SSLServerSocketFactory`
     (`makeSecure`), with the keystore generated on-device; the
     bundled console and `/api/*` move to the secure listener, and
     `usesCleartextTraffic` can then be removed (or scoped with a
     network security config) once no cleartext endpoint remains.
   - *Android guest / WebView*: pin via a custom `WebViewClient`
     SSL-error handler that checks the presented certificate against
     the stored fingerprint and fails closed on mismatch — never a
     blanket `proceed()`.
   - *Compatibility*: existing paired devices re-pair once against the
     HTTPS origin (tokens are per-origin anyway); acceptance scripts
     gain a fingerprint/CA-bundle option. The TCP protocol needs no
     change unless the optional handshake signing (step 4) is adopted,
     which would be a versioned `ATP1` extension.

Until something like this ships, the honest statement remains §3.1:
trusted Wi-Fi only.
