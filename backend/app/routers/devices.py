from typing import Optional

from fastapi import APIRouter, HTTPException, Request
from pydantic import BaseModel

from backend.app.auth import require_identity, touch_presence
from backend.app.database import ensure_initialized, get_db, list_active_devices

router = APIRouter(prefix="/devices", tags=["devices"])


class DeviceHeartbeat(BaseModel):
    # device_id is accepted for compatibility but never trusted: identity
    # comes from the Bearer token (or loopback host). Name/type update the
    # caller's own device only.
    device_id: Optional[str] = None
    device_name: Optional[str] = None
    device_type: Optional[str] = None


class DeviceRename(BaseModel):
    device_id: Optional[str] = None
    new_name: str


@router.post("/heartbeat")
def device_heartbeat(data: DeviceHeartbeat, request: Request):
    """Refreshes the caller's own presence (approved devices + host)."""
    identity = require_identity(request)
    ensure_initialized()
    client_ip = request.client.host if request.client else "127.0.0.1"
    conn = get_db()
    try:
        cursor = conn.cursor()
        identity = touch_presence(
            cursor, identity, client_ip=client_ip,
            device_name=data.device_name, device_type=data.device_type,
        )
        conn.commit()
    finally:
        conn.close()
    return {
        "status": "ok",
        "device_id": identity["device_id"],
        "device_name": identity["device_name"],
        "device_type": identity["device_type"],
        "is_host": identity["is_host"],
    }


@router.get("")
def list_devices(request: Request):
    """Active (heartbeat within 60s) approved devices, host included."""
    require_identity(request)
    ensure_initialized()
    conn = get_db()
    try:
        cursor = conn.cursor()
        rows = list_active_devices(cursor)
        conn.commit()
    finally:
        conn.close()
    return [
        {
            "device_id": r["device_id"],
            "device_name": r["device_name"],
            "device_type": r["device_type"],
            "client_ip": r["client_ip"],
            "last_seen": r["last_seen"],
            "is_host": bool(r["is_host"]),
        }
        for r in rows
    ]


@router.post("/rename")
def rename_device(data: DeviceRename, request: Request):
    """Renames the caller's own device only."""
    identity = require_identity(request)
    if data.device_id and data.device_id != identity["device_id"]:
        raise HTTPException(
            status_code=403, detail="You can only rename your own device"
        )
    new_name = (data.new_name or "").strip()
    if not new_name:
        raise HTTPException(status_code=400, detail="Device name cannot be empty")

    ensure_initialized()
    client_ip = request.client.host if request.client else None
    conn = get_db()
    try:
        cursor = conn.cursor()
        touch_presence(cursor, identity, client_ip=client_ip,
                       device_name=new_name)
        conn.commit()
    finally:
        conn.close()
    return {"status": "ok", "device_id": identity["device_id"], "new_name": new_name}
