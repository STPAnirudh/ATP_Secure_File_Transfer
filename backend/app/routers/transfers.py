import asyncio
import os
import shutil
import uuid
from typing import Optional

from fastapi import (
    APIRouter,
    File,
    Form,
    HTTPException,
    Query,
    Request,
    UploadFile,
)

from backend.app.auth import (
    active_approved_devices,
    bearer_token,
    can_access,
    delete_for_party,
    get_approved_device,
    get_transfer,
    is_sender,
    mark_delivered,
    party_transfer_filter,
    require_identity,
    serialize_transfer,
)
from backend.app.config import DATA_DIR, TCP_PORT
from backend.app.database import ensure_initialized, get_db, log_activity
from backend.app.tcp_engine.client import TcpTransferClient

router = APIRouter(prefix="/transfers", tags=["transfers"])


def _tcp_client_for(identity: dict, request: Request) -> TcpTransferClient:
    """Internal TCP client acting as the authenticated HTTP caller.

    The guest's Bearer token is forwarded to the TCP AUTH_REQ so the
    transfer's sender is the real caller, not the host. The host itself
    uses loopback host-local auth (empty token).
    """
    if identity["is_host"]:
        return TcpTransferClient(
            host="127.0.0.1", port=TCP_PORT,
            device_id=identity["device_id"], token="",
        )
    return TcpTransferClient(
        host="127.0.0.1", port=TCP_PORT,
        device_id=identity["device_id"], token=bearer_token(request) or "",
    )


def _accessible_transfer_or_404(cursor, transfer_id: str, identity: dict):
    transfer = get_transfer(cursor, transfer_id)
    if transfer is None or not can_access(cursor, transfer, identity):
        # 404 (not 403) for non-parties: do not leak existence.
        raise HTTPException(status_code=404, detail="Transfer not found")
    return transfer


@router.get("")
def list_transfers(request: Request, status: Optional[str] = None,
                   device_id: Optional[str] = None):
    """Transfers the caller sent or received (not deleted by them),
    newest first. `device_id` is accepted for compatibility and ignored:
    identity comes from the token / loopback host."""
    identity = require_identity(request)
    ensure_initialized()
    conn = get_db()
    try:
        cursor = conn.cursor()
        fragment, params = party_transfer_filter(identity)
        query = f"SELECT transfers.* FROM transfers WHERE {fragment}"
        if status and status != "all":
            query += " AND transfers.status = ?"
            params.append(status)
        query += " ORDER BY transfers.created_at DESC, transfers.rowid DESC"
        cursor.execute(query, tuple(params))
        rows = cursor.fetchall()
        return [serialize_transfer(cursor, r, identity) for r in rows]
    finally:
        conn.close()


@router.get("/{transfer_id}")
def get_transfer_detail(transfer_id: str, request: Request):
    identity = require_identity(request)
    ensure_initialized()
    conn = get_db()
    try:
        cursor = conn.cursor()
        transfer = _accessible_transfer_or_404(cursor, transfer_id, identity)
        cursor.execute(
            "SELECT * FROM transfer_chunks WHERE transfer_id = ? "
            "ORDER BY chunk_index ASC LIMIT 200",
            (transfer_id,),
        )
        chunks = cursor.fetchall()
        result = serialize_transfer(cursor, transfer, identity)
        result["chunks"] = [dict(c) for c in chunks]
        return result
    finally:
        conn.close()


@router.delete("/{transfer_id}")
def delete_transfer(transfer_id: str, request: Request):
    """Delete the caller's access only; purge when the last party deletes."""
    identity = require_identity(request)
    ensure_initialized()
    conn = get_db()
    try:
        cursor = conn.cursor()
        transfer = _accessible_transfer_or_404(cursor, transfer_id, identity)
        purged = delete_for_party(cursor, transfer, identity)
        conn.commit()
    finally:
        conn.close()

    log_activity(
        transfer_id,
        "TRANSFER_DELETED",
        f"Transfer {transfer_id} removed from {identity['device_name']}'s history"
        + (" and purged" if purged else ""),
        "info",
        actor_device_id=identity["device_id"],
    )
    return {
        "status": "ok",
        "message": f"Transfer {transfer_id} removed from your history",
        "purged": purged,
    }


@router.delete("")
def clear_my_transfers(request: Request):
    """Clear the caller's own transfer history (no global clear)."""
    identity = require_identity(request)
    ensure_initialized()
    conn = get_db()
    try:
        cursor = conn.cursor()
        fragment, params = party_transfer_filter(identity)
        cursor.execute(
            f"SELECT transfers.* FROM transfers WHERE {fragment}", tuple(params)
        )
        rows = cursor.fetchall()
        purged = 0
        for row in rows:
            if delete_for_party(cursor, row, identity):
                purged += 1
        conn.commit()
    finally:
        conn.close()

    log_activity(
        None,
        "TRANSFERS_CLEARED",
        f"{identity['device_name']} cleared their transfer history "
        f"({len(rows)} transfers, {purged} purged)",
        "info",
        actor_device_id=identity["device_id"],
    )
    return {
        "status": "ok",
        "message": "Your transfer history cleared",
        "cleared": len(rows),
        "purged": purged,
    }


@router.post("/send-client")
async def send_file_via_tcp(
    request: Request,
    file: UploadFile = File(...),
    simulate_drop_after_chunks: Optional[int] = Form(None),
    target_device_id: Optional[str] = Form(None),
    broadcast: bool = Form(False),
    sender_device_id: Optional[str] = Form(None),
):
    """Send a file to one approved device, or broadcast to the snapshot of
    currently active approved devices (excluding the sender).

    Sender identity comes from auth; `sender_device_id` is ignored.
    Exactly one of target_device_id / broadcast=true is required.
    """
    identity = require_identity(request)
    ensure_initialized()

    is_broadcast = bool(broadcast) or target_device_id == "broadcast"
    conn = get_db()
    try:
        cursor = conn.cursor()
        if is_broadcast:
            snapshot = active_approved_devices(
                cursor, exclude_device_id=identity["device_id"]
            )
            if not snapshot:
                raise HTTPException(
                    status_code=400,
                    detail="No online recipients for broadcast",
                )
        else:
            if not target_device_id:
                raise HTTPException(
                    status_code=400,
                    detail="Choose a recipient device or broadcast",
                )
            if get_approved_device(cursor, target_device_id) is None:
                raise HTTPException(
                    status_code=400,
                    detail="Recipient is not an approved paired device",
                )
    finally:
        conn.close()

    # Unique staged filename per transfer so concurrent sends of the same
    # filename cannot collide; the original name is what the vault sees.
    transfer_id = str(uuid.uuid4())
    staging_dir = DATA_DIR / "staging"
    staging_dir.mkdir(parents=True, exist_ok=True)
    clean_filename = os.path.basename(file.filename or "uploaded_file.bin")
    staged_path = staging_dir / f"{transfer_id}__{clean_filename}"

    def _save_file():
        with open(staged_path, "wb") as buffer:
            shutil.copyfileobj(file.file, buffer)

    await asyncio.to_thread(_save_file)

    client = _tcp_client_for(identity, request)
    try:
        result = await asyncio.to_thread(
            client.send_file,
            filepath=str(staged_path),
            filename=clean_filename,
            transfer_id=transfer_id,
            simulate_drop_after_chunks=simulate_drop_after_chunks,
            target_device_id=None if is_broadcast else target_device_id,
            broadcast=is_broadcast,
        )
    except HTTPException:
        raise
    except Exception as e:
        raise HTTPException(
            status_code=500, detail=f"TCP Transmission Error: {e}"
        )

    # Attach the authoritative transfer record (recipients snapshot etc.).
    conn = get_db()
    try:
        cursor = conn.cursor()
        transfer = get_transfer(cursor, transfer_id)
        if transfer is not None:
            result["transfer"] = serialize_transfer(cursor, transfer, identity)
            result["recipients"] = result["transfer"]["recipients"]
    finally:
        conn.close()
    return result


def _find_staged_file(transfer) -> Optional[os.PathLike]:
    staging_dir = DATA_DIR / "staging"
    staged = staging_dir / f"{transfer['id']}__{transfer['file_name']}"
    if staged.exists():
        return staged
    legacy = staging_dir / transfer["file_name"]
    if legacy.exists():
        return legacy
    return None


@router.post("/{transfer_id}/resume")
async def resume_transfer(transfer_id: str, request: Request):
    """Resume an interrupted transfer. Sender only."""
    identity = require_identity(request)
    ensure_initialized()
    conn = get_db()
    try:
        cursor = conn.cursor()
        transfer = _accessible_transfer_or_404(cursor, transfer_id, identity)
        if not is_sender(transfer, identity):
            raise HTTPException(
                status_code=403, detail="Only the sender can resume a transfer"
            )
    finally:
        conn.close()

    staged_path = _find_staged_file(transfer)
    if staged_path is None:
        raise HTTPException(
            status_code=400,
            detail=f"Source file {transfer['file_name']} no longer in "
                   "client staging for resume",
        )

    client = _tcp_client_for(identity, request)
    try:
        result = await asyncio.to_thread(
            client.resume_transfer,
            filepath=str(staged_path),
            transfer_id=transfer_id,
        )
        return {"message": "Transfer resumed successfully", "result": result}
    except Exception as e:
        raise HTTPException(status_code=500, detail=f"Resume failed: {e}")


@router.post("/{transfer_id}/retry")
async def retry_transfer(transfer_id: str, request: Request):
    return await resume_transfer(transfer_id, request)


@router.post("/download-tcp")
async def download_file_via_tcp(
    request: Request,
    filename: Optional[str] = Query(None),
    transfer_id: Optional[str] = Query(None),
):
    """TCP-download a vault file the caller is a party to.

    Prefer transfer_id; filename resolves to the latest accessible
    transfer with that name. Marks the caller delivered on success.
    """
    identity = require_identity(request)
    ensure_initialized()
    if not filename and not transfer_id:
        raise HTTPException(
            status_code=400, detail="Provide transfer_id or filename"
        )
    conn = get_db()
    try:
        cursor = conn.cursor()
        if transfer_id:
            transfer = _accessible_transfer_or_404(cursor, transfer_id, identity)
        else:
            fragment, params = party_transfer_filter(identity)
            cursor.execute(
                f"""
                SELECT transfers.* FROM transfers
                WHERE {fragment}
                  AND transfers.file_name = ?
                  AND transfers.status = 'completed'
                ORDER BY transfers.created_at DESC, transfers.rowid DESC
                LIMIT 1
                """,
                tuple(params + [os.path.basename(filename)]),
            )
            transfer = cursor.fetchone()
            if transfer is None:
                raise HTTPException(status_code=404, detail="File not found")
        resolved_id = transfer["id"]
        clean_name = os.path.basename(transfer["file_name"])
    finally:
        conn.close()

    staging_downloads = DATA_DIR / "client_downloads"
    staging_downloads.mkdir(parents=True, exist_ok=True)
    dest_file = staging_downloads / f"{resolved_id}__{clean_name}"

    client = _tcp_client_for(identity, request)
    try:
        result = await asyncio.to_thread(
            client.download_file,
            remote_filename=clean_name,
            output_filepath=str(dest_file),
            transfer_id=resolved_id,
        )
    except Exception as e:
        raise HTTPException(status_code=500, detail=f"TCP Download failed: {e}")

    conn = get_db()
    try:
        cursor = conn.cursor()
        mark_delivered(cursor, resolved_id, identity["device_id"])
        conn.commit()
    finally:
        conn.close()

    return {
        "message": "TCP Download succeeded with verified AEAD and SHA-256",
        "result": result,
        "saved_to": str(dest_file),
        "transfer_id": resolved_id,
    }
