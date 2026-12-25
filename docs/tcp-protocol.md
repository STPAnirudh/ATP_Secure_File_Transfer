# Agnos Transfer Protocol (ATP) — Wire Specification

## 1. Framing overview

TCP is an unstructured stream of bytes; a single `recv()` call is never
assured to return a full application message or stop at a message
boundary.

The **Agnos Transfer Protocol (ATP v1)** defines an explicit
length-prefixed framing format that precedes every message over the TCP
socket. It is implemented twice, byte-for-byte compatibly: in Python
(`backend/app/tcp_engine/`) for the desktop node and in Kotlin
(`android/app/src/main/java/com/atp/transfer/protocol/AtpProtocol.kt`,
with `crypto/AtpCrypto.kt`) for the Android node. Either implementation
can act as client or server for the other on TCP port 9000, and both
enforce the same authentication and privacy rules
([pairing-and-privacy.md](pairing-and-privacy.md)).

### 9-byte framing header

```text
 0                   1                   2                   3
 0 1 2 3 4 5 6 7 8 9 0 1 2 3 4 5 6 7 8 9 0 1 2 3 4 5 6 7 8 9 0 1
+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+
|                       Magic: "ATP1"                           |
+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+
|   MsgType (1B)|              Body Length (4B, BE)             |
+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+
| ... Body Payload (Body Length bytes) ...                      |
+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+
```

| Field | Size | Type | Description |
|---|---|---|---|
| `Magic` | 4 bytes | ASCII | Constant bytes `b"ATP1"` identifying protocol version 1. |
| `MsgType` | 1 byte | uint8 | Message type identifier (`0x01` to `0x10`). |
| `Body Length` | 4 bytes | uint32 (big-endian) | Exact byte length of the variable payload immediately following the header. |

## 2. Message types

| ID | Name | Direction | Payload content |
|---|---|---|---|
| `0x01` | `HANDSHAKE_INIT` | Client → Server | Client ephemeral X25519 public key (32B) + client salt (4B). |
| `0x02` | `HANDSHAKE_RESP` | Server → Client | Server ephemeral X25519 public key (32B) + server salt (4B). |
| `0x03` | `AUTH_REQ` | Client → Server | Pairing authentication: `{device_id, token}` (JSON). Mandatory; see §3. |
| `0x04` | `AUTH_RESP` | Server → Client | Authentication result and device identity (JSON). |
| `0x05` | `TRANSFER_INIT` | Client → Server | File metadata: transfer ID, filename, size, chunks, SHA-256; optional `target_device_id` (direct) or `broadcast: true` (JSON). With neither, the file is addressed to the host device. |
| `0x06` | `TRANSFER_ACK` | Server → Client | Acknowledgment and verified starting resume byte offset (JSON). |
| `0x07` | `CHUNK_DATA` | Either (sender → receiver) | Binary chunk frame (60B header + AES-GCM ciphertext). |
| `0x08` | `CHUNK_ACK` | Receiver → Sender | Acknowledged chunk index (uint32) + confirmed byte offset (uint64). |
| `0x09` | `RESUME_REQ` | Client → Server | Transfer ID and client-claimed offset (JSON). Sender-only. |
| `0x0A` | `RESUME_RESP` | Server → Client | Server-validated resume offset and status (JSON). |
| `0x0B` | `COMPLETE` | Client ↔ Server | Final transmission notification & SHA-256 digest match confirmation. |
| `0x0C` | `ERROR` | Either | Error code and rejection reason (JSON). |
| `0x0D` | `PING` | Either | Keep-alive probe. |
| `0x0E` | `PONG` | Either | Keep-alive response. |
| `0x0F` | `DOWNLOAD_INIT` | Client → Server | Request a vault file the caller is a party to, with the client's existing byte offset for resumable download (JSON). |
| `0x10` | `DOWNLOAD_ACK` | Server → Client | Download metadata: transfer ID, filename, size, chunks, SHA-256 (JSON); the server then streams `CHUNK_DATA` frames and a final `COMPLETE`, and marks that recipient delivered. |

## 3. Authentication (`AUTH_REQ`)

The X25519 handshake establishes an encrypted session; it does **not**
authenticate anyone. Immediately after the handshake, the client must
send `AUTH_REQ` with `{device_id, token}`, where `token` is the Bearer
token claimed during host-approval pairing
([pairing-and-privacy.md](pairing-and-privacy.md)). The server checks
the token against the stored SHA-256 hash for that device:

- Valid token for an approved device → `AUTH_RESP` success; the
  session identity is that device, and all transfer/download/resume
  operations are ACL-checked against it.
- Missing, unknown, revoked, or mismatched credentials → authentication
  failure (`ERROR` / failed `AUTH_RESP`) and no transfer operations.
  Legacy username/password authentication is rejected on both desktop
  and Android hosts.
- The host's own internal client connects over loopback and
  authenticates as the host device; loopback host identity is not
  accepted from LAN addresses.

Addressing and privacy on the wire:

- `TRANSFER_INIT` with `target_device_id` is a direct transfer to that
  approved device (it may be offline; delivery stays pending).
- `TRANSFER_INIT` with `broadcast: true` snapshots recipients from
  the approved devices online at initiation, creating one delivery
  record per recipient. Later joiners get no access.
- Resume (`RESUME_REQ`) is accepted only from the original sender.
- Download (`DOWNLOAD_INIT`) is accepted only from a party to the
  transfer (sender or a snapshot/direct recipient) and marks that
  recipient's delivery record delivered.

## 4. Binary chunk packet layout (`CHUNK_DATA`)

Inside the framed body of message type `0x07`, the chunk carries a
60-byte fixed header followed by the raw AES-256-GCM ciphertext:

```text
Struct format: "!16sIQ12s16sI"
Total header: 60 bytes
```

```text
 0                   1                   2                   3
 0 1 2 3 4 5 6 7 8 9 0 1 2 3 4 5 6 7 8 9 0 1 2 3 4 5 6 7 8 9 0 1
+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+
|                                                               |
+                                                               +
|                   Transfer ID (16 bytes UUID)                 |
+                                                               +
|                                                               |
+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+
|                      Chunk Index (4 bytes, BE)                |
+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+
|                      Byte Offset (8 bytes, BE)                |
|                                                               |
+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+
|                      AES-GCM Nonce (12 bytes)                 |
|                                                               |
+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+
|                  Authentication Tag (16 bytes)                |
|                                                               |
+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+
|                   Ciphertext Length (4 bytes, BE)             |
+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+
| ... Ciphertext Payload (Ciphertext Length bytes) ...          |
+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+
```

Chunk plaintext is 64 KB by default (the Android host's `chunk_size`
setting can change what it requests). The nonce is the sender's 4-byte
session salt followed by the 8-byte big-endian chunk index; the tag is
verified before any plaintext is written to disk. See
[security.md](security.md) for the cryptographic construction and its
limits (in particular: the handshake is not certificate-authenticated,
and the HTTP control plane is plain HTTP).

## 5. State machine & resumption flow

```mermaid
sequenceDiagram
    participant C as Client
    participant S as Server
    participant DB as SQLite DB

    Note over C,S: 1. Ephemeral key exchange (encryption, not authentication)
    C->>S: HANDSHAKE_INIT (client X25519 pubkey + salt)
    S->>C: HANDSHAKE_RESP (server X25519 pubkey + salt)
    Note over C,S: Both derive the AES-256 session key (HKDF-SHA256)

    Note over C,S: 2. Pairing-token authentication (mandatory)
    C->>S: AUTH_REQ {device_id, token}
    S->>DB: Check token hash + approved status
    S->>C: AUTH_RESP (identity) or ERROR

    Note over C,S: 3. Transfer initiation / resume negotiation
    C->>S: TRANSFER_INIT (metadata, target or broadcast) or RESUME_REQ
    S->>DB: ACL check; snapshot broadcast recipients; verify checkpoints + .part length
    S->>C: TRANSFER_ACK / RESUME_RESP (verified offset)

    Note over C,S: 4. Encrypted chunk transmission
    loop For each remaining chunk
        C->>C: Encrypt chunk (AES-256-GCM, unique nonce)
        C->>S: CHUNK_DATA (index, offset, nonce, tag, ciphertext)
        S->>S: Verify GCM tag before disk write
        S->>DB: Record chunk checkpoint
        S->>C: CHUNK_ACK (index, acked offset)
    end

    Note over C,S: 5. Final reassembly & digest verification
    C->>S: COMPLETE
    S->>S: Compute SHA-256 of assembled file
    alt Digest matches announced SHA-256
        S->>DB: Mark transfer completed; deliveries pending until download
        S->>C: COMPLETE (success)
    else Digest mismatch
        S->>DB: Mark transfer failed; audit log
        S->>C: ERROR ("SHA-256 integrity mismatch")
    end
```
