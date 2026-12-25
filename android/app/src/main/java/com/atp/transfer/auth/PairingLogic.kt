package com.atp.transfer.auth

import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

/**
 * Pure Phase 2 pairing / ACL decisions, with no Android dependencies so
 * they can be unit-tested on the JVM. The database and servers supply
 * the persisted state; everything security-shaped that can be decided
 * from plain values lives here and is mirrored by the desktop backend.
 */
object PairingLogic {

    const val STATUS_PENDING = "pending"
    const val STATUS_APPROVED = "approved"
    const val STATUS_APPROVED_UNCLAIMED = "approved_unclaimed"
    const val STATUS_DENIED = "denied"
    const val STATUS_REVOKED = "revoked"

    const val RECIPIENT_PENDING = "pending"
    const val RECIPIENT_DELIVERED = "delivered"
    const val RECIPIENT_FAILED = "failed"

    private val secureRandom = SecureRandom()

    /** SHA-256 of [value] as lowercase hex — the only form ever stored. */
    fun sha256Hex(value: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(value.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    fun isSha256Hex(value: String?): Boolean =
        value != null && value.length == 64 && value.all { it in '0'..'9' || it in 'a'..'f' }

    /** New bearer token: `atp_` + 32 random bytes, URL-safe base64. */
    fun generateToken(): String {
        val bytes = ByteArray(32)
        secureRandom.nextBytes(bytes)
        return "atp_" + Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }

    /** Constant-time comparison for stored-hash checks. */
    fun hashesEqual(a: String?, b: String?): Boolean {
        if (a.isNullOrEmpty() || b.isNullOrEmpty()) return false
        return MessageDigest.isEqual(
            a.toByteArray(Charsets.UTF_8),
            b.toByteArray(Charsets.UTF_8)
        )
    }

    fun isLoopbackAddress(ip: String?): Boolean {
        val clean = ip?.trim()?.lowercase()?.removePrefix("[")?.removeSuffix("]") ?: return false
        return clean == "127.0.0.1" ||
            clean == "::ffff:127.0.0.1" ||
            clean == "::1" ||
            clean == "0:0:0:0:0:0:0:1" ||
            clean.startsWith("127.")
    }

    /**
     * A caller is a party to a transfer if they sent it (and have not
     * deleted it from their own history) or they are in the recipient
     * snapshot (and have not deleted it). Broadcast confers no access
     * by itself — only snapshot recipients are parties.
     */
    fun isParty(
        callerDeviceId: String,
        senderDeviceId: String?,
        senderDeleted: Boolean,
        recipientDeletedById: Map<String, Boolean>
    ): Boolean {
        if (callerDeviceId.isEmpty()) return false
        if (callerDeviceId == senderDeviceId && !senderDeleted) return true
        val recipientDeleted = recipientDeletedById[callerDeviceId] ?: return false
        return !recipientDeleted
    }

    /**
     * Physical purge is allowed only once every party has deleted the
     * transfer from their own history (or there are no recipients and
     * the sender deleted it).
     */
    fun shouldPurge(senderDeleted: Boolean, recipientDeletedFlags: Collection<Boolean>): Boolean =
        senderDeleted && recipientDeletedFlags.all { it }

    data class DeviceSnapshot(
        val deviceId: String,
        val deviceName: String,
        val status: String,
        val active: Boolean
    )

    /**
     * Broadcast recipient snapshot: approved devices active at send
     * time, excluding the sender. Devices joining later get no access.
     */
    fun selectBroadcastRecipients(
        devices: List<DeviceSnapshot>,
        senderDeviceId: String
    ): List<DeviceSnapshot> = devices.filter {
        it.status == STATUS_APPROVED && it.active && it.deviceId != senderDeviceId
    }

    /**
     * Delivery status shown to the caller: a recipient sees their own
     * status; the sender sees the aggregate across the snapshot.
     */
    fun deliveryStatusFor(
        callerDeviceId: String,
        senderDeviceId: String?,
        recipientStatusById: Map<String, String>
    ): String {
        if (callerDeviceId != senderDeviceId) {
            return recipientStatusById[callerDeviceId] ?: RECIPIENT_PENDING
        }
        if (recipientStatusById.isEmpty()) return RECIPIENT_PENDING
        val statuses = recipientStatusById.values
        return when {
            statuses.all { it == RECIPIENT_DELIVERED } -> RECIPIENT_DELIVERED
            statuses.any { it == RECIPIENT_DELIVERED } -> "partially_delivered"
            statuses.all { it == RECIPIENT_FAILED } -> RECIPIENT_FAILED
            else -> RECIPIENT_PENDING
        }
    }
}
