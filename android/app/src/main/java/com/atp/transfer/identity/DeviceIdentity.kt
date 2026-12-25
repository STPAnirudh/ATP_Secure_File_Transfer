package com.atp.transfer.identity

import android.content.Context
import android.os.Build
import java.util.UUID

/**
 * Stable identity for this phone as a participant in an ATP session.
 *
 * The hosting phone is a normal user/client, so it needs the same kind of
 * persistent device ID + editable display name that web clients have.
 * Phase 2 (host-approval pairing) will bind a session token to this ID;
 * the ID itself must therefore survive app restarts and name changes.
 */
object DeviceIdentity {

    private const val PREFS_NAME = "atp_identity"
    private const val KEY_DEVICE_ID = "device_id"
    private const val KEY_DEVICE_NAME = "device_name"

    const val MAX_NAME_LENGTH = 40

    /** Persistent device ID, generated once and reused forever after. */
    @Synchronized
    fun getDeviceId(context: Context): String {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val existing = prefs.getString(KEY_DEVICE_ID, null)
        if (!existing.isNullOrBlank()) return existing

        val generated = "dev_" + UUID.randomUUID().toString()
        prefs.edit().putString(KEY_DEVICE_ID, generated).apply()
        return generated
    }

    /** Saved display name, or a sensible manufacturer/model default. */
    fun getDeviceName(context: Context): String {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val saved = prefs.getString(KEY_DEVICE_NAME, null)?.trim()
        return if (!saved.isNullOrEmpty()) saved else defaultDeviceName()
    }

    /**
     * Validates and saves a new display name.
     * Returns the normalised name that was saved, or null if invalid.
     */
    fun setDeviceName(context: Context, rawName: String): String? {
        val clean = normalizeName(rawName) ?: return null
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_DEVICE_NAME, clean)
            .apply()
        return clean
    }

    fun normalizeName(rawName: String): String? {
        val clean = rawName.trim().replace(Regex("\\s+"), " ")
        if (clean.isEmpty() || clean.length > MAX_NAME_LENGTH) return null
        return clean
    }

    private fun defaultDeviceName(): String {
        val manufacturer = Build.MANUFACTURER?.trim().orEmpty()
        val model = Build.MODEL?.trim().orEmpty()
        val combined = when {
            manufacturer.isEmpty() -> model
            model.isEmpty() -> manufacturer
            model.startsWith(manufacturer, ignoreCase = true) -> model
            else -> "$manufacturer $model"
        }.replaceFirstChar { it.uppercase() }

        return combined.ifBlank { "Android Phone" }.take(MAX_NAME_LENGTH)
    }
}
