from fastapi import APIRouter, Query, Request

from backend.app.auth import require_host_admin, require_identity
from backend.app.database import UNKNOWN_SENDER_IDS, ensure_initialized, get_db

router = APIRouter(prefix="/activity", tags=["activity"])


@router.get("")
def get_activity_logs(request: Request, limit: int = Query(50, ge=1, le=500)):
    """Logs for transfers the caller is a party to, plus their own actions.

    The host admin additionally sees pairing/host events, but not other
    users' transfer logs (no god view).
    """
    identity = require_identity(request)
    ensure_initialized()
    device_id = identity["device_id"]

    # Transfers the caller was ever a party to (even if they later deleted
    # their access, their own history of it stays visible to them).
    party_subquery = """
        SELECT id FROM transfers
        WHERE sender_device_id = ?
           OR id IN (SELECT transfer_id FROM transfer_recipients
                     WHERE recipient_device_id = ?)
    """
    params = [device_id, device_id, device_id]
    condition = f"(actor_device_id = ? OR transfer_id IN ({party_subquery}))"

    if identity["is_host_admin"]:
        placeholders = ",".join("?" for _ in UNKNOWN_SENDER_IDS)
        condition = f"""(
            actor_device_id = ?
            OR event_type LIKE 'PAIRING%'
            OR transfer_id IN (
                {party_subquery}
                OR sender_device_id IS NULL
                OR sender_device_id IN ({placeholders})
            )
        )"""
        params = [device_id, device_id, device_id] + list(UNKNOWN_SENDER_IDS)

    conn = get_db()
    try:
        cursor = conn.cursor()
        cursor.execute(
            f"""
            SELECT * FROM activity_logs
            WHERE {condition}
            ORDER BY id DESC LIMIT ?
            """,
            tuple(params + [limit]),
        )
        rows = cursor.fetchall()
        return [dict(r) for r in rows]
    finally:
        conn.close()


@router.delete("")
def clear_activity_logs(request: Request):
    """Clears all recorded activity logs. Host admin only."""
    require_host_admin(request)
    ensure_initialized()
    conn = get_db()
    try:
        cursor = conn.cursor()
        cursor.execute("DELETE FROM activity_logs")
        conn.commit()
    finally:
        conn.close()
    return {"status": "ok", "message": "Activity logs cleared"}
