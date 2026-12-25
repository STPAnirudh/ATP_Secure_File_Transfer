from fastapi import APIRouter, Request

from backend.app.auth import require_identity
from backend.app.config import (
    AUTH_TAG_LENGTH,
    CIPHER_ALGORITHM,
    KEY_EXCHANGE_ALGO,
    NONCE_LENGTH,
)
from backend.app.database import ensure_initialized, get_db

router = APIRouter(prefix="/security", tags=["security"])


@router.get("/status")
def get_security_status(request: Request):
    """Security posture for any paired device; audit log is host-only."""
    identity = require_identity(request)
    ensure_initialized()
    conn = get_db()
    try:
        cursor = conn.cursor()
        cursor.execute("SELECT COUNT(*) FROM transfer_chunks")
        total_chunks = cursor.fetchone()[0]

        cursor.execute(
            "SELECT COUNT(DISTINCT session_key_fingerprint) FROM transfers "
            "WHERE session_key_fingerprint IS NOT NULL"
        )
        active_keys = cursor.fetchone()[0]

        audit_rows = []
        if identity["is_host_admin"]:
            cursor.execute(
                "SELECT * FROM security_audit ORDER BY id DESC LIMIT 50"
            )
            audit_rows = [dict(r) for r in cursor.fetchall()]
    finally:
        conn.close()

    return {
        "cipher_suite": CIPHER_ALGORITHM,
        "key_exchange": KEY_EXCHANGE_ALGO,
        "nonce_length_bytes": NONCE_LENGTH,
        "tag_length_bytes": AUTH_TAG_LENGTH,
        "sha256_integrity_enforced": True,
        "resumable_verification_enforced": True,
        "active_sessions_count": active_keys,
        "total_authenticated_chunks": total_chunks,
        "audit_logs": audit_rows,
    }
