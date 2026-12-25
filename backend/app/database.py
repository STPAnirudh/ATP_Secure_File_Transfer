import sqlite3
import hashlib
import uuid
from backend.app.config import DB_PATH, ADMIN_USERNAME, ADMIN_PASSWORD, HOST_DEVICE_NAME

def get_db():
    conn = sqlite3.connect(DB_PATH, timeout=30.0, check_same_thread=False)
    conn.row_factory = sqlite3.Row
    conn.execute("PRAGMA journal_mode=WAL;")
    conn.execute("PRAGMA synchronous=NORMAL;")
    conn.execute("PRAGMA busy_timeout=30000;")
    return conn

# Single active-device definition, shared by the device list, the health
# endpoint, broadcast recipient snapshots (and mirrored by the Android
# host): an approved paired device (host included) is active if its last
# heartbeat is within 60 seconds. Presence lives on paired_devices.last_seen;
# the legacy connected_devices table is kept in sync for compatibility and
# pruned once rows are over 2 minutes old. Existing connected_devices rows
# are NOT auto-approved: only paired_devices status='approved' counts.
# last_seen is written with SQLite CURRENT_TIMESTAMP (UTC) and compared
# with datetime('now') (UTC).
ACTIVE_DEVICE_WINDOW_SECONDS = 60
DEVICE_PRUNE_AFTER_SECONDS = 120

# Sender ids that carry no real identity (pre-Phase-2 rows). Transfers with
# such a sender are "orphans": accessible to their recipients and to the
# host only, never to everyone.
UNKNOWN_SENDER_IDS = ("anonymous", "unknown", "")

def prune_expired_devices(cursor):
    cursor.execute(
        "DELETE FROM connected_devices WHERE last_seen < datetime('now', ?)",
        (f"-{DEVICE_PRUNE_AFTER_SECONDS} seconds",),
    )

def count_active_devices(cursor) -> int:
    prune_expired_devices(cursor)
    cursor.execute(
        """
        SELECT COUNT(*) FROM paired_devices
        WHERE status = 'approved'
          AND last_seen >= datetime('now', ?)
        """,
        (f"-{ACTIVE_DEVICE_WINDOW_SECONDS} seconds",),
    )
    return cursor.fetchone()[0]

def list_active_devices(cursor):
    prune_expired_devices(cursor)
    cursor.execute(
        """
        SELECT device_id, device_name, device_type, client_ip, last_seen, is_host
        FROM paired_devices
        WHERE status = 'approved'
          AND last_seen >= datetime('now', ?)
        ORDER BY last_seen DESC
        """,
        (f"-{ACTIVE_DEVICE_WINDOW_SECONDS} seconds",),
    )
    return cursor.fetchall()

def hash_password(password: str) -> str:
    salt = "atp_salt_2026_"
    return hashlib.sha256((salt + password).encode()).hexdigest()

def _add_column_if_missing(cursor, table, column, ddl):
    cursor.execute(f"PRAGMA table_info({table})")
    columns = [col[1] for col in cursor.fetchall()]
    if column not in columns:
        cursor.execute(f"ALTER TABLE {table} ADD COLUMN {ddl}")

def _known_device_name(cursor, device_id):
    """Display name for a device id from paired/connected tables, else None."""
    if not device_id:
        return None
    cursor.execute(
        "SELECT device_name FROM paired_devices WHERE device_id = ?", (device_id,)
    )
    row = cursor.fetchone()
    if row and row[0]:
        return row[0]
    cursor.execute(
        "SELECT device_name FROM connected_devices WHERE device_id = ?", (device_id,)
    )
    row = cursor.fetchone()
    if row and row[0]:
        return row[0]
    return None

def _seed_host_device(cursor):
    """Ensure exactly one host row exists in paired_devices.

    The host id (host_<uuid>) is generated once and persisted; the name
    starts as HOST_DEVICE_NAME and afterwards whatever rename persisted.
    Also refreshes the host presence row so the host counts as active
    (the lifespan presence task keeps it fresh while the server runs).
    Returns the host row.
    """
    cursor.execute("SELECT * FROM paired_devices WHERE is_host = 1 LIMIT 1")
    host = cursor.fetchone()
    if host is None:
        host_id = f"host_{uuid.uuid4()}"
        cursor.execute(
            """
            INSERT INTO paired_devices (
                device_id, device_name, device_type, status, is_host,
                client_ip, requested_at, approved_at, last_seen
            ) VALUES (?, ?, 'desktop', 'approved', 1, '127.0.0.1',
                      CURRENT_TIMESTAMP, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP)
            """,
            (host_id, HOST_DEVICE_NAME),
        )
        cursor.execute(
            "SELECT * FROM paired_devices WHERE device_id = ?", (host_id,)
        )
        host = cursor.fetchone()
    else:
        if not host["device_name"]:
            cursor.execute(
                "UPDATE paired_devices SET device_name = ? WHERE device_id = ?",
                (HOST_DEVICE_NAME, host["device_id"]),
            )
        cursor.execute(
            """
            UPDATE paired_devices
            SET status = 'approved', last_seen = CURRENT_TIMESTAMP
            WHERE device_id = ?
            """,
            (host["device_id"],),
        )
        cursor.execute(
            "SELECT * FROM paired_devices WHERE device_id = ?", (host["device_id"],)
        )
        host = cursor.fetchone()

    cursor.execute(
        """
        INSERT INTO connected_devices (device_id, device_name, device_type, client_ip, last_seen)
        VALUES (?, ?, ?, '127.0.0.1', CURRENT_TIMESTAMP)
        ON CONFLICT(device_id) DO UPDATE SET
            device_name = excluded.device_name,
            device_type = excluded.device_type,
            last_seen = CURRENT_TIMESTAMP
        """,
        (host["device_id"], host["device_name"], host["device_type"] or "desktop"),
    )
    return host

def _backfill_legacy_transfers(cursor, host):
    """Phase 2 legacy migration (idempotent).

    - Direct transfers get a recipient row (delivered if completed, else
      pending; name from paired/connected devices, else the id itself).
    - Broadcast transfers get NO invented recipients: only the sender
      (when a real id) keeps access; unknown/anonymous senders make the
      transfer host-only (see auth.is_orphan_transfer).
    - sender_name/target_name/is_broadcast snapshots are filled once
      (only where still NULL, so later renames never rewrite history).
    """
    cursor.execute(
        """
        SELECT id, status, direction, sender_device_id, target_device_id,
               sender_name, target_name, is_broadcast
        FROM transfers
        """
    )
    for row in cursor.fetchall():
        transfer_id = row["id"]
        sender_id = row["sender_device_id"]
        target_id = row["target_device_id"]
        is_broadcast = 1 if target_id == "broadcast" else 0

        if row["sender_name"] is None or row["target_name"] is None \
                or not row["is_broadcast"]:
            if sender_id in UNKNOWN_SENDER_IDS or sender_id is None:
                sender_name = "Unknown sender"
            elif host is not None and sender_id == host["device_id"]:
                sender_name = host["device_name"]
            else:
                sender_name = _known_device_name(cursor, sender_id) or sender_id
            if is_broadcast:
                target_name = "Broadcast"
            elif host is not None and target_id == host["device_id"]:
                target_name = host["device_name"]
            else:
                target_name = _known_device_name(cursor, target_id) or target_id
            cursor.execute(
                """
                UPDATE transfers
                SET sender_name = COALESCE(sender_name, ?),
                    target_name = COALESCE(target_name, ?),
                    is_broadcast = CASE WHEN ? = 1 THEN 1 ELSE is_broadcast END
                WHERE id = ?
                """,
                (sender_name, target_name, is_broadcast, transfer_id),
            )

        # Direct recipient row. INSERT OR IGNORE keeps this idempotent and
        # never resurrects a recipient who deleted their access (their row
        # remains with deleted_at set). Broadcast/anonymous targets and
        # legacy download rows get no recipient.
        if (
            not is_broadcast
            and target_id
            and target_id not in UNKNOWN_SENDER_IDS
            and row["direction"] != "download"
        ):
            if host is not None and target_id == host["device_id"]:
                recipient_name = host["device_name"]
            else:
                recipient_name = _known_device_name(cursor, target_id) or target_id
            recipient_status = "delivered" if row["status"] == "completed" else "pending"
            cursor.execute(
                """
                INSERT OR IGNORE INTO transfer_recipients (
                    transfer_id, recipient_device_id, recipient_name, status,
                    delivered_at
                ) VALUES (?, ?, ?, ?,
                          CASE WHEN ? = 'delivered' THEN CURRENT_TIMESTAMP END)
                """,
                (transfer_id, target_id, recipient_name, recipient_status,
                 recipient_status),
            )

_initialized_for = None

def init_db():
    global _initialized_for
    conn = get_db()
    cursor = conn.cursor()

    # 1. Users table (legacy username/password accounts; TCP AUTH_REQ no
    # longer accepts them in Phase 2, kept for schema compatibility)
    cursor.execute("""
    CREATE TABLE IF NOT EXISTS users (
        id INTEGER PRIMARY KEY AUTOINCREMENT,
        username TEXT UNIQUE NOT NULL,
        password_hash TEXT NOT NULL,
        role TEXT NOT NULL DEFAULT 'user',
        created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP
    )
    """)

    # 2. Transfers table
    cursor.execute("""
    CREATE TABLE IF NOT EXISTS transfers (
        id TEXT PRIMARY KEY,
        file_name TEXT NOT NULL,
        file_size INTEGER NOT NULL,
        total_chunks INTEGER NOT NULL,
        transferred_bytes INTEGER NOT NULL DEFAULT 0,
        completed_chunks INTEGER NOT NULL DEFAULT 0,
        sha256_hash TEXT NOT NULL,
        status TEXT NOT NULL DEFAULT 'pending',
        direction TEXT NOT NULL DEFAULT 'upload',
        client_ip TEXT,
        session_key_fingerprint TEXT,
        error_message TEXT,
        target_device_id TEXT DEFAULT 'broadcast',
        sender_device_id TEXT DEFAULT 'anonymous',
        sender_name TEXT,
        target_name TEXT,
        is_broadcast INTEGER NOT NULL DEFAULT 0,
        sender_deleted_at TIMESTAMP,
        created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
        updated_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP
    )
    """)

    # Ensure columns exist in existing database files
    _add_column_if_missing(cursor, "transfers", "target_device_id",
                           "target_device_id TEXT DEFAULT 'broadcast'")
    _add_column_if_missing(cursor, "transfers", "sender_device_id",
                           "sender_device_id TEXT DEFAULT 'anonymous'")
    _add_column_if_missing(cursor, "transfers", "sender_name", "sender_name TEXT")
    _add_column_if_missing(cursor, "transfers", "target_name", "target_name TEXT")
    _add_column_if_missing(cursor, "transfers", "is_broadcast",
                           "is_broadcast INTEGER NOT NULL DEFAULT 0")
    _add_column_if_missing(cursor, "transfers", "sender_deleted_at",
                           "sender_deleted_at TIMESTAMP")

    # 3. Transfer Checkpoints / Chunks table
    cursor.execute("""
    CREATE TABLE IF NOT EXISTS transfer_chunks (
        transfer_id TEXT NOT NULL,
        chunk_index INTEGER NOT NULL,
        byte_offset INTEGER NOT NULL,
        chunk_size INTEGER NOT NULL,
        sha256_chunk TEXT,
        status TEXT NOT NULL DEFAULT 'confirmed',
        created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
        PRIMARY KEY (transfer_id, chunk_index),
        FOREIGN KEY (transfer_id) REFERENCES transfers (id) ON DELETE CASCADE
    )
    """)

    # 4. Activity Logs table
    cursor.execute("""
    CREATE TABLE IF NOT EXISTS activity_logs (
        id INTEGER PRIMARY KEY AUTOINCREMENT,
        transfer_id TEXT,
        event_type TEXT NOT NULL,
        details TEXT NOT NULL,
        severity TEXT NOT NULL DEFAULT 'info',
        actor_device_id TEXT,
        timestamp TIMESTAMP DEFAULT CURRENT_TIMESTAMP
    )
    """)
    _add_column_if_missing(cursor, "activity_logs", "actor_device_id",
                           "actor_device_id TEXT")

    # 5. Security Audit table
    cursor.execute("""
    CREATE TABLE IF NOT EXISTS security_audit (
        id INTEGER PRIMARY KEY AUTOINCREMENT,
        event TEXT NOT NULL,
        client_id TEXT,
        cipher_suite TEXT NOT NULL,
        key_exchange TEXT NOT NULL,
        status TEXT NOT NULL,
        details TEXT NOT NULL,
        timestamp TIMESTAMP DEFAULT CURRENT_TIMESTAMP
    )
    """)

    # 6. Connected Devices table (legacy presence mirror; not an approval)
    cursor.execute("""
    CREATE TABLE IF NOT EXISTS connected_devices (
        device_id TEXT PRIMARY KEY,
        device_name TEXT NOT NULL,
        device_type TEXT NOT NULL DEFAULT 'desktop',
        client_ip TEXT NOT NULL,
        last_seen TIMESTAMP DEFAULT CURRENT_TIMESTAMP
    )
    """)

    # 7. Paired Devices (Phase 2): host-approved identities + token hashes.
    # status: pending | approved_unclaimed | approved | denied | revoked
    cursor.execute("""
    CREATE TABLE IF NOT EXISTS paired_devices (
        device_id TEXT PRIMARY KEY,
        device_name TEXT NOT NULL,
        device_type TEXT NOT NULL DEFAULT 'desktop',
        token_hash TEXT,
        request_secret_hash TEXT,
        status TEXT NOT NULL DEFAULT 'pending',
        is_host INTEGER NOT NULL DEFAULT 0,
        client_ip TEXT,
        requested_at TIMESTAMP,
        approved_at TIMESTAMP,
        last_seen TIMESTAMP
    )
    """)

    # 8. Transfer Recipients (Phase 2): per-recipient delivery + delete state.
    # Broadcasts snapshot the active approved devices at send time here;
    # late joiners get no row and therefore no access.
    cursor.execute("""
    CREATE TABLE IF NOT EXISTS transfer_recipients (
        transfer_id TEXT NOT NULL,
        recipient_device_id TEXT NOT NULL,
        recipient_name TEXT,
        status TEXT NOT NULL DEFAULT 'pending',
        delivered_at TIMESTAMP,
        deleted_at TIMESTAMP,
        created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
        PRIMARY KEY (transfer_id, recipient_device_id)
    )
    """)

    # Indices for performance and concurrency
    cursor.execute("CREATE INDEX IF NOT EXISTS idx_chunks_tid ON transfer_chunks(transfer_id, chunk_index)")
    cursor.execute("CREATE INDEX IF NOT EXISTS idx_transfers_status ON transfers(status)")
    cursor.execute("CREATE INDEX IF NOT EXISTS idx_transfers_updated ON transfers(updated_at)")
    cursor.execute("CREATE INDEX IF NOT EXISTS idx_transfers_target ON transfers(target_device_id)")
    cursor.execute("CREATE INDEX IF NOT EXISTS idx_transfers_sender ON transfers(sender_device_id)")
    cursor.execute("CREATE INDEX IF NOT EXISTS idx_devices_seen ON connected_devices(last_seen)")
    cursor.execute("CREATE INDEX IF NOT EXISTS idx_paired_token ON paired_devices(token_hash)")
    cursor.execute("CREATE INDEX IF NOT EXISTS idx_paired_status ON paired_devices(status)")
    cursor.execute("CREATE INDEX IF NOT EXISTS idx_recipients_device ON transfer_recipients(recipient_device_id)")
    cursor.execute("CREATE INDEX IF NOT EXISTS idx_activity_actor ON activity_logs(actor_device_id)")

    # Insert default admin user if not exists
    cursor.execute("SELECT id FROM users WHERE username = ?", (ADMIN_USERNAME,))
    if not cursor.fetchone():
        cursor.execute(
            "INSERT INTO users (username, password_hash, role) VALUES (?, ?, ?)",
            (ADMIN_USERNAME, hash_password(ADMIN_PASSWORD), "admin")
        )

    host = _seed_host_device(cursor)
    _backfill_legacy_transfers(cursor, host)

    conn.commit()
    conn.close()
    _initialized_for = str(DB_PATH)

def ensure_initialized():
    """init_db() once per DB path (guards routes hit before lifespan)."""
    if _initialized_for != str(DB_PATH):
        init_db()

def log_activity(transfer_id: str | None, event_type: str, details: str,
                 severity: str = "info", actor_device_id: str | None = None):
    conn = get_db()
    cursor = conn.cursor()
    try:
        cursor.execute(
            "INSERT INTO activity_logs (transfer_id, event_type, details, severity, actor_device_id) VALUES (?, ?, ?, ?, ?)",
            (transfer_id, event_type, details, severity, actor_device_id)
        )
    except sqlite3.OperationalError:
        # Pre-migration database file (init_db not run yet).
        cursor.execute(
            "INSERT INTO activity_logs (transfer_id, event_type, details, severity) VALUES (?, ?, ?, ?)",
            (transfer_id, event_type, details, severity)
        )
    conn.commit()
    conn.close()

def log_security(event: str, client_id: str | None, status: str, details: str, cipher_suite: str = "AES-256-GCM", key_exchange: str = "X25519-HKDF"):
    conn = get_db()
    cursor = conn.cursor()
    cursor.execute(
        "INSERT INTO security_audit (event, client_id, cipher_suite, key_exchange, status, details) VALUES (?, ?, ?, ?, ?, ?)",
        (event, client_id, cipher_suite, key_exchange, status, details)
    )
    conn.commit()
    conn.close()
