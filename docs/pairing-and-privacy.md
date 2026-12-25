# Pairing & Per-User Privacy

ATP can be hosted by a PC or by the Android phone, with the same pairing
and privacy rules in both modes (introduced in Phase 2, December 2026;
pairing cancel added in Phase 3). The hosting device is a normal user:
it sees only its own transfers, plus host-admin actions (approving
devices, server settings, security audit log). There is no god view of
other users' files.

## Pairing

1. A new device opens the console and requests access with its
   persistent device ID and display name. It generates a random
   pairing secret locally and sends only its SHA-256 hash
   (`POST /api/pairing/request`).
2. The host approves or denies the request:
   - **Phone host:** Host tab in the Android app (a notification is
     posted for new requests), or the in-app console's Settings page.
   - **PC host:** the web console opened on the PC itself
     (`http://localhost:8000`, Settings page). Browsers on other
     devices are guests and cannot approve.
3. On approval the guest claims a host-issued token
   (`atp_…`, 32 random bytes) in a one-time claim
   (`POST /api/pairing/claim`, proving possession of the pairing
   secret). Only the token's SHA-256 hash is stored on the host. The
   guest stores the token locally (browser localStorage / WebView
   storage) and sends it as `Authorization: Bearer <token>` — never in
   a URL.
4. Reconnecting with a valid token skips approval. The host can revoke
   a paired device at any time; its token stops working immediately
   and it must request pairing again. A lost token likewise requires
   revoke + re-pair (tokens are never re-issued or rotated silently).

Loopback is the host-admin channel: the Android native UI / in-app
console and a browser on the hosting PC itself (`localhost`) act as the
host user. Any other browser — including one on the host PC opened via
its LAN IP — is a guest requiring approval.

### Cancelling a request

A guest that no longer wants to pair can withdraw its own request
instead of leaving it pending on the host:

```text
POST /api/pairing/cancel
{ "device_id": "...", "request_secret": "..." }
```

- `200 {"status": "cancelled", ...}` — the request was pending, denied,
  or revoked; its row is deleted from the host (not merely marked), so
  the device disappears from the host's list and may request again
  later as a fresh device.
- `403` — the `request_secret` does not match the one hashed at request
  time (only the device that made the request can cancel it).
- `404` — unknown device, including one that was already cancelled.
- `409` — the device is already approved (or approved but not yet
  claimed). Approved devices cannot cancel themselves; the host revokes
  them instead.

This works identically on the desktop backend and the Android host, and
is exposed in the web console's pairing screen and in the Android app's
guest UI while a request is pending.

### Token-per-origin caveat (browsers)

A browser stores the token per origin (scheme + host IP + port). If the
host's LAN IP changes, the console at the new address has no stored
token and will ask to pair again; revoke the stale entry on the host
and re-pair. This is a known limitation, not a pairing failure.

## Presence

Presence is unified across PC and phone hosting: a device is **active**
if its last heartbeat is within 60 seconds, and the host device itself
counts in its own active list (the Android host shows its own device
name and self-presence; the PC host does the same). The active-device
count and the device list use the same rule on both hosts, so the two
never disagree. Transfer and activity lists are newest-first.

## Who can see what

- Every transfer records sender ID + name snapshot and one delivery
  record per recipient (ID + name snapshot, `pending` until that
  recipient downloads, then `delivered`).
- **Direct** is the default: one selected approved recipient (may be
  offline; delivery stays pending). Only sender and recipient can
  list, inspect, download, or delete it.
- **Broadcast** is explicit opt-in. Recipients are snapshotted from
  the approved devices online at the moment the broadcast transfer is
  initiated on the TCP leg. The sender and those snapshot recipients
  keep it in history; devices that join later (or come online moments
  later) get no access.
- The server derives identity from the token (or loopback host) and
  enforces these rules on every API — list, detail, download, delete,
  resume, activity — on both the desktop backend and the Android
  HTTP server. Non-parties get `404`.
- Activity logs are filtered to your own transfers/actions; security
  audit logs and server-settings changes are host-admin only.

## Deleting

Deleting a file/transfer removes **your** access and history entry.
The physical file and transfer record are purged only when the sender
and every recipient have deleted it. "Clear" buttons clear only your
own history. There is no clear-everything for regular users.

## Legacy files

Pre-pairing transfers are migrated in place:

- Direct transfers gain a recipient record for their recorded target.
- Broadcast transfers gain **no invented recipients**: only the
  recorded sender keeps access. If the sender is unknown/anonymous,
  the host stands in as sender. Nothing is deleted and nothing is
  exposed to everyone.
- Vault files with no transfer record are host-only.
- Previously seen devices are **not** auto-approved; they pair like
  any new device.

## TCP authentication

`AUTH_REQ` carries `{device_id, token}` and is mandatory after the
X25519 handshake (the handshake alone is not authentication). The
host's internal loopback client authenticates as the host device.
Legacy username/password authentication is rejected on both host
types. `TRANSFER_INIT` may carry `target_device_id` or
`broadcast: true`; with neither, the file is addressed to the host
device. Resume is sender-only; download is party-only and marks that
recipient delivered. See [tcp-protocol.md](tcp-protocol.md).

## Transport caveat

Pairing controls *who* the host serves, but the console/API transport
is plain HTTP on the LAN, so tokens and metadata are observable by
other devices on that network. Use trusted Wi-Fi. The threat model and
a future pinned-TLS design are in [security.md](security.md).
