package com.atp.transfer.settings

import android.content.Context

/**
 * Host settings the phone actually honours, persisted in
 * SharedPreferences so they survive hosting restarts and app restarts.
 *
 * Desktop parity (backend/app/routers/settings.py + SettingsPage):
 * chunk_size, max_clients and socket_timeout are editable and take
 * effect on Android (see AtpTcpServer / AtpTcpClient wiring).
 * tcp_port / http_port, the storage directories, db_path and the
 * cipher/key-exchange are fixed on Android — the HTTP server reports
 * their effective values and ignores attempts to change them rather
 * than persisting values nothing would honour.
 */
data class HostSettingsValues(
    val chunkSize: Int = HostSettingsLogic.DEFAULT_CHUNK_SIZE,
    val maxClients: Int = HostSettingsLogic.DEFAULT_MAX_CLIENTS,
    val socketTimeoutSeconds: Int = HostSettingsLogic.DEFAULT_SOCKET_TIMEOUT_SECONDS
)

/** Pure validation/merge logic, unit-tested on the JVM. */
object HostSettingsLogic {
    const val DEFAULT_CHUNK_SIZE = 64 * 1024
    const val DEFAULT_MAX_CLIENTS = 16
    const val DEFAULT_SOCKET_TIMEOUT_SECONDS = 30

    /** The chunk sizes the web Settings page offers. */
    val ALLOWED_CHUNK_SIZES = setOf(16 * 1024, 64 * 1024, 128 * 1024, 256 * 1024)
    const val MIN_MAX_CLIENTS = 1
    const val MAX_MAX_CLIENTS = 64
    const val MIN_SOCKET_TIMEOUT_SECONDS = 5
    const val MAX_SOCKET_TIMEOUT_SECONDS = 300

    /** Repair values read back from storage (older/corrupt prefs). */
    fun sanitize(
        chunkSize: Int?,
        maxClients: Int?,
        socketTimeoutSeconds: Int?
    ): HostSettingsValues = HostSettingsValues(
        chunkSize = chunkSize?.takeIf { it in ALLOWED_CHUNK_SIZES }
            ?: DEFAULT_CHUNK_SIZE,
        maxClients = maxClients?.takeIf { it in MIN_MAX_CLIENTS..MAX_MAX_CLIENTS }
            ?: DEFAULT_MAX_CLIENTS,
        socketTimeoutSeconds = socketTimeoutSeconds
            ?.takeIf { it in MIN_SOCKET_TIMEOUT_SECONDS..MAX_SOCKET_TIMEOUT_SECONDS }
            ?: DEFAULT_SOCKET_TIMEOUT_SECONDS
    )

    /**
     * Apply a settings update: a null field means "not sent" and an
     * out-of-range field is ignored, so the returned values are always
     * the effective ones the servers will use.
     */
    fun applyUpdate(
        current: HostSettingsValues,
        chunkSize: Int?,
        maxClients: Int?,
        socketTimeoutSeconds: Int?
    ): HostSettingsValues = HostSettingsValues(
        chunkSize = chunkSize?.takeIf { it in ALLOWED_CHUNK_SIZES }
            ?: current.chunkSize,
        maxClients = maxClients?.takeIf { it in MIN_MAX_CLIENTS..MAX_MAX_CLIENTS }
            ?: current.maxClients,
        socketTimeoutSeconds = socketTimeoutSeconds
            ?.takeIf { it in MIN_SOCKET_TIMEOUT_SECONDS..MAX_SOCKET_TIMEOUT_SECONDS }
            ?: current.socketTimeoutSeconds
    )
}

object HostSettings {
    private const val PREFS_NAME = "atp_host_settings"
    private const val KEY_CHUNK_SIZE = "chunk_size"
    private const val KEY_MAX_CLIENTS = "max_clients"
    private const val KEY_SOCKET_TIMEOUT = "socket_timeout_seconds"

    fun load(context: Context): HostSettingsValues {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return HostSettingsLogic.sanitize(
            chunkSize = if (prefs.contains(KEY_CHUNK_SIZE)) {
                prefs.getInt(KEY_CHUNK_SIZE, HostSettingsLogic.DEFAULT_CHUNK_SIZE)
            } else {
                null
            },
            maxClients = if (prefs.contains(KEY_MAX_CLIENTS)) {
                prefs.getInt(KEY_MAX_CLIENTS, HostSettingsLogic.DEFAULT_MAX_CLIENTS)
            } else {
                null
            },
            socketTimeoutSeconds = if (prefs.contains(KEY_SOCKET_TIMEOUT)) {
                prefs.getInt(
                    KEY_SOCKET_TIMEOUT,
                    HostSettingsLogic.DEFAULT_SOCKET_TIMEOUT_SECONDS
                )
            } else {
                null
            }
        )
    }

    /** Persist an update and return the effective values. */
    fun update(
        context: Context,
        chunkSize: Int?,
        maxClients: Int?,
        socketTimeoutSeconds: Int?
    ): HostSettingsValues {
        val effective = HostSettingsLogic.applyUpdate(
            load(context), chunkSize, maxClients, socketTimeoutSeconds
        )
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putInt(KEY_CHUNK_SIZE, effective.chunkSize)
            .putInt(KEY_MAX_CLIENTS, effective.maxClients)
            .putInt(KEY_SOCKET_TIMEOUT, effective.socketTimeoutSeconds)
            .apply()
        return effective
    }
}
