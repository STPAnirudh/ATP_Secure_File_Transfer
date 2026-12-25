"""Phase 2 identity, pairing tokens and transfer ACLs.

Identity model (see PHASE2_CONTRACT.md):
- Loopback requests with no/invalid token act as the host device
  (is_host_admin=True). The person sitting at the host machine is the admin.
- A valid Bearer token acts as that paired device, even from loopback
  (so a guest token is never silently upgraded to host).
- The server never trusts client-supplied device_id/sender_device_id
  for ACL decisions; identity comes only from the token / loopback.

ACL model:
- A transfer is accessible to its sender and to devices with a
  transfer_recipients row (direct target, or the broadcast snapshot taken
  at send time), until that party deletes it from their own history.
- Legacy transfers with an unknown/anonymous sender are "orphans":
  recipients keep access and the host stands in for the missing sender.
  Legacy broadcasts have no recipient rows, so they stay with the sender
  (or the host when the sender is unknown) instead of becoming public.
- Deleting is per-party; the physical file and rows are purged only when
  the sender (or host, for orphans) and every recipient have deleted.
"""
import hashlib
import os
import secrets
import sqlite3
from typing import Optional

from fastapi import HTTPException, Request

from backend.app.config import RECEIVED_DIR, UPLOADS_DIR
from backend.app.database import (
    ACTIVE_DEVICE_WINDOW_SECONDS,
    UNKNOWN_SENDER_IDS,
    ensure_initialized,
    get_db,
)

# "testclient" is Starlette TestClient's synthetic peer host; real socket
# peers are always IP addresses, so this can never match a LAN client.
LOOPBACK_HOSTS = {"127.0.0.1", "::1", "::ffff:127.0.0.1", "localhost", "testclient"}


def is_loopback(host: Optional[str]) -> bool:
    if not host:
        return False
    host = host.strip().lower()
    return host in LOOPBACK_HOSTS or host.startswith("127.")


def hash_secret(secret: str) -> str:
    """sha256 hex of a pairing token / request secret (only hashes stored)."""
    return hashlib.sha256((secret or "").encode("utf-8")).hexdigest()


def generate_token() -> str:
    return "atp_" + secrets.token_urlsafe(32)


def verify_secret(secret: str, stored_hash: Optional[str]) -> bool:
    if not secret or not stored_hash:
        return False
    return secrets.compare_digest(hash_secret(secret), stored_hash.strip().lower())


def identity_from_row(row, is_host_admin: Optional[bool] = None) -> dict:
    is_host = bool(row["is_host"])
    return {
        "device_id": row["device_id"],
        "device_name": row["device_name"],
        "device_type": row["device_type"] or "desktop",
        "is_host": is_host,
        "is_host_admin": is_host if is_host_admin is None else is_host_admin,
        "status": row["status"],
    }


def get_host_row(cursor):
    cursor.execute("SELECT * FROM paired_devices WHERE is_host = 1 LIMIT 1")
    return cursor.fetchone()


def host_identity(cursor) -> Optional[dict]:
    host = get_host_row(cursor)
    if host is None:
        return None
    return identity_from_row(host, is_host_admin=True)


def bearer_token(request: Request) -> Optional[str]:
    header = request.headers.get("authorization") or ""
    if header.lower().startswith("bearer "):
        token = header[7:].strip()
        return token or None
    return None


def identity_for_token(cursor, token: Optional[str]) -> Optional[dict]:
    if not token:
        return None
    cursor.execute(
        "SELECT * FROM paired_devices WHERE token_hash = ? AND status = 'approved'",
        (hash_secret(token),),
    )
    row = cursor.fetchone()
    if row is None:
        return None
    return identity_from_row(row)


def resolve_identity(request: Request) -> Optional[dict]:
    """Identity for an HTTP request, or None when unauthenticated."""
    ensure_initialized()
    conn = get_db()
    try:
        cursor = conn.cursor()
        token = bearer_token(request)
        if token:
            identity = identity_for_token(cursor, token)
            if identity is not None:
                return identity
            # Invalid/revoked token: fall through to loopback host rule.
        client_host = request.client.host if request.client else None
        if is_loopback(client_host):
            return host_identity(cursor)
        return None
    finally:
        conn.close()


def require_identity(request: Request) -> dict:
    identity = resolve_identity(request)
    if identity is None:
        raise HTTPException(
            status_code=401,
            detail="Pairing required: this device is not approved by the host yet",
        )
    return identity


def require_host_admin(request: Request) -> dict:
    identity = require_identity(request)
    if not identity["is_host_admin"]:
        raise HTTPException(status_code=403, detail="Host admin only")
    return identity


def touch_presence(cursor, identity: dict, client_ip: Optional[str] = None,
                   device_name: Optional[str] = None,
                   device_type: Optional[str] = None) -> dict:
    """Refresh last_seen (and optionally own name/type) in both tables."""
    name = (device_name or "").strip() or identity["device_name"]
    dtype = (device_type or "").strip() or identity["device_type"]
    cursor.execute(
        """
        UPDATE paired_devices
        SET device_name = ?, device_type = ?,
            client_ip = COALESCE(?, client_ip),
            last_seen = CURRENT_TIMESTAMP
        WHERE device_id = ?
        """,
        (name, dtype, client_ip, identity["device_id"]),
    )
    cursor.execute(
        """
        INSERT INTO connected_devices (device_id, device_name, device_type, client_ip, last_seen)
        VALUES (?, ?, ?, ?, CURRENT_TIMESTAMP)
        ON CONFLICT(device_id) DO UPDATE SET
            device_name = excluded.device_name,
            device_type = excluded.device_type,
            client_ip = excluded.client_ip,
            last_seen = CURRENT_TIMESTAMP
        """,
        (identity["device_id"], name, dtype, client_ip or "127.0.0.1"),
    )
    identity = dict(identity)
    identity["device_name"] = name
    identity["device_type"] = dtype
    return identity


def heartbeat_host() -> None:
    """Presence heartbeat for the host identity (lifespan background task)."""
    ensure_initialized()
    conn = get_db()
    try:
        cursor = conn.cursor()
        identity = host_identity(cursor)
        if identity is not None:
            touch_presence(cursor, identity, client_ip="127.0.0.1")
            conn.commit()
    finally:
        conn.close()


def active_approved_devices(cursor, exclude_device_id: Optional[str] = None):
    """Approved devices (host included) seen within the active window."""
    query = """
        SELECT * FROM paired_devices
        WHERE status = 'approved'
          AND last_seen >= datetime('now', ?)
    """
    params = [f"-{ACTIVE_DEVICE_WINDOW_SECONDS} seconds"]
    if exclude_device_id:
        query += " AND device_id != ?"
        params.append(exclude_device_id)
    query += " ORDER BY last_seen DESC"
    cursor.execute(query, tuple(params))
    return cursor.fetchall()


def get_approved_device(cursor, device_id: Optional[str]):
    if not device_id:
        return None
    cursor.execute(
        "SELECT * FROM paired_devices WHERE device_id = ? AND status = 'approved'",
        (device_id,),
    )
    return cursor.fetchone()


# ---------------------------------------------------------------------------
# Transfer ACLs
# ---------------------------------------------------------------------------

def is_orphan_transfer(transfer) -> bool:
    return transfer["sender_device_id"] in UNKNOWN_SENDER_IDS \
        or transfer["sender_device_id"] is None


def get_transfer(cursor, transfer_id: str):
    cursor.execute("SELECT * FROM transfers WHERE id = ?", (transfer_id,))
    return cursor.fetchone()


def recipients_of(cursor, transfer_id: str):
    cursor.execute(
        """
        SELECT recipient_device_id AS device_id, recipient_name AS device_name,
               status, delivered_at, deleted_at
        FROM transfer_recipients
        WHERE transfer_id = ?
        ORDER BY created_at ASC, recipient_device_id ASC
        """,
        (transfer_id,),
    )
    return cursor.fetchall()


def _recipient_row(cursor, transfer_id: str, device_id: str):
    cursor.execute(
        """
        SELECT * FROM transfer_recipients
        WHERE transfer_id = ? AND recipient_device_id = ?
        """,
        (transfer_id, device_id),
    )
    return cursor.fetchone()


def is_sender(transfer, identity: dict) -> bool:
    if transfer["sender_device_id"] == identity["device_id"]:
        return True
    # Host stands in for an unknown legacy sender.
    return identity["is_host"] and is_orphan_transfer(transfer)


def can_access(cursor, transfer, identity: dict) -> bool:
    """True when identity may see/download this transfer right now."""
    device_id = identity["device_id"]
    if transfer["sender_device_id"] == device_id \
            and not transfer["sender_deleted_at"]:
        return True
    if identity["is_host"] and is_orphan_transfer(transfer) \
            and not transfer["sender_deleted_at"]:
        return True
    recipient = _recipient_row(cursor, transfer["id"], device_id)
    return recipient is not None and not recipient["deleted_at"]


def was_party(cursor, transfer, identity: dict) -> bool:
    """Party regardless of per-party deletion (for activity visibility)."""
    device_id = identity["device_id"]
    if transfer["sender_device_id"] == device_id:
        return True
    if identity["is_host"] and is_orphan_transfer(transfer):
        return True
    return _recipient_row(cursor, transfer["id"], device_id) is not None


def party_transfer_filter(identity: dict):
    """SQL fragment + params selecting transfers the identity can access.

    Assumes the transfers table is aliased/available as `transfers`.
    """
    device_id = identity["device_id"]
    fragment = """
        (
            (transfers.sender_device_id = ? AND transfers.sender_deleted_at IS NULL)
            OR EXISTS (
                SELECT 1 FROM transfer_recipients r
                WHERE r.transfer_id = transfers.id
                  AND r.recipient_device_id = ?
                  AND r.deleted_at IS NULL
            )
    """
    params = [device_id, device_id]
    if identity["is_host"]:
        placeholders = ",".join("?" for _ in UNKNOWN_SENDER_IDS)
        fragment += f"""
            OR (transfers.sender_deleted_at IS NULL
                AND (transfers.sender_device_id IS NULL
                     OR transfers.sender_device_id IN ({placeholders})))
        """
        params.extend(UNKNOWN_SENDER_IDS)
    fragment += ")"
    return fragment, params


def delivery_status_for(cursor, transfer, identity: dict,
                        recipients=None) -> str:
    """Recipient: own status. Sender: aggregate over recipients."""
    if recipients is None:
        recipients = recipients_of(cursor, transfer["id"])
    for recipient in recipients:
        if recipient["device_id"] == identity["device_id"] \
                and transfer["sender_device_id"] != identity["device_id"]:
            return recipient["status"]
    if not recipients:
        return "pending"
    statuses = [r["status"] for r in recipients]
    if all(s == "delivered" for s in statuses):
        return "delivered"
    if any(s == "delivered" for s in statuses):
        return "partial"
    if all(s == "failed" for s in statuses):
        return "failed"
    return "pending"


def serialize_transfer(cursor, transfer, identity: dict) -> dict:
    result = dict(transfer)
    recipients = recipients_of(cursor, transfer["id"])
    result["is_broadcast"] = bool(transfer["is_broadcast"]) \
        or transfer["target_device_id"] == "broadcast"
    if not result.get("sender_name"):
        result["sender_name"] = "Unknown sender" if is_orphan_transfer(transfer) \
            else transfer["sender_device_id"]
    if not result.get("target_name"):
        result["target_name"] = "Broadcast" if result["is_broadcast"] \
            else transfer["target_device_id"]
    result["recipients"] = [
        {
            "device_id": r["device_id"],
            "device_name": r["device_name"] or r["device_id"],
            "status": r["status"],
            "delivered_at": r["delivered_at"],
        }
        for r in recipients
    ]
    result["delivery_status"] = delivery_status_for(
        cursor, transfer, identity, recipients
    )
    return result


def create_recipient_rows(cursor, transfer_id: str, recipients) -> None:
    """recipients: iterable of (device_id, device_name). Idempotent."""
    for device_id, device_name in recipients:
        cursor.execute(
            """
            INSERT OR IGNORE INTO transfer_recipients (
                transfer_id, recipient_device_id, recipient_name, status
            ) VALUES (?, ?, ?, 'pending')
            """,
            (transfer_id, device_id, device_name or device_id),
        )


def mark_delivered(cursor, transfer_id: str, device_id: str) -> None:
    cursor.execute(
        """
        UPDATE transfer_recipients
        SET status = 'delivered',
            delivered_at = COALESCE(delivered_at, CURRENT_TIMESTAMP)
        WHERE transfer_id = ? AND recipient_device_id = ?
          AND deleted_at IS NULL
        """,
        (transfer_id, device_id),
    )


def _maybe_delete_physical(cursor, file_name: str, transfer_id: str) -> None:
    """Delete vault/partial files unless another transfer still uses them."""
    cursor.execute(
        "SELECT COUNT(*) FROM transfers WHERE file_name = ? AND id != ?",
        (file_name, transfer_id),
    )
    if cursor.fetchone()[0] == 0:
        final_path = RECEIVED_DIR / os.path.basename(file_name)
        try:
            if final_path.is_file():
                final_path.unlink()
        except OSError:
            pass
    part_path = UPLOADS_DIR / f"{transfer_id}.part"
    try:
        if part_path.is_file():
            part_path.unlink()
    except OSError:
        pass


def delete_for_party(cursor, transfer, identity: dict) -> bool:
    """Delete the caller's access; purge when the last party deletes.

    Returns True when the transfer row + physical file were purged.
    Caller must have checked can_access first. Does not commit.
    """
    transfer_id = transfer["id"]
    device_id = identity["device_id"]

    if is_sender(transfer, identity):
        cursor.execute(
            "UPDATE transfers SET sender_deleted_at = CURRENT_TIMESTAMP WHERE id = ?",
            (transfer_id,),
        )
    cursor.execute(
        """
        UPDATE transfer_recipients SET deleted_at = CURRENT_TIMESTAMP
        WHERE transfer_id = ? AND recipient_device_id = ?
        """,
        (transfer_id, device_id),
    )

    cursor.execute(
        "SELECT sender_deleted_at FROM transfers WHERE id = ?", (transfer_id,)
    )
    row = cursor.fetchone()
    sender_deleted = bool(row and row[0])
    cursor.execute(
        """
        SELECT COUNT(*) FROM transfer_recipients
        WHERE transfer_id = ? AND deleted_at IS NULL
        """,
        (transfer_id,),
    )
    remaining_recipients = cursor.fetchone()[0]

    if sender_deleted and remaining_recipients == 0:
        file_name = transfer["file_name"]
        cursor.execute("DELETE FROM transfer_chunks WHERE transfer_id = ?",
                       (transfer_id,))
        cursor.execute("DELETE FROM transfer_recipients WHERE transfer_id = ?",
                       (transfer_id,))
        cursor.execute("DELETE FROM transfers WHERE id = ?", (transfer_id,))
        _maybe_delete_physical(cursor, file_name, transfer_id)
        return True
    return False


def resolve_tcp_identity(cursor, client_host: Optional[str],
                         device_id: Optional[str],
                         token: Optional[str]) -> Optional[dict]:
    """TCP AUTH_REQ identity: loopback host-local, or a valid pairing token.

    Legacy username/password payloads never reach here as a match: they
    carry no device_id/token and are rejected by the caller.
    """
    ensure_initialized()
    if token:
        identity = identity_for_token(cursor, token)
        if identity is None:
            return None
        if device_id and device_id != identity["device_id"]:
            return None
        return identity
    if is_loopback(client_host):
        host = get_host_row(cursor)
        if host is not None and device_id in (None, "", "host", host["device_id"]):
            return identity_from_row(host, is_host_admin=True)
    return None
