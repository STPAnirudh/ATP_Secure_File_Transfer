import os
from datetime import datetime
from typing import Optional

from fastapi import APIRouter, HTTPException, Request
from fastapi.responses import FileResponse

from backend.app.auth import (
    can_access,
    delete_for_party,
    get_transfer,
    mark_delivered,
    party_transfer_filter,
    require_identity,
    serialize_transfer,
)
from backend.app.config import RECEIVED_DIR
from backend.app.database import ensure_initialized, get_db, log_activity
from backend.app.tcp_engine.crypto import CryptographyEngine

router = APIRouter(prefix="/files", tags=["files"])

# Vault files with no transfer row are host-only and listed with a
# synthetic id of this form so download/delete can address them.
VAULT_ID_PREFIX = "vault:"


def _vault_path(file_name: str):
    clean_name = os.path.basename(file_name)
    target_path = (RECEIVED_DIR / clean_name).resolve()
    if not str(target_path).startswith(str(RECEIVED_DIR.resolve())):
        raise HTTPException(status_code=403, detail="Path traversal access forbidden")
    return clean_name, target_path


def _check_traversal(segment: str):
    if ".." in segment or "/" in segment or "\\" in segment:
        raise HTTPException(status_code=403, detail="Path traversal access forbidden")


def _resolve_transfer(cursor, segment: str, identity: dict):
    """Resolve a path segment to an accessible transfer.

    Accepts a transfer_id (preferred) or, for legacy callers, a filename
    (latest accessible completed transfer with that name). Returns None
    when nothing accessible matches.
    """
    transfer = get_transfer(cursor, segment)
    if transfer is not None:
        return transfer if can_access(cursor, transfer, identity) else None
    fragment, params = party_transfer_filter(identity)
    cursor.execute(
        f"""
        SELECT transfers.* FROM transfers
        WHERE {fragment} AND transfers.file_name = ?
        ORDER BY transfers.created_at DESC, transfers.rowid DESC
        LIMIT 1
        """,
        tuple(params + [os.path.basename(segment)]),
    )
    return cursor.fetchone()


def _orphan_vault_files(cursor):
    """Vault files with no transfer row at all (host-only)."""
    if not RECEIVED_DIR.exists():
        return []
    cursor.execute("SELECT DISTINCT file_name FROM transfers")
    known = {row[0] for row in cursor.fetchall()}
    orphans = []
    for item in RECEIVED_DIR.iterdir():
        if item.is_file() and not item.name.startswith(".") \
                and item.name not in known:
            orphans.append(item)
    return orphans


@router.get("")
def list_received_files(request: Request, device_id: Optional[str] = None):
    """Completed transfers the caller sent or received, newest first.

    `device_id` is accepted for compatibility and ignored; identity comes
    from the token / loopback host. Vault files without a transfer row
    are listed only for the host.
    """
    identity = require_identity(request)
    ensure_initialized()
    conn = get_db()
    try:
        cursor = conn.cursor()
        fragment, params = party_transfer_filter(identity)
        cursor.execute(
            f"""
            SELECT transfers.* FROM transfers
            WHERE {fragment} AND transfers.status = 'completed'
            ORDER BY transfers.created_at DESC, transfers.rowid DESC
            """,
            tuple(params),
        )
        rows = cursor.fetchall()

        files_list = []
        for row in rows:
            clean_name, target_path = _vault_path(row["file_name"])
            if not target_path.is_file():
                continue
            serialized = serialize_transfer(cursor, row, identity)
            files_list.append({
                "name": clean_name,
                "size": target_path.stat().st_size,
                "transfer_id": row["id"],
                "sha256_hash": row["sha256_hash"],
                "sender_device_id": row["sender_device_id"],
                "sender_name": serialized["sender_name"],
                "target_device_id": row["target_device_id"],
                "target_name": serialized["target_name"],
                "is_broadcast": serialized["is_broadcast"],
                "recipients": serialized["recipients"],
                "delivery_status": serialized["delivery_status"],
                "verified": True,
                "received_at": row["updated_at"] or row["created_at"],
            })

        if identity["is_host"]:
            host_name = identity["device_name"]
            for item in _orphan_vault_files(cursor):
                stat = item.stat()
                files_list.append({
                    "name": item.name,
                    "size": stat.st_size,
                    "transfer_id": f"{VAULT_ID_PREFIX}{item.name}",
                    "sha256_hash": CryptographyEngine.compute_sha256_file(str(item)),
                    "sender_device_id": identity["device_id"],
                    "sender_name": host_name,
                    "target_device_id": identity["device_id"],
                    "target_name": host_name,
                    "is_broadcast": False,
                    "recipients": [],
                    "delivery_status": "delivered",
                    "verified": True,
                    "received_at": datetime.fromtimestamp(stat.st_mtime).isoformat(),
                })
            files_list.sort(key=lambda x: x["received_at"] or "", reverse=True)
        return files_list
    finally:
        conn.close()


@router.get("/{segment}/download")
def download_file(segment: str, request: Request):
    """Download by transfer_id (preferred) or legacy filename.

    Party only; marks the caller delivered. Auth travels in the
    Authorization header (fetch + blob), never in the URL.
    """
    identity = require_identity(request)
    _check_traversal(segment)
    ensure_initialized()

    if segment.startswith(VAULT_ID_PREFIX):
        if not identity["is_host"]:
            raise HTTPException(status_code=404, detail="File not found in vault")
        clean_name, target_path = _vault_path(segment[len(VAULT_ID_PREFIX):])
        if not target_path.is_file():
            raise HTTPException(status_code=404, detail="File not found in vault")
        return FileResponse(
            path=str(target_path), filename=clean_name,
            media_type="application/octet-stream",
        )

    conn = get_db()
    try:
        cursor = conn.cursor()
        transfer = _resolve_transfer(cursor, segment, identity)
        if transfer is None:
            # Host may still fetch a vault file that has no transfer row.
            if identity["is_host"]:
                clean_name, target_path = _vault_path(segment)
                if target_path.is_file():
                    return FileResponse(
                        path=str(target_path), filename=clean_name,
                        media_type="application/octet-stream",
                    )
            raise HTTPException(status_code=404, detail="File not found in vault")
        clean_name, target_path = _vault_path(transfer["file_name"])
        if not target_path.is_file():
            raise HTTPException(status_code=404, detail="File not found in vault")
        mark_delivered(cursor, transfer["id"], identity["device_id"])
        conn.commit()
    finally:
        conn.close()

    return FileResponse(
        path=str(target_path), filename=clean_name,
        media_type="application/octet-stream",
    )


@router.delete("/{segment}")
def delete_received_file(segment: str, request: Request):
    """Per-party delete by transfer_id (preferred) or legacy filename.

    Removes the caller's access; the physical file is purged only when
    the last party deletes. Vault files without a transfer row are
    host-only.
    """
    identity = require_identity(request)
    _check_traversal(segment)
    ensure_initialized()

    if segment.startswith(VAULT_ID_PREFIX):
        if not identity["is_host"]:
            raise HTTPException(status_code=404, detail="File not found")
        clean_name, target_path = _vault_path(segment[len(VAULT_ID_PREFIX):])
        if not target_path.is_file():
            raise HTTPException(status_code=404, detail="File not found")
        target_path.unlink()
        log_activity(None, "FILE_DELETED",
                     f"Vault file {clean_name} deleted by host", "info",
                     actor_device_id=identity["device_id"])
        return {"status": "ok", "purged": True,
                "message": f"File {clean_name} deleted"}

    conn = get_db()
    try:
        cursor = conn.cursor()
        transfer = _resolve_transfer(cursor, segment, identity)
        if transfer is None:
            if identity["is_host"]:
                clean_name, target_path = _vault_path(segment)
                if target_path.is_file():
                    target_path.unlink()
                    log_activity(None, "FILE_DELETED",
                                 f"Vault file {clean_name} deleted by host",
                                 "info", actor_device_id=identity["device_id"])
                    return {"status": "ok", "purged": True,
                            "message": f"File {clean_name} deleted"}
            raise HTTPException(status_code=404, detail="File not found")
        transfer_id = transfer["id"]
        file_name = transfer["file_name"]
        purged = delete_for_party(cursor, transfer, identity)
        conn.commit()
    finally:
        conn.close()

    log_activity(
        transfer_id,
        "FILE_DELETED",
        f"File {file_name} removed from {identity['device_name']}'s history"
        + (" and purged" if purged else ""),
        "info",
        actor_device_id=identity["device_id"],
    )
    return {
        "status": "ok",
        "purged": purged,
        "message": f"File {file_name} removed from your history",
    }


@router.delete("")
def clear_my_received_files(request: Request):
    """Clear the caller's own received/sent files (no global clear).

    The host additionally clears vault files that have no transfer row.
    """
    identity = require_identity(request)
    ensure_initialized()
    conn = get_db()
    try:
        cursor = conn.cursor()
        fragment, params = party_transfer_filter(identity)
        cursor.execute(
            f"""
            SELECT transfers.* FROM transfers
            WHERE {fragment} AND transfers.status = 'completed'
            """,
            tuple(params),
        )
        rows = cursor.fetchall()
        purged = 0
        for row in rows:
            if delete_for_party(cursor, row, identity):
                purged += 1
        orphan_count = 0
        if identity["is_host"]:
            for item in _orphan_vault_files(cursor):
                try:
                    item.unlink()
                    orphan_count += 1
                except OSError:
                    pass
        conn.commit()
    finally:
        conn.close()

    log_activity(
        None,
        "VAULT_CLEARED",
        f"{identity['device_name']} cleared their files "
        f"({len(rows)} transfers, {purged} purged, {orphan_count} vault orphans)",
        "info",
        actor_device_id=identity["device_id"],
    )
    return {
        "status": "ok",
        "message": "Your files cleared",
        "cleared": len(rows) + orphan_count,
        "purged": purged + orphan_count,
    }
