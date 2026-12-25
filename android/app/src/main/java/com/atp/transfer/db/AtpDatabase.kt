package com.atp.transfer.db

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import com.atp.transfer.auth.PairingLogic
import com.atp.transfer.identity.DeviceIdentity
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * SQLite store for transfers, presence, pairing and ACLs.
 *
 * Phase 2 model (mirrors the desktop backend exactly):
 * - Every participant is a row in `paired_devices`. The hosting phone
 *   is the `is_host = 1` row, seeded from [DeviceIdentity]; everyone
 *   else must be approved by the host and claim a bearer token (only
 *   its SHA-256 hash is stored).
 * - A transfer belongs to its sender plus the recipient snapshot in
 *   `transfer_recipients` (one row for a direct send, the active
 *   approved devices at send time for a broadcast). Nobody else —
 *   including the host — can list, download or delete it.
 * - Deleting is per-party: it removes the transfer from the caller's
 *   history only. The row and physical file are purged once every
 *   party has deleted it.
 */
class AtpDatabase(context: Context) :
    SQLiteOpenHelper(context, DATABASE_NAME, null, DATABASE_VERSION) {

    companion object {
        private const val DATABASE_NAME = "atp_transfers.db"
        private const val DATABASE_VERSION = 2

        // Single active-device definition, matching the desktop backend:
        // a device is active if its last heartbeat is within 60 seconds,
        // and presence rows are pruned once they are over 2 minutes old.
        const val ACTIVE_DEVICE_WINDOW_SECONDS = 60L
        const val DEVICE_PRUNE_AFTER_SECONDS = 120L
    }

    private val appContext: Context = context.applicationContext
    private val isoFormat = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.US)

    data class PairedDevice(
        val deviceId: String,
        val deviceName: String,
        val deviceType: String,
        val status: String,
        val isHost: Boolean,
        val clientIp: String?,
        val requestedAt: String?,
        val approvedAt: String?,
        val lastSeen: String?,
        val active: Boolean
    )

    data class RecipientSnapshot(val deviceId: String, val deviceName: String)

    /** Outcome of a per-party delete; [fileName] is set when purged. */
    data class DeleteResult(val found: Boolean, val purged: Boolean, val fileName: String?)

    data class ClaimResult(
        val outcome: String, // claimed | already_claimed | not_approved | bad_secret | not_found
        val status: String?,
        val token: String?,
        val deviceName: String?
    )

    data class PairingStatusResult(
        val outcome: String, // ok | bad_secret | not_found
        val status: String?
    )

    data class CancelPairingResult(
        // cancelled | bad_secret | not_found | already_paired | is_host
        val outcome: String,
        val status: String?,
        val deviceName: String?
    )

    // ------------------------------------------------------------------
    // Schema creation / migration
    // ------------------------------------------------------------------

    override fun onCreate(db: SQLiteDatabase) {
        createBaseTables(db)
        migrateToPhase2(db)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        // Idempotent: safe to run over any older (or partially migrated) DB.
        createBaseTables(db)
        migrateToPhase2(db)
    }

    private fun createBaseTables(db: SQLiteDatabase) {
        db.execSQL(
            """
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
                created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
                updated_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP
            )
            """.trimIndent()
        )

        db.execSQL(
            """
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
            """.trimIndent()
        )

        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS activity_logs (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                transfer_id TEXT,
                event_type TEXT NOT NULL,
                details TEXT NOT NULL,
                severity TEXT NOT NULL DEFAULT 'info',
                timestamp TIMESTAMP DEFAULT CURRENT_TIMESTAMP
            )
            """.trimIndent()
        )

        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS security_audit (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                event TEXT NOT NULL,
                client_ip TEXT NOT NULL,
                action TEXT NOT NULL,
                details TEXT,
                timestamp TIMESTAMP DEFAULT CURRENT_TIMESTAMP
            )
            """.trimIndent()
        )

        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS connected_devices (
                device_id TEXT PRIMARY KEY,
                device_name TEXT NOT NULL,
                device_type TEXT DEFAULT 'mobile',
                client_ip TEXT NOT NULL,
                last_seen TIMESTAMP DEFAULT CURRENT_TIMESTAMP
            )
            """.trimIndent()
        )
    }

    private fun columnExists(db: SQLiteDatabase, table: String, column: String): Boolean {
        db.rawQuery("PRAGMA table_info($table)", null).use { cursor ->
            val nameIndex = cursor.getColumnIndex("name")
            while (cursor.moveToNext()) {
                if (cursor.getString(nameIndex) == column) return true
            }
        }
        return false
    }

    private fun addColumnIfMissing(db: SQLiteDatabase, table: String, column: String, type: String) {
        if (!columnExists(db, table, column)) {
            db.execSQL("ALTER TABLE $table ADD COLUMN $column $type")
        }
    }

    /**
     * Phase 2 schema + legacy backfill. Idempotent so it can run from
     * both onCreate (fresh install) and onUpgrade (Phase 1 database).
     *
     * Legacy rules: a direct target becomes a recipient row; a legacy
     * broadcast gets NO invented recipients (it stays with its sender,
     * or with the host when the sender is unknown/anonymous); existing
     * connected devices are NOT auto-approved.
     */
    private fun migrateToPhase2(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS paired_devices (
                device_id TEXT PRIMARY KEY,
                device_name TEXT NOT NULL,
                device_type TEXT DEFAULT 'mobile',
                token_hash TEXT,
                request_secret_hash TEXT,
                status TEXT NOT NULL DEFAULT 'pending',
                is_host INTEGER NOT NULL DEFAULT 0,
                client_ip TEXT,
                requested_at TIMESTAMP,
                approved_at TIMESTAMP,
                last_seen TIMESTAMP
            )
            """.trimIndent()
        )
        db.execSQL(
            """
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
            """.trimIndent()
        )
        addColumnIfMissing(db, "transfers", "sender_name", "TEXT")
        addColumnIfMissing(db, "transfers", "target_name", "TEXT")
        addColumnIfMissing(db, "transfers", "is_broadcast", "INTEGER NOT NULL DEFAULT 0")
        addColumnIfMissing(db, "transfers", "sender_deleted_at", "TIMESTAMP")
        addColumnIfMissing(db, "activity_logs", "actor_device_id", "TEXT")

        val hostId = DeviceIdentity.getDeviceId(appContext)
        val hostName = DeviceIdentity.getDeviceName(appContext)
        ensureHostRow(db, hostId, hostName)
        backfillLegacyTransfers(db, hostId, hostName)
    }

    private fun ensureHostRow(db: SQLiteDatabase, hostId: String, hostName: String) {
        // Exactly one host row, and it is this phone.
        db.execSQL(
            "UPDATE paired_devices SET is_host = 0 WHERE is_host = 1 AND device_id != ?",
            arrayOf(hostId)
        )
        val now = isoFormat.format(Date())
        val existing = db.rawQuery(
            "SELECT device_id FROM paired_devices WHERE device_id = ?",
            arrayOf(hostId)
        ).use { it.moveToFirst() }
        if (existing) {
            val cv = ContentValues().apply {
                put("device_name", hostName)
                put("device_type", "mobile")
                put("status", PairingLogic.STATUS_APPROVED)
                put("is_host", 1)
            }
            db.update("paired_devices", cv, "device_id = ?", arrayOf(hostId))
        } else {
            val cv = ContentValues().apply {
                put("device_id", hostId)
                put("device_name", hostName)
                put("device_type", "mobile")
                put("status", PairingLogic.STATUS_APPROVED)
                put("is_host", 1)
                put("requested_at", now)
                put("approved_at", now)
            }
            db.insert("paired_devices", null, cv)
        }
    }

    private fun knownDeviceName(db: SQLiteDatabase, deviceId: String): String? {
        db.rawQuery(
            "SELECT device_name FROM paired_devices WHERE device_id = ?",
            arrayOf(deviceId)
        ).use { if (it.moveToFirst()) return it.getString(0) }
        db.rawQuery(
            "SELECT device_name FROM connected_devices WHERE device_id = ?",
            arrayOf(deviceId)
        ).use { if (it.moveToFirst()) return it.getString(0) }
        return null
    }

    private fun backfillLegacyTransfers(db: SQLiteDatabase, hostId: String, hostName: String) {
        data class LegacyRow(
            val id: String,
            val status: String,
            val senderId: String?,
            val targetId: String?,
            val senderName: String?,
            val targetName: String?,
            val isBroadcast: Int,
            val createdAt: String?
        )

        val rows = mutableListOf<LegacyRow>()
        db.rawQuery(
            "SELECT id, status, sender_device_id, target_device_id, sender_name, " +
                "target_name, is_broadcast, created_at FROM transfers",
            null
        ).use { c ->
            while (c.moveToNext()) {
                rows.add(
                    LegacyRow(
                        id = c.getString(0),
                        status = c.getString(1) ?: "",
                        senderId = c.getString(2),
                        targetId = c.getString(3),
                        senderName = c.getString(4),
                        targetName = c.getString(5),
                        isBroadcast = c.getInt(6),
                        createdAt = c.getString(7)
                    )
                )
            }
        }

        for (row in rows) {
            val broadcast = row.targetId.isNullOrBlank() || row.targetId == "broadcast"
            val senderKnown = !row.senderId.isNullOrBlank() &&
                row.senderId != "anonymous" && row.senderId != "unknown"

            // Unknown/anonymous legacy sender: the file stays with the
            // host rather than being exposed to everyone.
            val effectiveSenderId = if (senderKnown) row.senderId!! else hostId
            val effectiveSenderName = row.senderName
                ?: if (senderKnown) {
                    knownDeviceName(db, effectiveSenderId) ?: "Unknown sender"
                } else {
                    hostName
                }
            val effectiveTargetName = row.targetName ?: if (broadcast) {
                "Broadcast"
            } else {
                knownDeviceName(db, row.targetId!!) ?: row.targetId
            }

            val cv = ContentValues().apply {
                put("sender_device_id", effectiveSenderId)
                put("sender_name", effectiveSenderName)
                put("target_name", effectiveTargetName)
                put("is_broadcast", if (broadcast) 1 else 0)
                if (broadcast) put("target_device_id", "broadcast")
            }
            db.update("transfers", cv, "id = ?", arrayOf(row.id))

            if (!broadcast) {
                // Direct legacy send: reconstruct the single recipient.
                val recipient = ContentValues().apply {
                    put("transfer_id", row.id)
                    put("recipient_device_id", row.targetId)
                    put("recipient_name", effectiveTargetName)
                    put(
                        "status",
                        if (row.status == "completed") {
                            PairingLogic.RECIPIENT_DELIVERED
                        } else {
                            PairingLogic.RECIPIENT_PENDING
                        }
                    )
                    if (row.status == "completed") put("delivered_at", row.createdAt)
                    put("created_at", row.createdAt ?: isoFormat.format(Date()))
                }
                db.insertWithOnConflict(
                    "transfer_recipients", null, recipient,
                    SQLiteDatabase.CONFLICT_IGNORE
                )
            }
            // Legacy broadcast: no invented recipients. Access stays
            // with the (effective) sender only.
        }
    }

    // ------------------------------------------------------------------
    // Host identity / pairing
    // ------------------------------------------------------------------

    /**
     * Seed/refresh the host row from [DeviceIdentity]. Called when
     * hosting starts and after a rename so the paired-devices list,
     * presence and transfer name snapshots agree with the phone's name.
     */
    @Synchronized
    fun syncHostIdentity(): PairedDevice {
        val db = writableDatabase
        ensureHostRow(
            db,
            DeviceIdentity.getDeviceId(appContext),
            DeviceIdentity.getDeviceName(appContext)
        )
        return getHostDevice()
    }

    @Synchronized
    fun getHostDevice(): PairedDevice {
        val hostId = DeviceIdentity.getDeviceId(appContext)
        getPairedDevice(hostId)?.let { if (it.isHost) return it }
        // Row missing or demoted (should not happen after migration):
        // reseed rather than failing every authenticated request.
        ensureHostRow(
            writableDatabase, hostId,
            DeviceIdentity.getDeviceName(appContext)
        )
        return getPairedDevice(hostId)
            ?: PairedDevice(
                hostId, DeviceIdentity.getDeviceName(appContext), "mobile",
                PairingLogic.STATUS_APPROVED, true, null, null, null, null, false
            )
    }

    @Synchronized
    fun getPairedDevice(deviceId: String): PairedDevice? {
        readableDatabase.rawQuery(
            "SELECT device_id, device_name, device_type, status, is_host, client_ip, " +
                "requested_at, approved_at, last_seen FROM paired_devices WHERE device_id = ?",
            arrayOf(deviceId)
        ).use { cursor ->
            return if (cursor.moveToFirst()) cursor.toPairedDevice() else null
        }
    }

    private fun Cursor.toPairedDevice(): PairedDevice {
        val lastSeen = getString(8)
        return PairedDevice(
            deviceId = getString(0),
            deviceName = getString(1) ?: "Unknown Device",
            deviceType = getString(2) ?: "mobile",
            status = getString(3) ?: PairingLogic.STATUS_PENDING,
            isHost = getInt(4) == 1,
            clientIp = getString(5),
            requestedAt = getString(6),
            approvedAt = getString(7),
            lastSeen = lastSeen,
            active = lastSeen != null && lastSeen >= presenceCutoff(ACTIVE_DEVICE_WINDOW_SECONDS)
        )
    }

    @Synchronized
    fun listPairedDevices(): List<PairedDevice> {
        val result = mutableListOf<PairedDevice>()
        readableDatabase.rawQuery(
            "SELECT device_id, device_name, device_type, status, is_host, client_ip, " +
                "requested_at, approved_at, last_seen FROM paired_devices " +
                "ORDER BY is_host DESC, requested_at ASC",
            null
        ).use { cursor ->
            while (cursor.moveToNext()) result.add(cursor.toPairedDevice())
        }
        return result
    }

    @Synchronized
    fun getPendingPairingCount(): Int {
        readableDatabase.rawQuery(
            "SELECT COUNT(*) FROM paired_devices WHERE status = ?",
            arrayOf(PairingLogic.STATUS_PENDING)
        ).use { cursor ->
            return if (cursor.moveToFirst()) cursor.getInt(0) else 0
        }
    }

    /**
     * Create/refresh a pairing request. Returns the resulting status.
     *
     * - New device, or one previously denied/revoked: (back to) pending.
     * - Already pending: refresh name/type/IP and the request secret
     *   hash (the guest may have regenerated it before approval).
     * - Already approved (claimed or not): unchanged — accepting a new
     *   secret here would let anyone who knows a device_id overwrite
     *   the secret and claim/rotate its token. A lost token/secret is
     *   recovered by the host revoking, then re-requesting.
     * - The host's own ID can never be paired remotely: denied, and
     *   the host row is left untouched.
     */
    @Synchronized
    fun requestPairing(
        deviceId: String,
        deviceName: String,
        deviceType: String,
        requestSecretHash: String,
        clientIp: String
    ): String {
        val host = getHostDevice()
        if (deviceId == host.deviceId) return PairingLogic.STATUS_DENIED

        val now = isoFormat.format(Date())
        val existing = getPairedDevice(deviceId)
        if (existing != null &&
            (existing.status == PairingLogic.STATUS_APPROVED ||
                existing.status == PairingLogic.STATUS_APPROVED_UNCLAIMED)
        ) {
            return existing.status
        }

        val cv = ContentValues().apply {
            put("device_id", deviceId)
            put("device_name", deviceName)
            put("device_type", deviceType)
            put("request_secret_hash", requestSecretHash)
            put("client_ip", clientIp)
            put("requested_at", now)
            when (existing?.status) {
                PairingLogic.STATUS_PENDING -> put("status", existing.status)
                else -> {
                    put("status", PairingLogic.STATUS_PENDING)
                    putNull("token_hash")
                    putNull("approved_at")
                }
            }
        }
        writableDatabase.insertWithOnConflict(
            "paired_devices", null, cv, SQLiteDatabase.CONFLICT_REPLACE
        )
        if (existing == null || existing.status == PairingLogic.STATUS_DENIED ||
            existing.status == PairingLogic.STATUS_REVOKED
        ) {
            logActivity(
                null, "PAIRING_REQUESTED",
                "$deviceName ($deviceType, $clientIp) requested access",
                "info", host.deviceId
            )
        }
        return getPairedDevice(deviceId)?.status ?: PairingLogic.STATUS_PENDING
    }

    @Synchronized
    fun checkPairingStatus(deviceId: String, requestSecret: String): PairingStatusResult {
        val storedHash = storedRequestSecretHash(deviceId)
            ?: return PairingStatusResult("not_found", null)
        if (!PairingLogic.hashesEqual(storedHash, PairingLogic.sha256Hex(requestSecret))) {
            return PairingStatusResult("bad_secret", null)
        }
        return PairingStatusResult("ok", getPairedDevice(deviceId)?.status)
    }

    /**
     * Exchange an approved request for a bearer token. Only the token
     * hash is stored; the plaintext is returned exactly once.
     */
    @Synchronized
    fun claimPairing(deviceId: String, requestSecret: String, clientIp: String? = null): ClaimResult {
        val device = getPairedDevice(deviceId)
            ?: return ClaimResult("not_found", null, null, null)
        val storedHash = storedRequestSecretHash(deviceId)
        if (storedHash == null ||
            !PairingLogic.hashesEqual(storedHash, PairingLogic.sha256Hex(requestSecret))
        ) {
            return ClaimResult("bad_secret", device.status, null, device.deviceName)
        }
        return when (device.status) {
            PairingLogic.STATUS_APPROVED_UNCLAIMED -> {
                val token = PairingLogic.generateToken()
                val cv = ContentValues().apply {
                    put("token_hash", PairingLogic.sha256Hex(token))
                    put("status", PairingLogic.STATUS_APPROVED)
                    put("last_seen", isoFormat.format(Date()))
                    if (!clientIp.isNullOrBlank()) put("client_ip", clientIp)
                }
                writableDatabase.update(
                    "paired_devices", cv, "device_id = ?", arrayOf(deviceId)
                )
                logActivity(
                    null, "PAIRING_CLAIMED",
                    "${device.deviceName} claimed its pairing token",
                    "success", deviceId
                )
                ClaimResult(
                    "claimed", PairingLogic.STATUS_APPROVED, token, device.deviceName
                )
            }
            PairingLogic.STATUS_APPROVED ->
                ClaimResult("already_claimed", device.status, null, device.deviceName)
            else ->
                ClaimResult("not_approved", device.status, null, device.deviceName)
        }
    }

    private fun storedRequestSecretHash(deviceId: String): String? {
        readableDatabase.rawQuery(
            "SELECT request_secret_hash FROM paired_devices WHERE device_id = ?",
            arrayOf(deviceId)
        ).use { cursor ->
            return if (cursor.moveToFirst()) cursor.getString(0) else null
        }
    }

    /** Host-admin action. Approving a claimed device is a no-op. */
    @Synchronized
    fun approveDevice(deviceId: String, actorDeviceId: String): Boolean {
        val device = getPairedDevice(deviceId) ?: return false
        if (device.isHost) return false
        if (device.status == PairingLogic.STATUS_APPROVED) return true
        val cv = ContentValues().apply {
            put("status", PairingLogic.STATUS_APPROVED_UNCLAIMED)
            put("approved_at", isoFormat.format(Date()))
            putNull("token_hash")
        }
        writableDatabase.update("paired_devices", cv, "device_id = ?", arrayOf(deviceId))
        logActivity(
            null, "PAIRING_APPROVED",
            "${device.deviceName} approved by host", "success", actorDeviceId
        )
        return true
    }

    /** Host-admin action. Denying also clears any claimed token. */
    @Synchronized
    fun denyDevice(deviceId: String, actorDeviceId: String): Boolean {
        val device = getPairedDevice(deviceId) ?: return false
        if (device.isHost) return false
        val cv = ContentValues().apply {
            put("status", PairingLogic.STATUS_DENIED)
            putNull("token_hash")
            putNull("approved_at")
        }
        writableDatabase.update("paired_devices", cv, "device_id = ?", arrayOf(deviceId))
        removeDevice(deviceId)
        logActivity(
            null, "PAIRING_DENIED",
            "${device.deviceName} denied by host", "warning", actorDeviceId
        )
        return true
    }

    /** Host-admin action. Revoking clears the token and presence. */
    @Synchronized
    fun revokeDevice(deviceId: String, actorDeviceId: String): Boolean {
        val device = getPairedDevice(deviceId) ?: return false
        if (device.isHost) return false
        val cv = ContentValues().apply {
            put("status", PairingLogic.STATUS_REVOKED)
            putNull("token_hash")
            putNull("approved_at")
        }
        writableDatabase.update("paired_devices", cv, "device_id = ?", arrayOf(deviceId))
        removeDevice(deviceId)
        logActivity(
            null, "PAIRING_REVOKED",
            "${device.deviceName} revoked by host", "warning", actorDeviceId
        )
        return true
    }

    /** Resolve a bearer token to its approved device, or null. */
    /**
     * Guest withdraws its own pairing request (POST /pairing/cancel).
     * The request secret is the proof of ownership -- the same secret
     * used for status/claim; only its hash is stored. A pending (or
     * denied/revoked) request is deleted outright, so it disappears
     * from the host's pending list and the guest returns to the
     * unpaired state. Once the host has approved (claimed or not),
     * cancelling is refused with the same contract as the desktop
     * backend: the host must revoke instead.
     */
    @Synchronized
    fun cancelPairing(deviceId: String, requestSecret: String): CancelPairingResult {
        val device = getPairedDevice(deviceId)
            ?: return CancelPairingResult("not_found", null, null)
        if (device.isHost) {
            return CancelPairingResult("is_host", device.status, device.deviceName)
        }
        val storedHash = storedRequestSecretHash(deviceId)
        if (storedHash == null ||
            !PairingLogic.hashesEqual(storedHash, PairingLogic.sha256Hex(requestSecret))
        ) {
            return CancelPairingResult("bad_secret", device.status, device.deviceName)
        }
        if (device.status == PairingLogic.STATUS_APPROVED ||
            device.status == PairingLogic.STATUS_APPROVED_UNCLAIMED
        ) {
            return CancelPairingResult(
                "already_paired", device.status, device.deviceName
            )
        }
        writableDatabase.delete(
            "paired_devices", "device_id = ?", arrayOf(deviceId)
        )
        removeDevice(deviceId)
        logActivity(
            null, "PAIRING_CANCELLED",
            "${device.deviceName} cancelled its pairing request",
            "info", deviceId
        )
        return CancelPairingResult("cancelled", "cancelled", device.deviceName)
    }

    @Synchronized
    fun authenticateToken(token: String?): PairedDevice? {
        if (token.isNullOrBlank()) return null
        readableDatabase.rawQuery(
            "SELECT device_id, device_name, device_type, status, is_host, client_ip, " +
                "requested_at, approved_at, last_seen FROM paired_devices " +
                "WHERE token_hash = ? AND status = ?",
            arrayOf(PairingLogic.sha256Hex(token), PairingLogic.STATUS_APPROVED)
        ).use { cursor ->
            return if (cursor.moveToFirst()) cursor.toPairedDevice() else null
        }
    }

    @Synchronized
    fun isApprovedDevice(deviceId: String): Boolean =
        getPairedDevice(deviceId)?.status == PairingLogic.STATUS_APPROVED

    // ------------------------------------------------------------------
    // Activity / security logs
    // ------------------------------------------------------------------

    @Synchronized
    fun logActivity(
        transferId: String?,
        eventType: String,
        details: String,
        severity: String = "info",
        actorDeviceId: String? = null
    ) {
        val cv = ContentValues().apply {
            put("transfer_id", transferId)
            put("event_type", eventType)
            put("details", details)
            put("severity", severity)
            put("actor_device_id", actorDeviceId)
            put("timestamp", isoFormat.format(Date()))
        }
        writableDatabase.insert("activity_logs", null, cv)
    }

    @Synchronized
    fun logSecurity(event: String, clientIp: String, action: String, details: String) {
        val cv = ContentValues().apply {
            put("event", event)
            put("client_ip", clientIp)
            put("action", action)
            put("details", details)
            put("timestamp", isoFormat.format(Date()))
        }
        writableDatabase.insert("security_audit", null, cv)
    }

    /**
     * Activity visible to [callerDeviceId]: logs they acted in, logs
     * for transfers they are a party to, and — for the host admin only —
     * host/pairing events (no transfer attached). The host does NOT get
     * a god view of other users' transfer logs.
     */
    @Synchronized
    fun getActivityLogsForCaller(
        callerDeviceId: String,
        isHostAdmin: Boolean,
        limit: Int = 50
    ): JSONArray {
        val array = JSONArray()
        val cursor = readableDatabase.rawQuery(
            """
            SELECT id, transfer_id, event_type, details, severity, timestamp, actor_device_id
            FROM activity_logs
            WHERE actor_device_id = ?
               OR transfer_id IN (
                    SELECT id FROM transfers
                    WHERE (sender_device_id = ? AND sender_deleted_at IS NULL)
                       OR id IN (SELECT transfer_id FROM transfer_recipients
                                 WHERE recipient_device_id = ? AND deleted_at IS NULL)
                  )
               OR (? = 1 AND transfer_id IS NULL)
            ORDER BY id DESC LIMIT ?
            """.trimIndent(),
            arrayOf(
                callerDeviceId, callerDeviceId, callerDeviceId,
                if (isHostAdmin) "1" else "0", limit.toString()
            )
        )
        cursor.use { c ->
            while (c.moveToNext()) {
                val obj = JSONObject().apply {
                    put("id", c.getInt(0))
                    put("transfer_id", c.getString(1) ?: "")
                    put("event_type", c.getString(2))
                    put("details", c.getString(3))
                    put("severity", c.getString(4))
                    put("timestamp", c.getString(5))
                    put("actor_device_id", c.getString(6) ?: "")
                }
                array.put(obj)
            }
        }
        return array
    }

    @Synchronized
    fun clearActivityLogs() {
        writableDatabase.delete("activity_logs", null, null)
    }

    @Synchronized
    fun getSecurityAuditLogs(limit: Int = 50): JSONArray {
        val array = JSONArray()
        readableDatabase.rawQuery(
            "SELECT id, event, client_ip, action, details, timestamp " +
                "FROM security_audit ORDER BY id DESC LIMIT ?",
            arrayOf(limit.toString())
        ).use { c ->
            while (c.moveToNext()) {
                array.put(
                    JSONObject().apply {
                        put("id", c.getInt(0))
                        put("event", c.getString(1))
                        put("client_ip", c.getString(2))
                        put("action", c.getString(3))
                        put("details", c.getString(4) ?: "")
                        put("timestamp", c.getString(5))
                    }
                )
            }
        }
        return array
    }

    @Synchronized
    fun getTotalChunkCount(): Int {
        readableDatabase.rawQuery("SELECT COUNT(*) FROM transfer_chunks", null).use {
            return if (it.moveToFirst()) it.getInt(0) else 0
        }
    }

    @Synchronized
    fun getDistinctSessionKeyCount(): Int {
        readableDatabase.rawQuery(
            "SELECT COUNT(DISTINCT session_key_fingerprint) FROM transfers " +
                "WHERE session_key_fingerprint IS NOT NULL",
            null
        ).use {
            return if (it.moveToFirst()) it.getInt(0) else 0
        }
    }

    // ------------------------------------------------------------------
    // Presence
    // ------------------------------------------------------------------

    /**
     * Heartbeat from an already-authenticated identity (or the host
     * itself). Updates presence and the paired row's name/type/IP —
     * renaming yourself is the same write.
     */
    @Synchronized
    fun recordHeartbeat(deviceId: String, deviceName: String, deviceType: String, clientIp: String) {
        val now = isoFormat.format(Date())
        val cv = ContentValues().apply {
            put("device_id", deviceId)
            put("device_name", deviceName)
            put("device_type", deviceType)
            put("client_ip", clientIp)
            put("last_seen", now)
        }
        writableDatabase.insertWithOnConflict(
            "connected_devices", null, cv, SQLiteDatabase.CONFLICT_REPLACE
        )
        val paired = ContentValues().apply {
            put("device_name", deviceName)
            put("device_type", deviceType)
            put("client_ip", clientIp)
            put("last_seen", now)
        }
        writableDatabase.update("paired_devices", paired, "device_id = ?", arrayOf(deviceId))
    }

    @Synchronized
    fun renameDevice(deviceId: String, newName: String) {
        val cv = ContentValues().apply { put("device_name", newName) }
        writableDatabase.update("connected_devices", cv, "device_id = ?", arrayOf(deviceId))
        writableDatabase.update("paired_devices", cv, "device_id = ?", arrayOf(deviceId))
    }

    /**
     * Cutoff timestamp in the same local-time ISO format used when writing
     * last_seen, so lexicographic string comparison in SQLite is correct.
     * (SQLite CURRENT_TIMESTAMP/datetime('now') are UTC and must not be
     * compared against these local-time strings.)
     */
    private fun presenceCutoff(secondsAgo: Long): String =
        isoFormat.format(Date(System.currentTimeMillis() - secondsAgo * 1000L))

    @Synchronized
    fun pruneExpiredDevices() {
        writableDatabase.delete(
            "connected_devices",
            "last_seen < ?",
            arrayOf(presenceCutoff(DEVICE_PRUNE_AFTER_SECONDS))
        )
    }

    @Synchronized
    fun removeDevice(deviceId: String) {
        writableDatabase.delete("connected_devices", "device_id = ?", arrayOf(deviceId))
        val cv = ContentValues().apply { putNull("last_seen") }
        writableDatabase.update("paired_devices", cv, "device_id = ?", arrayOf(deviceId))
    }

    /**
     * Active devices are approved paired devices (host included) seen
     * within [ACTIVE_DEVICE_WINDOW_SECONDS] — the same definition for
     * the Hosting page count, GET /devices and health.
     */
    @Synchronized
    fun getActiveDeviceCount(): Int {
        pruneExpiredDevices()
        readableDatabase.rawQuery(
            "SELECT COUNT(*) FROM paired_devices WHERE status = ? AND last_seen >= ?",
            arrayOf(PairingLogic.STATUS_APPROVED, presenceCutoff(ACTIVE_DEVICE_WINDOW_SECONDS))
        ).use { cursor ->
            return if (cursor.moveToFirst()) cursor.getInt(0) else 0
        }
    }

    @Synchronized
    fun getConnectedDevices(): JSONArray {
        pruneExpiredDevices()
        val array = JSONArray()
        readableDatabase.rawQuery(
            "SELECT device_id, device_name, device_type, client_ip, last_seen, is_host " +
                "FROM paired_devices WHERE status = ? AND last_seen >= ? " +
                "ORDER BY last_seen DESC",
            arrayOf(PairingLogic.STATUS_APPROVED, presenceCutoff(ACTIVE_DEVICE_WINDOW_SECONDS))
        ).use { cursor ->
            while (cursor.moveToNext()) {
                array.put(
                    JSONObject().apply {
                        put("device_id", cursor.getString(0))
                        put("device_name", cursor.getString(1))
                        put("device_type", cursor.getString(2) ?: "mobile")
                        put("client_ip", cursor.getString(3) ?: "")
                        put("last_seen", cursor.getString(4) ?: "")
                        put("is_host", cursor.getInt(5) == 1)
                    }
                )
            }
        }
        return array
    }

    /**
     * Recipient snapshot for a new transfer, or null when a direct
     * target is not an approved paired device. Broadcast snapshots the
     * active approved devices excluding the sender (possibly empty —
     * callers decide whether that is an error).
     */
    @Synchronized
    fun resolveRecipients(
        senderDeviceId: String,
        targetDeviceId: String?,
        broadcast: Boolean
    ): List<RecipientSnapshot>? {
        if (broadcast) {
            val snapshots = listPairedDevices().map {
                PairingLogic.DeviceSnapshot(it.deviceId, it.deviceName, it.status, it.active)
            }
            return PairingLogic.selectBroadcastRecipients(snapshots, senderDeviceId)
                .map { RecipientSnapshot(it.deviceId, it.deviceName) }
        }
        val target = targetDeviceId?.let { getPairedDevice(it) } ?: return null
        if (target.status != PairingLogic.STATUS_APPROVED) return null
        return listOf(RecipientSnapshot(target.deviceId, target.deviceName))
    }

    // ------------------------------------------------------------------
    // Transfers
    // ------------------------------------------------------------------

    /**
     * Create a transfer row plus its recipient snapshot. If the row
     * already exists (resume re-init), party fields and per-party
     * deletions are preserved — only progress fields refresh.
     */
    @Synchronized
    fun initTransferRecord(
        transferId: String,
        fileName: String,
        fileSize: Long,
        totalChunks: Int,
        sha256Hash: String,
        clientIp: String,
        sessionKeyFingerprint: String,
        direction: String = "upload",
        targetDeviceId: String = "broadcast",
        senderDeviceId: String = "anonymous",
        senderName: String? = null,
        targetName: String? = null,
        isBroadcast: Boolean = targetDeviceId == "broadcast",
        recipients: List<RecipientSnapshot> = emptyList()
    ) {
        val now = isoFormat.format(Date())
        val exists = readableDatabase.rawQuery(
            "SELECT id FROM transfers WHERE id = ?", arrayOf(transferId)
        ).use { it.moveToFirst() }

        if (exists) {
            val cv = ContentValues().apply {
                put("file_name", fileName)
                put("file_size", fileSize)
                put("total_chunks", totalChunks)
                put("sha256_hash", sha256Hash)
                put("status", "in_progress")
                put("client_ip", clientIp)
                put("session_key_fingerprint", sessionKeyFingerprint)
                put("updated_at", now)
            }
            writableDatabase.update("transfers", cv, "id = ?", arrayOf(transferId))
            return
        }

        val cv = ContentValues().apply {
            put("id", transferId)
            put("file_name", fileName)
            put("file_size", fileSize)
            put("total_chunks", totalChunks)
            put("transferred_bytes", 0L)
            put("completed_chunks", 0)
            put("sha256_hash", sha256Hash)
            put("status", "in_progress")
            put("direction", direction)
            put("client_ip", clientIp)
            put("session_key_fingerprint", sessionKeyFingerprint)
            put("target_device_id", targetDeviceId)
            put("sender_device_id", senderDeviceId)
            put("sender_name", senderName)
            put("target_name", targetName)
            put("is_broadcast", if (isBroadcast) 1 else 0)
            put("created_at", now)
            put("updated_at", now)
        }
        writableDatabase.insert("transfers", null, cv)
        for (recipient in recipients) {
            val row = ContentValues().apply {
                put("transfer_id", transferId)
                put("recipient_device_id", recipient.deviceId)
                put("recipient_name", recipient.deviceName)
                put("status", PairingLogic.RECIPIENT_PENDING)
                put("created_at", now)
            }
            writableDatabase.insertWithOnConflict(
                "transfer_recipients", null, row, SQLiteDatabase.CONFLICT_IGNORE
            )
        }
    }

    @Synchronized
    fun getTransferSenderId(transferId: String): String? {
        readableDatabase.rawQuery(
            "SELECT sender_device_id FROM transfers WHERE id = ?", arrayOf(transferId)
        ).use { cursor ->
            return if (cursor.moveToFirst()) cursor.getString(0) else null
        }
    }

    @Synchronized
    fun transferExists(transferId: String): Boolean =
        getTransferSenderId(transferId) != null

    /** (targetDeviceId, isBroadcast) for resume/retry, or null. */
    @Synchronized
    fun getTransferTarget(transferId: String): Pair<String, Boolean>? {
        readableDatabase.rawQuery(
            "SELECT target_device_id, is_broadcast FROM transfers WHERE id = ?",
            arrayOf(transferId)
        ).use { cursor ->
            return if (cursor.moveToFirst()) {
                Pair(cursor.getString(0) ?: "broadcast", cursor.getInt(1) == 1)
            } else {
                null
            }
        }
    }

    @Synchronized
    fun getTransferFileName(transferId: String): String? {
        readableDatabase.rawQuery(
            "SELECT file_name FROM transfers WHERE id = ?", arrayOf(transferId)
        ).use { cursor ->
            return if (cursor.moveToFirst()) cursor.getString(0) else null
        }
    }

    /**
     * ACL check: is [deviceId] the sender or a snapshot recipient who
     * has not deleted this transfer from their own history?
     */
    @Synchronized
    fun isTransferParty(transferId: String, deviceId: String): Boolean {
        var senderId: String? = null
        var senderDeleted = false
        var found = false
        readableDatabase.rawQuery(
            "SELECT sender_device_id, sender_deleted_at FROM transfers WHERE id = ?",
            arrayOf(transferId)
        ).use { cursor ->
            if (cursor.moveToFirst()) {
                found = true
                senderId = cursor.getString(0)
                senderDeleted = !cursor.getString(1).isNullOrEmpty()
            }
        }
        if (!found) return false
        val recipientDeleted = mutableMapOf<String, Boolean>()
        readableDatabase.rawQuery(
            "SELECT recipient_device_id, deleted_at FROM transfer_recipients WHERE transfer_id = ?",
            arrayOf(transferId)
        ).use { cursor ->
            while (cursor.moveToNext()) {
                recipientDeleted[cursor.getString(0)] =
                    !cursor.getString(1).isNullOrEmpty()
            }
        }
        return PairingLogic.isParty(deviceId, senderId, senderDeleted, recipientDeleted)
    }

    @Synchronized
    fun markRecipientDelivered(transferId: String, deviceId: String) {
        val cv = ContentValues().apply {
            put("status", PairingLogic.RECIPIENT_DELIVERED)
            put("delivered_at", isoFormat.format(Date()))
        }
        // Keep the first delivery time; only pending rows transition.
        writableDatabase.update(
            "transfer_recipients", cv,
            "transfer_id = ? AND recipient_device_id = ? AND deleted_at IS NULL " +
                "AND status != ?",
            arrayOf(transferId, deviceId, PairingLogic.RECIPIENT_DELIVERED)
        )
    }

    /**
     * Delete [callerDeviceId]'s access to a transfer. Purges the row
     * (and reports the file name so the caller can delete the physical
     * file) only when every party has deleted it.
     */
    @Synchronized
    fun deleteTransferForCaller(transferId: String, callerDeviceId: String): DeleteResult {
        if (!isTransferParty(transferId, callerDeviceId)) {
            return DeleteResult(found = false, purged = false, fileName = null)
        }
        val now = isoFormat.format(Date())
        val senderId = getTransferSenderId(transferId)
        if (senderId == callerDeviceId) {
            val cv = ContentValues().apply { put("sender_deleted_at", now) }
            writableDatabase.update("transfers", cv, "id = ?", arrayOf(transferId))
        }
        val recipientCv = ContentValues().apply { put("deleted_at", now) }
        writableDatabase.update(
            "transfer_recipients", recipientCv,
            "transfer_id = ? AND recipient_device_id = ? AND deleted_at IS NULL",
            arrayOf(transferId, callerDeviceId)
        )

        var senderDeleted = false
        var fileName: String? = null
        readableDatabase.rawQuery(
            "SELECT sender_deleted_at, file_name FROM transfers WHERE id = ?",
            arrayOf(transferId)
        ).use { cursor ->
            if (cursor.moveToFirst()) {
                senderDeleted = !cursor.getString(0).isNullOrEmpty()
                fileName = cursor.getString(1)
            }
        }
        val recipientDeletedFlags = mutableListOf<Boolean>()
        readableDatabase.rawQuery(
            "SELECT deleted_at FROM transfer_recipients WHERE transfer_id = ?",
            arrayOf(transferId)
        ).use { cursor ->
            while (cursor.moveToNext()) {
                recipientDeletedFlags.add(!cursor.getString(0).isNullOrEmpty())
            }
        }

        val purged = PairingLogic.shouldPurge(senderDeleted, recipientDeletedFlags)
        if (purged) {
            writableDatabase.delete(
                "transfer_chunks", "transfer_id = ?", arrayOf(transferId)
            )
            writableDatabase.delete(
                "transfer_recipients", "transfer_id = ?", arrayOf(transferId)
            )
            writableDatabase.delete("transfers", "id = ?", arrayOf(transferId))
        }
        logActivity(
            transferId, "TRANSFER_DELETED",
            if (purged) {
                "Transfer removed by last remaining party and purged"
            } else {
                "Transfer removed from one party's history"
            },
            "info", callerDeviceId
        )
        return DeleteResult(found = true, purged = purged, fileName = if (purged) fileName else null)
    }

    /**
     * "Clear mine": delete the caller's access to every transfer they
     * are a party to. Returns file names whose rows were purged (the
     * caller deletes the physical files if no other row uses them).
     */
    @Synchronized
    fun clearTransfersForCaller(callerDeviceId: String): List<String> {
        val ids = mutableListOf<String>()
        readableDatabase.rawQuery(
            """
            SELECT id FROM transfers
            WHERE (sender_device_id = ? AND sender_deleted_at IS NULL)
               OR id IN (SELECT transfer_id FROM transfer_recipients
                         WHERE recipient_device_id = ? AND deleted_at IS NULL)
            """.trimIndent(),
            arrayOf(callerDeviceId, callerDeviceId)
        ).use { cursor ->
            while (cursor.moveToNext()) ids.add(cursor.getString(0))
        }
        val purgedFiles = mutableListOf<String>()
        for (id in ids) {
            val result = deleteTransferForCaller(id, callerDeviceId)
            if (result.purged && result.fileName != null) purgedFiles.add(result.fileName)
        }
        logActivity(
            null, "TRANSFERS_CLEARED",
            "Caller cleared their own transfer history", "info", callerDeviceId
        )
        return purgedFiles
    }

    @Synchronized
    fun countTransfersForFile(fileName: String): Int {
        readableDatabase.rawQuery(
            "SELECT COUNT(*) FROM transfers WHERE file_name = ?", arrayOf(fileName)
        ).use { cursor ->
            return if (cursor.moveToFirst()) cursor.getInt(0) else 0
        }
    }

    /** File names that have at least one transfer row (vault synthetics). */
    @Synchronized
    fun getFileNamesWithTransfers(): Set<String> {
        val names = mutableSetOf<String>()
        readableDatabase.rawQuery(
            "SELECT DISTINCT file_name FROM transfers", null
        ).use { cursor ->
            while (cursor.moveToNext()) names.add(cursor.getString(0))
        }
        return names
    }

    @Synchronized
    fun getValidatedResumeState(transferId: String): Triple<Long, Int, Boolean> {
        readableDatabase.rawQuery(
            "SELECT transferred_bytes, completed_chunks, status FROM transfers WHERE id = ?",
            arrayOf(transferId)
        ).use { cursor ->
            if (cursor.moveToFirst()) {
                val status = cursor.getString(2)
                val canResume = status == "interrupted" || status == "in_progress"
                return Triple(cursor.getLong(0), cursor.getInt(1), canResume)
            }
        }
        return Triple(0L, 0, false)
    }

    @Synchronized
    fun writeVerifiedChunkCheckpoint(
        transferId: String,
        chunkIndex: Int,
        byteOffset: Long,
        chunkSize: Int
    ): Pair<Long, Int> {
        val cvChunk = ContentValues().apply {
            put("transfer_id", transferId)
            put("chunk_index", chunkIndex)
            put("byte_offset", byteOffset)
            put("chunk_size", chunkSize)
            put("status", "confirmed")
            put("created_at", isoFormat.format(Date()))
        }
        writableDatabase.insertWithOnConflict(
            "transfer_chunks", null, cvChunk, SQLiteDatabase.CONFLICT_REPLACE
        )

        val newBytes = byteOffset + chunkSize
        val completedCount = readableDatabase.rawQuery(
            "SELECT COUNT(*) FROM transfer_chunks WHERE transfer_id = ?",
            arrayOf(transferId)
        ).use { cursor ->
            if (cursor.moveToFirst()) cursor.getInt(0) else chunkIndex + 1
        }

        val cvTransfer = ContentValues().apply {
            put("transferred_bytes", newBytes)
            put("completed_chunks", completedCount)
            put("updated_at", isoFormat.format(Date()))
        }
        writableDatabase.update("transfers", cvTransfer, "id = ?", arrayOf(transferId))

        return Pair(newBytes, completedCount)
    }

    @Synchronized
    fun markTransferStatus(transferId: String, status: String, errorMsg: String? = null) {
        val cv = ContentValues().apply {
            put("status", status)
            if (errorMsg != null) put("error_message", errorMsg)
            put("updated_at", isoFormat.format(Date()))
        }
        writableDatabase.update("transfers", cv, "id = ?", arrayOf(transferId))
    }

    // ------------------------------------------------------------------
    // Transfer / file JSON for a caller (ACL-filtered, newest first)
    // ------------------------------------------------------------------

    private fun recipientsJson(transferId: String): Pair<JSONArray, Map<String, String>> {
        val array = JSONArray()
        val statusById = mutableMapOf<String, String>()
        readableDatabase.rawQuery(
            "SELECT recipient_device_id, recipient_name, status, delivered_at " +
                "FROM transfer_recipients WHERE transfer_id = ? ORDER BY recipient_name ASC",
            arrayOf(transferId)
        ).use { cursor ->
            while (cursor.moveToNext()) {
                val deviceId = cursor.getString(0)
                val status = cursor.getString(2) ?: PairingLogic.RECIPIENT_PENDING
                statusById[deviceId] = status
                array.put(
                    JSONObject().apply {
                        put("device_id", deviceId)
                        put("device_name", cursor.getString(1) ?: deviceId)
                        put("status", status)
                        put("delivered_at", cursor.getString(3) ?: JSONObject.NULL)
                    }
                )
            }
        }
        return Pair(array, statusById)
    }

    /** Build the contract transfer JSON from a `SELECT *` cursor row. */
    private fun transferJson(cursor: Cursor, callerDeviceId: String): JSONObject {
        fun col(name: String): String? {
            val index = cursor.getColumnIndex(name)
            return if (index >= 0) cursor.getString(index) else null
        }
        fun colLong(name: String): Long {
            val index = cursor.getColumnIndex(name)
            return if (index >= 0) cursor.getLong(index) else 0L
        }
        fun colInt(name: String): Int {
            val index = cursor.getColumnIndex(name)
            return if (index >= 0) cursor.getInt(index) else 0
        }

        val transferId = col("id") ?: ""
        val senderId = col("sender_device_id")
        val (recipients, statusById) = recipientsJson(transferId)
        val broadcast = colInt("is_broadcast") == 1

        return JSONObject().apply {
            put("id", transferId)
            put("file_name", col("file_name") ?: "")
            put("file_size", colLong("file_size"))
            put("total_chunks", colInt("total_chunks"))
            put("transferred_bytes", colLong("transferred_bytes"))
            put("completed_chunks", colInt("completed_chunks"))
            put("sha256_hash", col("sha256_hash") ?: "")
            put("status", col("status") ?: "")
            put("direction", col("direction") ?: "upload")
            put("client_ip", col("client_ip") ?: "")
            put("session_key_fingerprint", col("session_key_fingerprint") ?: "")
            put("error_message", col("error_message") ?: JSONObject.NULL)
            put("sender_device_id", senderId ?: "")
            put("sender_name", col("sender_name") ?: "Unknown sender")
            put("target_device_id", col("target_device_id") ?: "broadcast")
            put(
                "target_name",
                col("target_name") ?: if (broadcast) "Broadcast" else ""
            )
            put("is_broadcast", broadcast)
            put("recipients", recipients)
            put(
                "delivery_status",
                PairingLogic.deliveryStatusFor(callerDeviceId, senderId, statusById)
            )
            put("created_at", col("created_at") ?: "")
            put("updated_at", col("updated_at") ?: "")
        }
    }

    private val partyWhereClause = """
        ((sender_device_id = ? AND sender_deleted_at IS NULL)
         OR id IN (SELECT transfer_id FROM transfer_recipients
                   WHERE recipient_device_id = ? AND deleted_at IS NULL))
    """.trimIndent()

    /** Transfers the caller is a party to, newest first. */
    @Synchronized
    fun getTransfersForCaller(callerDeviceId: String, status: String? = null): JSONArray {
        val array = JSONArray()
        var sql = "SELECT * FROM transfers WHERE $partyWhereClause"
        val params = mutableListOf(callerDeviceId, callerDeviceId)
        if (!status.isNullOrEmpty() && status != "all") {
            sql += " AND status = ?"
            params.add(status)
        }
        sql += " ORDER BY created_at DESC, id DESC"
        readableDatabase.rawQuery(sql, params.toTypedArray()).use { cursor ->
            while (cursor.moveToNext()) {
                array.put(transferJson(cursor, callerDeviceId))
            }
        }
        return array
    }

    /** Transfer detail (with chunks) if the caller is a party, else null. */
    @Synchronized
    fun getTransferDetailForCaller(transferId: String, callerDeviceId: String): JSONObject? {
        if (!isTransferParty(transferId, callerDeviceId)) return null
        val obj = readableDatabase.rawQuery(
            "SELECT * FROM transfers WHERE id = ?", arrayOf(transferId)
        ).use { cursor ->
            if (cursor.moveToFirst()) transferJson(cursor, callerDeviceId) else null
        } ?: return null

        val chunkArray = JSONArray()
        readableDatabase.rawQuery(
            "SELECT chunk_index, byte_offset, chunk_size, status, created_at " +
                "FROM transfer_chunks WHERE transfer_id = ? ORDER BY chunk_index ASC LIMIT 200",
            arrayOf(transferId)
        ).use { cursor ->
            while (cursor.moveToNext()) {
                chunkArray.put(
                    JSONObject().apply {
                        put("transfer_id", transferId)
                        put("chunk_index", cursor.getInt(0))
                        put("byte_offset", cursor.getLong(1))
                        put("chunk_size", cursor.getInt(2))
                        put("status", cursor.getString(3))
                        put("created_at", cursor.getString(4) ?: "")
                    }
                )
            }
        }
        obj.put("chunks", chunkArray)
        return obj
    }

    /**
     * Completed transfers the caller is a party to, as contract file
     * entries, newest first. Physical-file fields (size, received_at)
     * are refined by the HTTP layer when the vault file exists.
     */
    @Synchronized
    fun getCompletedFilesForCaller(callerDeviceId: String): JSONArray {
        val array = JSONArray()
        readableDatabase.rawQuery(
            "SELECT * FROM transfers WHERE $partyWhereClause AND status = 'completed' " +
                "ORDER BY updated_at DESC, id DESC",
            arrayOf(callerDeviceId, callerDeviceId)
        ).use { cursor ->
            while (cursor.moveToNext()) {
                val transfer = transferJson(cursor, callerDeviceId)
                array.put(
                    JSONObject().apply {
                        put("name", transfer.optString("file_name"))
                        put("size", transfer.optLong("file_size"))
                        put("transfer_id", transfer.optString("id"))
                        put("sha256_hash", transfer.optString("sha256_hash"))
                        put("sender_device_id", transfer.optString("sender_device_id"))
                        put("sender_name", transfer.optString("sender_name"))
                        put("target_device_id", transfer.optString("target_device_id"))
                        put("target_name", transfer.optString("target_name"))
                        put("is_broadcast", transfer.optBoolean("is_broadcast"))
                        put("recipients", transfer.optJSONArray("recipients") ?: JSONArray())
                        put("delivery_status", transfer.optString("delivery_status"))
                        put("verified", true)
                        put("received_at", transfer.optString("updated_at"))
                    }
                )
            }
        }
        return array
    }

    /**
     * Latest completed transfer for [fileName] that the caller is a
     * party to — for legacy filename-based download/delete routes.
     */
    @Synchronized
    fun findLatestAccessibleTransferByFilename(
        fileName: String,
        callerDeviceId: String
    ): String? {
        readableDatabase.rawQuery(
            "SELECT id FROM transfers WHERE file_name = ? AND $partyWhereClause " +
                "ORDER BY (status = 'completed') DESC, updated_at DESC LIMIT 1",
            arrayOf(fileName, callerDeviceId, callerDeviceId)
        ).use { cursor ->
            return if (cursor.moveToFirst()) cursor.getString(0) else null
        }
    }

    @Synchronized
    fun getFileSha256(fileName: String): String? {
        readableDatabase.rawQuery(
            "SELECT sha256_hash FROM transfers WHERE file_name = ? " +
                "AND sha256_hash IS NOT NULL AND sha256_hash != '' " +
                "ORDER BY updated_at DESC LIMIT 1",
            arrayOf(fileName)
        ).use { cursor ->
            return if (cursor.moveToFirst()) cursor.getString(0) else null
        }
    }

    @Synchronized
    fun getSummaryCounts(): Triple<Int, Int, Int> {
        var active = 0
        var completed = 0
        var interrupted = 0
        readableDatabase.rawQuery(
            "SELECT status, COUNT(*) FROM transfers GROUP BY status", null
        ).use { cursor ->
            while (cursor.moveToNext()) {
                when (cursor.getString(0)) {
                    "in_progress" -> active = cursor.getInt(1)
                    "completed" -> completed = cursor.getInt(1)
                    "interrupted" -> interrupted = cursor.getInt(1)
                }
            }
        }
        return Triple(active, completed, interrupted)
    }

    @Synchronized
    fun getTotalBytesTransferred(): Long {
        readableDatabase.rawQuery(
            "SELECT COALESCE(SUM(transferred_bytes), 0) FROM transfers", null
        ).use { cursor ->
            if (cursor.moveToFirst()) return cursor.getLong(0)
        }
        return 0L
    }
}
