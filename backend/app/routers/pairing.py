"""Host-approved device pairing (Phase 2).

Flow: guest POSTs /request with a hash of its random request secret, polls
/status with the secret, the host approves, guest POSTs /claim with the
secret and receives a Bearer token exactly once. Only hashes are stored.

Re-pairing rules:
- Approved + claimed: a fresh /request returns "approved" and does NOT
  rotate the token or accept a new secret. A guest that lost its token
  asks the host to revoke it, then re-requests.
- Approved but unclaimed: /request returns "approved_unclaimed" without
  accepting a new secret (prevents claim hijack by device_id alone).
- Denied/revoked: a fresh /request returns the device to "pending".
- Cancel: the guest may withdraw a pending/denied/revoked request via
  POST /cancel with its secret; the row is deleted (see cancel_pairing).
  Approved devices cannot cancel — the host revokes them.
"""
from typing import Optional

from fastapi import APIRouter, HTTPException, Request
from fastapi.responses import JSONResponse
from pydantic import BaseModel

from backend.app.auth import (
    generate_token,
    get_host_row,
    hash_secret,
    require_host_admin,
    resolve_identity,
    verify_secret,
)
from backend.app.database import (
    ACTIVE_DEVICE_WINDOW_SECONDS,
    ensure_initialized,
    get_db,
    log_activity,
)

router = APIRouter(prefix="/pairing", tags=["pairing"])

RESERVED_DEVICE_IDS = {"broadcast", "anonymous", "unknown", "host"}


class PairingRequest(BaseModel):
    device_id: str
    device_name: str
    device_type: Optional[str] = "desktop"
    request_secret_hash: str


class PairingSecret(BaseModel):
    device_id: str
    request_secret: str


def _get_device(cursor, device_id: str):
    cursor.execute("SELECT * FROM paired_devices WHERE device_id = ?", (device_id,))
    return cursor.fetchone()


def _public_status(row) -> dict:
    return {
        "status": row["status"],
        "device_id": row["device_id"],
        "device_name": row["device_name"],
    }


@router.post("/request")
def request_pairing(data: PairingRequest, request: Request):
    ensure_initialized()
    device_id = (data.device_id or "").strip()
    device_name = (data.device_name or "").strip()
    if not device_id or device_id in RESERVED_DEVICE_IDS:
        raise HTTPException(status_code=400, detail="Invalid device_id")
    if not device_name:
        raise HTTPException(status_code=400, detail="Device name cannot be empty")
    secret_hash = (data.request_secret_hash or "").strip().lower()
    if len(secret_hash) < 32:
        raise HTTPException(
            status_code=400,
            detail="request_secret_hash must be the sha256 hex of a random secret",
        )
    client_ip = request.client.host if request.client else None
    device_type = (data.device_type or "desktop").strip() or "desktop"

    conn = get_db()
    try:
        cursor = conn.cursor()
        host = get_host_row(cursor)
        if host is not None and device_id == host["device_id"]:
            raise HTTPException(
                status_code=400, detail="The host device does not pair with itself"
            )
        existing = _get_device(cursor, device_id)

        if existing is not None and existing["status"] in (
            "approved",
            "approved_unclaimed",
        ):
            # Do not accept a new secret or rename: token rotation requires
            # host revoke + fresh request (see module docstring).
            return _public_status(existing)

        if existing is None:
            cursor.execute(
                """
                INSERT INTO paired_devices (
                    device_id, device_name, device_type, request_secret_hash,
                    status, is_host, client_ip, requested_at
                ) VALUES (?, ?, ?, ?, 'pending', 0, ?, CURRENT_TIMESTAMP)
                """,
                (device_id, device_name, device_type, secret_hash, client_ip),
            )
        else:
            # pending refresh, or denied/revoked re-request -> pending again.
            cursor.execute(
                """
                UPDATE paired_devices
                SET device_name = ?, device_type = ?, request_secret_hash = ?,
                    token_hash = NULL, status = 'pending', client_ip = ?,
                    requested_at = CURRENT_TIMESTAMP, approved_at = NULL
                WHERE device_id = ?
                """,
                (device_name, device_type, secret_hash, client_ip, device_id),
            )
            cursor.execute(
                "DELETE FROM connected_devices WHERE device_id = ?", (device_id,)
            )
        conn.commit()
        row = _get_device(cursor, device_id)
    finally:
        conn.close()

    log_activity(
        None,
        "PAIRING_REQUESTED",
        f"Device '{device_name}' ({device_id}) requested pairing",
        "info",
        actor_device_id=device_id,
    )
    return _public_status(row)


def _verified_device(data: PairingSecret):
    ensure_initialized()
    conn = get_db()
    cursor = conn.cursor()
    row = _get_device(cursor, (data.device_id or "").strip())
    if row is None:
        conn.close()
        raise HTTPException(status_code=404, detail="Unknown device")
    if not verify_secret(data.request_secret, row["request_secret_hash"]):
        conn.close()
        raise HTTPException(status_code=403, detail="Invalid request secret")
    return conn, cursor, row


@router.post("/status")
def pairing_status(data: PairingSecret):
    conn, cursor, row = _verified_device(data)
    try:
        return _public_status(row)
    finally:
        conn.close()


@router.post("/claim")
def claim_pairing(data: PairingSecret, request: Request):
    conn, cursor, row = _verified_device(data)
    try:
        if row["status"] == "approved":
            raise HTTPException(
                status_code=409,
                detail="Token already claimed; use the stored token or ask "
                       "the host to revoke and re-pair",
            )
        if row["status"] != "approved_unclaimed":
            raise HTTPException(
                status_code=403,
                detail=f"Device is not approved (status: {row['status']})",
            )
        token = generate_token()
        client_ip = request.client.host if request.client else None
        cursor.execute(
            """
            UPDATE paired_devices
            SET token_hash = ?, status = 'approved',
                approved_at = COALESCE(approved_at, CURRENT_TIMESTAMP),
                client_ip = COALESCE(?, client_ip),
                last_seen = CURRENT_TIMESTAMP
            WHERE device_id = ?
            """,
            (hash_secret(token), client_ip, row["device_id"]),
        )
        conn.commit()
        result = {
            "status": "approved",
            "token": token,
            "device_id": row["device_id"],
            "device_name": row["device_name"],
        }
    finally:
        conn.close()

    log_activity(
        None,
        "PAIRING_CLAIMED",
        f"Device '{result['device_name']}' ({result['device_id']}) claimed its pairing token",
        "info",
        actor_device_id=result["device_id"],
    )
    return result


@router.post("/cancel")
def cancel_pairing(data: PairingSecret):
    """Withdraw this device's own pairing request.

    Contract (frontend/Android call exactly this):
      POST /api/pairing/cancel  {"device_id": ..., "request_secret": ...}
      200 {"status": "cancelled", "device_id": ...}  pending/denied/revoked
      403 invalid request secret
      404 unknown device (including an already-cancelled one)
      409 approved / approved_unclaimed — the host has already decided;
          ask the host to revoke instead of cancelling.

    The row is DELETED rather than marked status='cancelled': no client
    knows a 'cancelled' status, the host device list (GET /devices)
    returns every row, and a later fresh /request then takes the plain
    insert path back to 'pending' with a new secret. Deletion also
    kills the request secret immediately (further /status or /claim
    calls 404), so a withdrawn request can never be claimed.
    """
    conn, cursor, row = _verified_device(data)
    try:
        if row["is_host"] or row["status"] in ("approved", "approved_unclaimed"):
            raise HTTPException(
                status_code=409,
                detail="Device is already approved; ask the host to revoke "
                       "it instead of cancelling",
            )
        device_id, device_name = row["device_id"], row["device_name"]
        cursor.execute(
            "DELETE FROM paired_devices WHERE device_id = ?", (device_id,)
        )
        cursor.execute(
            "DELETE FROM connected_devices WHERE device_id = ?", (device_id,)
        )
        conn.commit()
    finally:
        conn.close()

    log_activity(
        None,
        "PAIRING_CANCELLED",
        f"Device '{device_name}' ({device_id}) cancelled its pairing request",
        "info",
        actor_device_id=device_id,
    )
    return {"status": "cancelled", "device_id": device_id}


@router.get("/me")
def pairing_me(request: Request):
    identity = resolve_identity(request)
    if identity is None:
        return JSONResponse(
            status_code=401,
            content={
                "detail": "Pairing required: this device is not approved by the host yet",
                "pairing_status": None,
            },
        )
    return identity


@router.get("/devices")
def list_pairing_devices(request: Request):
    require_host_admin(request)
    ensure_initialized()
    conn = get_db()
    try:
        cursor = conn.cursor()
        cursor.execute(
            """
            SELECT *,
                   CASE WHEN status = 'approved'
                         AND last_seen >= datetime('now', ?)
                        THEN 1 ELSE 0 END AS active
            FROM paired_devices
            ORDER BY (status = 'pending') DESC, requested_at DESC, last_seen DESC
            """,
            (f"-{ACTIVE_DEVICE_WINDOW_SECONDS} seconds",),
        )
        rows = cursor.fetchall()
    finally:
        conn.close()
    return [
        {
            "device_id": r["device_id"],
            "device_name": r["device_name"],
            "device_type": r["device_type"],
            "status": r["status"],
            "is_host": bool(r["is_host"]),
            "client_ip": r["client_ip"],
            "requested_at": r["requested_at"],
            "approved_at": r["approved_at"],
            "last_seen": r["last_seen"],
            "active": bool(r["active"]),
        }
        for r in rows
    ]


def _host_action(request: Request, device_id: str, action: str):
    identity = require_host_admin(request)
    ensure_initialized()
    conn = get_db()
    try:
        cursor = conn.cursor()
        row = _get_device(cursor, device_id)
        if row is None:
            raise HTTPException(status_code=404, detail="Unknown device")
        if row["is_host"]:
            raise HTTPException(
                status_code=400, detail="The host device cannot be denied or revoked"
            )
        if action == "approve":
            if row["status"] == "approved":
                new_status = "approved"
            else:
                new_status = "approved_unclaimed"
                cursor.execute(
                    """
                    UPDATE paired_devices
                    SET status = 'approved_unclaimed',
                        approved_at = CURRENT_TIMESTAMP
                    WHERE device_id = ?
                    """,
                    (device_id,),
                )
        elif action in ("deny", "revoke"):
            new_status = "denied" if action == "deny" else "revoked"
            cursor.execute(
                """
                UPDATE paired_devices
                SET status = ?, token_hash = NULL
                WHERE device_id = ?
                """,
                (new_status, device_id),
            )
            cursor.execute(
                "DELETE FROM connected_devices WHERE device_id = ?", (device_id,)
            )
        else:  # pragma: no cover - routes only pass known actions
            raise HTTPException(status_code=400, detail="Unknown action")
        conn.commit()
        device_name = row["device_name"]
    finally:
        conn.close()

    log_activity(
        None,
        f"PAIRING_{action.upper()}D" if action != "deny" else "PAIRING_DENIED",
        f"Host {action}d device '{device_name}' ({device_id}); status is now {new_status}",
        "info",
        actor_device_id=identity["device_id"],
    )
    return {"status": "ok", "device_id": device_id, "device_status": new_status}


@router.post("/devices/{device_id}/approve")
def approve_device(device_id: str, request: Request):
    return _host_action(request, device_id, "approve")


@router.post("/devices/{device_id}/deny")
def deny_device(device_id: str, request: Request):
    return _host_action(request, device_id, "deny")


@router.post("/devices/{device_id}/revoke")
def revoke_device(device_id: str, request: Request):
    return _host_action(request, device_id, "revoke")
