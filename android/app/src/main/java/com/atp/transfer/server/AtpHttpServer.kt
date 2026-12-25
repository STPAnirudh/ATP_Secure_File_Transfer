package com.atp.transfer.server

import android.content.Context
import android.util.Log
import com.atp.transfer.AtpApplication
import com.atp.transfer.auth.PairingLogic
import com.atp.transfer.client.AtpTcpClient
import com.atp.transfer.crypto.AtpCrypto
import com.atp.transfer.db.AtpDatabase
import com.atp.transfer.identity.DeviceIdentity
import com.atp.transfer.protocol.PartFiles
import com.atp.transfer.settings.HostSettings
import fi.iki.elonen.NanoHTTPD
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.URLDecoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

/**
 * HTTP control plane, at parity with the desktop backend.
 *
 * Phase 2 auth: every /api route requires `Authorization: Bearer
 * <pairing token>` except GET /health, GET /network-info and the
 * pairing request/status/claim/me endpoints. Loopback with no (or an
 * invalid) token is the host admin — that is the in-app console. The
 * server never trusts a client-supplied device_id/sender_device_id:
 * identity always comes from the token or loopback.
 */
class AtpHttpServer(
    val httpPort: Int = 8000,
    val tcpPort: Int = 9000,
    val context: Context,
    val storageDir: File,
    /** Live TCP session count, wired by the hosting service. */
    var tcpActiveConnectionsProvider: (() -> Int)? = null
) : NanoHTTPD("0.0.0.0", httpPort) {

    companion object {
        private const val TAG = "AtpHttpServer"
        private val startTime = System.currentTimeMillis()

        /**
         * The phone's reachable LAN address, or null when it is not on a
         * Wi-Fi / hotspot / ethernet-style network.
         *
         * Only LAN interfaces carrying a private (RFC 1918) address count.
         * In particular the cellular interface is never returned: its
         * address (e.g. a 100.x CGNAT address on 5G) is not reachable by
         * other devices, so showing it as a hosting address is misleading.
         * Callers must handle null as "no LAN — warn the user".
         */
        fun getLocalIpAddress(): String? {
            try {
                val interfaces = NetworkInterface.getNetworkInterfaces()?.toList() ?: emptyList()
                // Wi-Fi first, then hotspot, USB tethering, ethernet (incl. emulator eth0).
                val lanInterfaces = interfaces
                    .filter { intf -> lanInterfacePriority(intf.name.lowercase()) > 0 }
                    .sortedByDescending { intf -> lanInterfacePriority(intf.name.lowercase()) }

                for (intf in lanInterfaces) {
                    if (intf.isLoopback || !intf.isUp) continue
                    val addresses = intf.inetAddresses
                    while (addresses.hasMoreElements()) {
                        val addr = addresses.nextElement()
                        if (!addr.isLoopbackAddress && addr is Inet4Address && isPrivateLanAddress(addr)) {
                            val ip = addr.hostAddress
                            if (!ip.isNullOrBlank()) return ip
                        }
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Error obtaining local IP: ${e.message}")
            }
            return null
        }

        private fun lanInterfacePriority(name: String): Int = when {
            name.startsWith("wlan") -> 10
            name.startsWith("ap") || name.startsWith("swlan") -> 9
            name.startsWith("rndis") || name.startsWith("usb") -> 8
            name.startsWith("eth") || name.startsWith("en") -> 7
            else -> 0
        }

        private fun isPrivateLanAddress(addr: Inet4Address): Boolean {
            val bytes = addr.address
            if (bytes.size != 4) return false
            val first = bytes[0].toInt() and 0xFF
            val second = bytes[1].toInt() and 0xFF
            return first == 10 ||
                (first == 172 && second in 16..31) ||
                (first == 192 && second == 168)
        }
    }

    private val db: AtpDatabase
        get() = AtpApplication.database

    private val receivedVaultDir: File by lazy {
        val dir = File(storageDir, "received")
        if (!dir.exists()) dir.mkdirs()
        dir
    }

    private val stagingDir: File by lazy {
        val dir = File(storageDir, "staging")
        if (!dir.exists()) dir.mkdirs()
        dir
    }

    data class AuthIdentity(
        val deviceId: String,
        val deviceName: String,
        val deviceType: String,
        val isHost: Boolean,
        val isHostAdmin: Boolean,
        val status: String
    ) {
        fun toJson(): JSONObject = JSONObject().apply {
            put("device_id", deviceId)
            put("device_name", deviceName)
            put("device_type", deviceType)
            put("is_host", isHost)
            put("is_host_admin", isHostAdmin)
            put("status", status)
        }
    }

    override fun serve(session: IHTTPSession): Response {
        val uri = session.uri
        val method = session.method

        // Handle CORS Pre-flight
        if (method == Method.OPTIONS) {
            val resp = newFixedLengthResponse(Response.Status.OK, "text/plain", "")
            addCorsHeaders(resp)
            return resp
        }

        val response = try {
            if (uri.startsWith("/api/")) {
                handleApi(session, uri, method)
            } else {
                handleStaticAsset(uri)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error handling $method $uri: ${e.message}", e)
            jsonError(Response.Status.INTERNAL_ERROR, e.message ?: "Internal Server Error")
        }

        addCorsHeaders(response)
        return response
    }

    private fun addCorsHeaders(response: Response) {
        response.addHeader("Access-Control-Allow-Origin", "*")
        response.addHeader("Access-Control-Allow-Methods", "GET, POST, PUT, DELETE, OPTIONS, HEAD")
        response.addHeader("Access-Control-Allow-Headers", "*")
        response.addHeader("Access-Control-Max-Age", "86400")
    }

    private fun jsonOk(body: JSONObject): Response =
        newFixedLengthResponse(Response.Status.OK, "application/json", body.toString())

    private fun jsonOk(body: JSONArray): Response =
        newFixedLengthResponse(Response.Status.OK, "application/json", body.toString())

    private fun jsonError(status: Response.Status, detail: String): Response {
        val body = JSONObject().apply { put("detail", detail) }
        return newFixedLengthResponse(status, "application/json", body.toString())
    }

    private fun unauthorized(detail: String = "Pairing required: request access and wait for host approval"): Response =
        jsonError(Response.Status.UNAUTHORIZED, detail)

    private fun forbidden(detail: String): Response =
        jsonError(Response.Status.FORBIDDEN, detail)

    private fun notFound(detail: String): Response =
        jsonError(Response.Status.NOT_FOUND, detail)

    private fun badRequest(detail: String): Response =
        jsonError(Response.Status.BAD_REQUEST, detail)

    /**
     * Resolve the caller's identity. A valid bearer token wins (even on
     * loopback, so a guest identity stays a guest); loopback without a
     * valid token is the host admin. Anything else is unauthenticated.
     */
    private fun resolveAuth(session: IHTTPSession): AuthIdentity? {
        val token = bearerToken(session)
        if (!token.isNullOrBlank()) {
            db.authenticateToken(token)?.let { device ->
                return AuthIdentity(
                    deviceId = device.deviceId,
                    deviceName = device.deviceName,
                    deviceType = device.deviceType,
                    isHost = device.isHost,
                    isHostAdmin = device.isHost,
                    status = device.status
                )
            }
        }
        if (PairingLogic.isLoopbackAddress(session.remoteIpAddress)) {
            val host = db.syncHostIdentity()
            return AuthIdentity(
                deviceId = host.deviceId,
                deviceName = host.deviceName,
                deviceType = host.deviceType,
                isHost = true,
                isHostAdmin = true,
                status = host.status
            )
        }
        return null
    }

    private fun bearerToken(session: IHTTPSession): String? {
        val header = session.headers["authorization"]
            ?: session.headers["Authorization"]
            ?: return null
        val trimmed = header.trim()
        return if (trimmed.startsWith("Bearer ", ignoreCase = true)) {
            trimmed.substring(7).trim().ifBlank { null }
        } else {
            null
        }
    }

    private fun isPublicRoute(path: String, method: Method): Boolean = when {
        path == "/health" && method == Method.GET -> true
        path == "/network-info" && method == Method.GET -> true
        path == "/pairing/request" && method == Method.POST -> true
        path == "/pairing/status" && method == Method.POST -> true
        path == "/pairing/claim" && method == Method.POST -> true
        path == "/pairing/cancel" && method == Method.POST -> true
        path == "/pairing/me" && method == Method.GET -> true
        else -> false
    }

    private fun handleApi(session: IHTTPSession, uri: String, method: Method): Response {
        val path = uri.removePrefix("/api")
        val localIp = getLocalIpAddress()
        val auth = resolveAuth(session)

        if (!isPublicRoute(path, method) && auth == null) {
            return unauthorized()
        }

        return when {
            // ------------------------------------------------ health
            path == "/health" && method == Method.GET -> {
                val health = JSONObject().apply {
                    put("status", "healthy")
                    put("version", "1.1.0")
                    put(
                        "uptime_seconds",
                        ((System.currentTimeMillis() - startTime) / 1000).toInt()
                    )
                    put("tcp_port", tcpPort)
                    put(
                        "tcp_active_connections",
                        tcpActiveConnectionsProvider?.invoke() ?: 0
                    )
                    // Same active-device definition as GET /devices:
                    // approved and heartbeat within the last 60 seconds.
                    put("active_devices_count", db.getActiveDeviceCount())
                    put("device_name", DeviceIdentity.getDeviceName(context))
                    put("local_ip", localIp ?: "")
                    put("lan_available", localIp != null)
                    put(
                        "network_url",
                        if (localIp != null) "http://$localIp:$httpPort" else ""
                    )
                    // Transfer aggregates are authenticated-only.
                    if (auth != null) {
                        val (active, completed, interrupted) = db.getSummaryCounts()
                        put("active_transfers_count", active)
                        put("completed_transfers_count", completed)
                        put("interrupted_transfers_count", interrupted)
                        put("total_bytes_transferred", db.getTotalBytesTransferred())
                        put("database_status", "connected")
                    }
                }
                jsonOk(health)
            }

            path == "/network-info" && method == Method.GET -> {
                jsonOk(
                    JSONObject().apply {
                        put("local_ip", localIp ?: "")
                        put("lan_available", localIp != null)
                        put("device_name", DeviceIdentity.getDeviceName(context))
                        put("http_host", "0.0.0.0")
                        put("http_port", httpPort)
                        put("tcp_host", "0.0.0.0")
                        put("tcp_port", tcpPort)
                        put(
                            "network_url",
                            if (localIp != null) "http://$localIp:$httpPort" else ""
                        )
                        put("local_url", "http://localhost:$httpPort")
                    }
                )
            }

            // ------------------------------------------------ pairing
            path == "/pairing/request" && method == Method.POST -> {
                val body = getRequestBodyJson(session)
                val deviceId = body.optString("device_id", "").trim()
                val deviceName = DeviceIdentity.normalizeName(
                    body.optString("device_name", "")
                ) ?: return badRequest("Device name cannot be empty")
                val deviceType = body.optString("device_type", "mobile")
                    .trim().ifBlank { "mobile" }
                val secretHash = body.optString("request_secret_hash", "")
                    .trim().lowercase()
                if (deviceId.isEmpty() ||
                    deviceId in setOf("broadcast", "anonymous", "unknown", "host")
                ) {
                    return badRequest("Invalid device_id")
                }
                if (deviceId == db.getHostDevice().deviceId) {
                    return badRequest("The host device does not pair with itself")
                }
                if (!PairingLogic.isSha256Hex(secretHash)) {
                    return badRequest("request_secret_hash must be a SHA-256 hex digest")
                }
                val status = db.requestPairing(
                    deviceId, deviceName, deviceType, secretHash,
                    session.remoteIpAddress ?: "unknown"
                )
                jsonOk(
                    JSONObject().apply {
                        put("status", status)
                        put("device_id", deviceId)
                        put("device_name", deviceName)
                    }
                )
            }

            path == "/pairing/status" && method == Method.POST -> {
                val body = getRequestBodyJson(session)
                val deviceId = body.optString("device_id", "").trim()
                val secret = body.optString("request_secret", "")
                if (deviceId.isEmpty() || secret.isEmpty()) {
                    return badRequest("device_id and request_secret are required")
                }
                val result = db.checkPairingStatus(deviceId, secret)
                when (result.outcome) {
                    "ok" -> jsonOk(
                        JSONObject().apply {
                            put("status", result.status)
                            put("device_id", deviceId)
                        }
                    )
                    "bad_secret" -> forbidden("Invalid request secret")
                    else -> notFound("No pairing request for this device")
                }
            }

            path == "/pairing/claim" && method == Method.POST -> {
                val body = getRequestBodyJson(session)
                val deviceId = body.optString("device_id", "").trim()
                val secret = body.optString("request_secret", "")
                if (deviceId.isEmpty() || secret.isEmpty()) {
                    return badRequest("device_id and request_secret are required")
                }
                val result = db.claimPairing(deviceId, secret, session.remoteIpAddress)
                when (result.outcome) {
                    "claimed" -> jsonOk(
                        JSONObject().apply {
                            put("status", PairingLogic.STATUS_APPROVED)
                            put("token", result.token)
                            put("device_id", deviceId)
                            put("device_name", result.deviceName ?: "")
                        }
                    )
                    "already_claimed" -> jsonError(
                        Response.Status.CONFLICT,
                        "Token already claimed; ask the host to revoke and re-pair"
                    )
                    "bad_secret" -> forbidden("Invalid request secret")
                    "not_approved" -> newFixedLengthResponse(
                        Response.Status.FORBIDDEN,
                        "application/json",
                        JSONObject().apply {
                            put("detail", "Pairing is ${result.status ?: "not approved"}")
                            put("status", result.status ?: "")
                            put("device_id", deviceId)
                        }.toString()
                    )
                    else -> notFound("No pairing request for this device")
                }
            }

            path == "/pairing/cancel" && method == Method.POST -> {
                // Guest withdraws its own pending request. Same
                // contract as the desktop backend:
                // POST /api/pairing/cancel {device_id, request_secret}
                val body = getRequestBodyJson(session)
                val deviceId = body.optString("device_id", "").trim()
                val secret = body.optString("request_secret", "")
                if (deviceId.isEmpty() || secret.isEmpty()) {
                    return badRequest("device_id and request_secret are required")
                }
                val result = db.cancelPairing(deviceId, secret)
                when (result.outcome) {
                    "cancelled" -> jsonOk(
                        JSONObject().apply {
                            put("status", "cancelled")
                            put("device_id", deviceId)
                            put("device_name", result.deviceName ?: "")
                        }
                    )
                    "bad_secret" -> forbidden("Invalid request secret")
                    "already_paired" -> jsonError(
                        Response.Status.CONFLICT,
                        "This device is already paired; ask the host to revoke it"
                    )
                    "is_host" -> badRequest("The host device has no pairing request to cancel")
                    else -> notFound("No pairing request for this device")
                }
            }

            path == "/pairing/me" && method == Method.GET -> {
                if (auth == null) {
                    newFixedLengthResponse(
                        Response.Status.UNAUTHORIZED,
                        "application/json",
                        JSONObject().apply {
                            put(
                                "detail",
                                "Pairing required: this device is not approved " +
                                    "by the host yet"
                            )
                            put("pairing_status", JSONObject.NULL)
                        }.toString()
                    )
                } else {
                    jsonOk(auth.toJson())
                }
            }

            path == "/pairing/devices" && method == Method.GET -> {
                val identity = auth!!
                if (!identity.isHostAdmin) {
                    return forbidden("Only the host can view pairing requests")
                }
                val array = JSONArray()
                for (device in db.listPairedDevices()) {
                    array.put(
                        JSONObject().apply {
                            put("device_id", device.deviceId)
                            put("device_name", device.deviceName)
                            put("device_type", device.deviceType)
                            put("status", device.status)
                            put("is_host", device.isHost)
                            put("client_ip", device.clientIp ?: "")
                            put("requested_at", device.requestedAt ?: JSONObject.NULL)
                            put("approved_at", device.approvedAt ?: JSONObject.NULL)
                            put("last_seen", device.lastSeen ?: JSONObject.NULL)
                            put("active", device.active)
                        }
                    )
                }
                jsonOk(array)
            }

            path.startsWith("/pairing/devices/") && method == Method.POST -> {
                val identity = auth!!
                if (!identity.isHostAdmin) {
                    return forbidden("Only the host can manage pairing")
                }
                val rest = path.removePrefix("/pairing/devices/")
                val action = rest.substringAfterLast("/", "")
                val deviceId = URLDecoder.decode(
                    rest.removeSuffix("/$action"), "UTF-8"
                )
                if (deviceId.isEmpty() || action !in setOf("approve", "deny", "revoke")) {
                    return notFound("Pairing action not found")
                }
                val device = db.getPairedDevice(deviceId)
                    ?: return notFound("Device not found")
                if (device.isHost) {
                    return badRequest("The host device cannot be denied or revoked")
                }
                val ok = when (action) {
                    "approve" -> db.approveDevice(deviceId, identity.deviceId)
                    "deny" -> db.denyDevice(deviceId, identity.deviceId)
                    else -> db.revokeDevice(deviceId, identity.deviceId)
                }
                if (!ok) return notFound("Device not found")
                jsonOk(
                    JSONObject().apply {
                        put("status", "ok")
                        put("device_id", deviceId)
                        put(
                            "pairing_status",
                            db.getPairedDevice(deviceId)?.status ?: ""
                        )
                    }
                )
            }

            // ------------------------------------------------ devices
            path == "/devices" && method == Method.GET -> {
                jsonOk(db.getConnectedDevices())
            }

            path == "/devices/heartbeat" && method == Method.POST -> {
                val identity = auth!!
                val body = getRequestBodyJson(session)
                // Identity comes from auth; the body may only update
                // the caller's own name/type.
                val deviceName = DeviceIdentity.normalizeName(
                    body.optString("device_name", "")
                ) ?: identity.deviceName
                val deviceType = body.optString("device_type", identity.deviceType)
                    .trim().ifBlank { identity.deviceType }
                db.recordHeartbeat(
                    identity.deviceId, deviceName, deviceType,
                    session.remoteIpAddress ?: "unknown"
                )
                if (identity.isHost) {
                    DeviceIdentity.setDeviceName(context, deviceName)
                }
                jsonOk(
                    JSONObject().apply {
                        put("status", "ok")
                        put("device_id", identity.deviceId)
                        put("device_name", deviceName)
                    }
                )
            }

            path == "/devices/rename" && method == Method.POST -> {
                val identity = auth!!
                val body = getRequestBodyJson(session)
                val requestedId = body.optString("device_id", "").trim()
                if (requestedId.isNotEmpty() && requestedId != identity.deviceId) {
                    return forbidden("You can only rename your own device")
                }
                val newName = DeviceIdentity.normalizeName(
                    body.optString("new_name", body.optString("device_name", ""))
                ) ?: return badRequest("A valid new_name is required")
                db.renameDevice(identity.deviceId, newName)
                if (identity.isHost) {
                    DeviceIdentity.setDeviceName(context, newName)
                    db.syncHostIdentity()
                }
                jsonOk(
                    JSONObject().apply {
                        put("status", "ok")
                        put("device_id", identity.deviceId)
                        put("new_name", newName)
                    }
                )
            }

            // ------------------------------------------------ transfers
            path == "/transfers" && method == Method.GET -> {
                val identity = auth!!
                val status = session.parameters["status"]?.firstOrNull()
                jsonOk(db.getTransfersForCaller(identity.deviceId, status))
            }

            path == "/transfers/send-client" && method == Method.POST -> {
                handleSendClientUpload(session, auth!!)
            }

            path == "/transfers/download-tcp" && method == Method.POST -> {
                handleDownloadTcp(session, auth!!)
            }

            path.startsWith("/transfers/") &&
                (path.endsWith("/resume") || path.endsWith("/retry")) &&
                method == Method.POST -> {
                val identity = auth!!
                val transferId = URLDecoder.decode(
                    path.removePrefix("/transfers/")
                        .removeSuffix("/resume").removeSuffix("/retry"),
                    "UTF-8"
                )
                handleResumeTransfer(session, identity, transferId)
            }

            path.startsWith("/transfers/") && method == Method.GET -> {
                val identity = auth!!
                val id = URLDecoder.decode(path.removePrefix("/transfers/"), "UTF-8")
                val detail = db.getTransferDetailForCaller(id, identity.deviceId)
                // 404 for non-parties too: no existence leak.
                if (detail != null) jsonOk(detail) else notFound("Transfer not found")
            }

            path.startsWith("/transfers/") && method == Method.DELETE -> {
                val identity = auth!!
                val id = URLDecoder.decode(path.removePrefix("/transfers/"), "UTF-8")
                val result = db.deleteTransferForCaller(id, identity.deviceId)
                if (!result.found) {
                    notFound("Transfer not found")
                } else {
                    purgePhysicalFileIfOrphaned(result)
                    jsonOk(
                        JSONObject().apply {
                            put("status", "ok")
                            put("purged", result.purged)
                            put(
                                "message",
                                if (result.purged) {
                                    "Transfer removed for everyone"
                                } else {
                                    "Removed from your history"
                                }
                            )
                        }
                    )
                }
            }

            path == "/transfers" && method == Method.DELETE -> {
                val identity = auth!!
                val purgedFiles = db.clearTransfersForCaller(identity.deviceId)
                purgedFiles.forEach { purgePhysicalFileIfOrphaned(it) }
                jsonOk(
                    JSONObject().apply {
                        put("status", "ok")
                        put("purged_files", JSONArray(purgedFiles))
                        put("message", "Your transfer history cleared")
                    }
                )
            }

            // ------------------------------------------------ files
            path == "/files" && method == Method.GET -> {
                jsonOk(listFilesForCaller(auth!!))
            }

            path.startsWith("/files/") && path.endsWith("/download") &&
                method == Method.GET -> {
                val identity = auth!!
                val segment = URLDecoder.decode(
                    path.removePrefix("/files/").removeSuffix("/download"), "UTF-8"
                )
                handleFileDownload(identity, segment)
            }

            path.startsWith("/files/") && method == Method.DELETE -> {
                val identity = auth!!
                val segment = URLDecoder.decode(
                    path.removePrefix("/files/"), "UTF-8"
                )
                handleFileDelete(identity, segment)
            }

            path == "/files" && method == Method.DELETE -> {
                val identity = auth!!
                val purgedFiles = db.clearTransfersForCaller(identity.deviceId)
                purgedFiles.forEach { purgePhysicalFileIfOrphaned(it) }
                jsonOk(
                    JSONObject().apply {
                        put("status", "ok")
                        put("purged_files", JSONArray(purgedFiles))
                        put("message", "Your files cleared")
                    }
                )
            }

            // ------------------------------------------------ activity
            path == "/activity" && method == Method.GET -> {
                val identity = auth!!
                val limit = session.parameters["limit"]?.firstOrNull()
                    ?.toIntOrNull()?.coerceIn(1, 500) ?: 50
                jsonOk(
                    db.getActivityLogsForCaller(
                        identity.deviceId, identity.isHostAdmin, limit
                    )
                )
            }

            path == "/activity" && method == Method.DELETE -> {
                val identity = auth!!
                if (!identity.isHostAdmin) {
                    return forbidden("Only the host can clear activity logs")
                }
                db.clearActivityLogs()
                jsonOk(
                    JSONObject().apply {
                        put("status", "ok")
                        put("message", "All activity logs cleared")
                    }
                )
            }

            // ------------------------------------------------ security
            path == "/security/status" && method == Method.GET -> {
                val identity = auth!!
                jsonOk(
                    JSONObject().apply {
                        put("cipher_suite", "AES-256-GCM")
                        put("key_exchange", "X25519-HKDF-SHA256")
                        put("hash_algorithm", "SHA-256")
                        put("nonce_length_bytes", 12)
                        put("tag_length_bytes", 16)
                        put("sha256_integrity_enforced", true)
                        put("resumable_verification_enforced", true)
                        put("tcp_port", tcpPort)
                        put("aead_tag_size_bits", 128)
                        put("status", "active")
                        put("active_sessions_count", db.getDistinctSessionKeyCount())
                        put("total_authenticated_chunks", db.getTotalChunkCount())
                        // Audit trail is host-admin only.
                        put(
                            "audit_logs",
                            if (identity.isHostAdmin) {
                                db.getSecurityAuditLogs(50)
                            } else {
                                JSONArray()
                            }
                        )
                    }
                )
            }

            // ------------------------------------------------ settings
            path == "/settings" && method == Method.GET -> {
                jsonOk(settingsJson())
            }

            path == "/settings" && method == Method.POST -> {
                val identity = auth!!
                if (!identity.isHostAdmin) {
                    return forbidden("Only the host can change server settings")
                }
                // Persist the settings Android honours (chunk_size,
                // max_clients, socket_timeout) and return the
                // effective values. Fixed fields (ports, storage
                // paths, cipher) in the body are ignored, so the
                // response shows what is really in effect.
                val body = getRequestBodyJson(session)
                fun intField(name: String): Int? =
                    if (body.has(name) && !body.isNull(name)) {
                        body.optInt(name, Int.MIN_VALUE)
                            .takeIf { it != Int.MIN_VALUE }
                    } else {
                        null
                    }
                HostSettings.update(
                    context,
                    chunkSize = intField("chunk_size"),
                    maxClients = intField("max_clients"),
                    socketTimeoutSeconds = intField("socket_timeout")
                )
                jsonOk(
                    JSONObject().apply {
                        put("message", "Settings updated")
                        put("settings", settingsJson())
                    }
                )
            }

            else -> notFound("API route not found: $path")
        }
    }

    /**
     * Effective host settings. chunk_size / max_clients /
     * socket_timeout are the persisted, honoured values; the rest are
     * fixed on Android (ports are wired through the app, storage is
     * app-private) and are reported as-is, listed in fixed_fields so
     * clients can tell editable from fixed.
     */
    private fun settingsJson(): JSONObject {
        val settings = HostSettings.load(context)
        return JSONObject().apply {
            put("http_port", httpPort)
            put("tcp_port", tcpPort)
            put("chunk_size", settings.chunkSize)
            put("max_clients", settings.maxClients)
            put("socket_timeout", settings.socketTimeoutSeconds)
            put("cipher_suite", "AES-256-GCM")
            put("key_exchange", "X25519-HKDF-SHA256")
            put("uploads_dir", stagingDir.absolutePath)
            put("received_dir", receivedVaultDir.absolutePath)
            put(
                "db_path",
                context.getDatabasePath("atp_transfers.db").absolutePath
            )
            put("device_name", DeviceIdentity.getDeviceName(context))
            put(
                "fixed_fields",
                JSONArray(
                    listOf(
                        "http_port", "tcp_port", "cipher_suite",
                        "key_exchange", "uploads_dir", "received_dir",
                        "db_path"
                    )
                )
            )
        }
    }

    /** Delete the vault file only when no transfer row references it. */
    private fun purgePhysicalFileIfOrphaned(fileName: String) {
        if (db.countTransfersForFile(fileName) == 0) {
            val file = File(receivedVaultDir, File(fileName).name)
            if (file.exists()) file.delete()
            // Per-transfer partials ("<transferId>__<name>.part") and
            // the legacy "<name>.part". Safe here: this only runs
            // when no transfer row references the filename any more.
            receivedVaultDir.listFiles()
                ?.filter {
                    it.isFile && PartFiles.isPartFileFor(it.name, fileName)
                }
                ?.forEach { it.delete() }
        }
    }

    private fun purgePhysicalFileIfOrphaned(result: AtpDatabase.DeleteResult) {
        if (result.purged && result.fileName != null) {
            purgePhysicalFileIfOrphaned(result.fileName)
        }
    }

    /**
     * Upload via the internal TCP client. Sender is the authenticated
     * caller: the internal client authenticates over loopback with the
     * caller's own token (host admin uses the loopback host identity),
     * and passes the explicit target/broadcast metadata — no post-hoc
     * UPDATE of sender/target after the fact.
     */
    private fun handleSendClientUpload(session: IHTTPSession, identity: AuthIdentity): Response {
        val files = HashMap<String, String>()
        session.parseBody(files)
        val parms = session.parameters

        val broadcast = parms["broadcast"]?.firstOrNull()
            ?.let { it.equals("true", ignoreCase = true) || it == "1" } ?: false
        val targetDeviceId = parms["target_device_id"]?.firstOrNull()
            ?.trim()?.ifBlank { null }
        if (!broadcast && targetDeviceId == null) {
            return badRequest("Choose a recipient or explicit broadcast")
        }
        // Validate before staging/transferring anything.
        val recipients = db.resolveRecipients(identity.deviceId, targetDeviceId, broadcast)
            ?: return badRequest("Recipient is not an approved paired device")
        if (broadcast && recipients.isEmpty()) {
            return badRequest("No online recipients for broadcast")
        }

        val tempFilePath = files["file"] ?: files.values.firstOrNull()
            ?: return badRequest("No file provided in form")

        val originalFilename = parms["file"]?.firstOrNull() ?: "uploaded_file.bin"
        val cleanName = File(originalFilename).name.ifBlank { "uploaded_file.bin" }
        val transferId = UUID.randomUUID().toString()
        // Unique staging name: concurrent same-name uploads cannot
        // collide, and resume can find this transfer's source file.
        val stagedFile = File(stagingDir, "${transferId}__$cleanName")
        File(tempFilePath).copyTo(stagedFile, overwrite = true)

        val simulateDrop = parms["simulate_drop_after_chunks"]?.firstOrNull()
            ?.toIntOrNull()

        val client = AtpTcpClient(
            "127.0.0.1", tcpPort,
            socketTimeoutMs = HostSettings.load(context).socketTimeoutSeconds * 1000
        )
        return try {
            client.connect()
            client.performHandshake()
            client.authenticate(
                deviceId = identity.deviceId,
                token = bearerToken(session) ?: ""
            )
            val result = client.sendFile(
                file = stagedFile,
                chunkSize = HostSettings.load(context).chunkSize,
                transferId = transferId,
                targetDeviceId = if (broadcast) null else targetDeviceId,
                broadcast = broadcast,
                simulateDropAfterChunks = simulateDrop
            )
            result.put("sender_device_id", identity.deviceId)
            result.put("sender_name", identity.deviceName)
            result.put("target_device_id", if (broadcast) "broadcast" else targetDeviceId)
            result.put(
                "target_name",
                if (broadcast) "Broadcast" else recipients.firstOrNull()?.deviceName ?: ""
            )
            result.put("is_broadcast", broadcast)
            jsonOk(result)
        } catch (e: Exception) {
            Log.e(TAG, "TCP send-client error: ${e.message}", e)
            jsonError(
                Response.Status.INTERNAL_ERROR,
                "TCP error: ${e.message}"
            )
        } finally {
            client.close()
        }
    }

    private fun handleResumeTransfer(
        session: IHTTPSession,
        identity: AuthIdentity,
        transferId: String
    ): Response {
        val senderId = db.getTransferSenderId(transferId)
        if (senderId == null || !db.isTransferParty(transferId, identity.deviceId)) {
            return notFound("Transfer not found")
        }
        if (senderId != identity.deviceId) {
            return forbidden("Only the sender can resume this transfer")
        }
        val fileName = db.getTransferFileName(transferId)
            ?: return notFound("Transfer not found")
        val stagedFile = stagingDir.listFiles()
            ?.firstOrNull { it.name == "${transferId}__$fileName" }
            ?: File(stagingDir, fileName).takeIf { it.exists() }
            ?: return badRequest(
                "Source file $fileName no longer in client staging for resume"
            )
        val (targetDeviceId, isBroadcast) = db.getTransferTarget(transferId)
            ?: Pair("broadcast", true)

        val client = AtpTcpClient(
            "127.0.0.1", tcpPort,
            socketTimeoutMs = HostSettings.load(context).socketTimeoutSeconds * 1000
        )
        return try {
            client.connect()
            client.performHandshake()
            client.authenticate(
                deviceId = identity.deviceId,
                token = bearerToken(session) ?: ""
            )
            val result = client.sendFile(
                file = stagedFile,
                chunkSize = HostSettings.load(context).chunkSize,
                transferId = transferId,
                targetDeviceId = if (isBroadcast) null else targetDeviceId,
                broadcast = isBroadcast
            )
            jsonOk(
                JSONObject().apply {
                    put("message", "Transfer resumed successfully")
                    put("result", result)
                    db.getTransferDetailForCaller(transferId, identity.deviceId)
                        ?.let { put("transfer", it) }
                }
            )
        } catch (e: Exception) {
            Log.e(TAG, "TCP resume error: ${e.message}", e)
            jsonError(Response.Status.INTERNAL_ERROR, "Resume failed: ${e.message}")
        } finally {
            client.close()
        }
    }

    /**
     * End-to-end TCP download (party only). The TCP server marks the
     * recipient delivered; the bytes land in staging/client_downloads
     * with a unique name, mirroring the desktop endpoint's shape.
     */
    private fun handleDownloadTcp(session: IHTTPSession, identity: AuthIdentity): Response {
        val parms = session.parameters
        var filename = parms["filename"]?.firstOrNull()
        var transferId = parms["transfer_id"]?.firstOrNull()
        if (filename.isNullOrBlank() && transferId.isNullOrBlank()) {
            // Also accept a JSON body.
            val body = getRequestBodyJson(session)
            filename = body.optString("filename", "").ifBlank { null }
            transferId = body.optString("transfer_id", "").ifBlank { null }
        }
        if (filename.isNullOrBlank() && transferId.isNullOrBlank()) {
            return badRequest("filename or transfer_id is required")
        }
        // ACL pre-check so non-parties get a clean 404.
        val accessibleId = when {
            !transferId.isNullOrBlank() ->
                transferId.takeIf { db.isTransferParty(it, identity.deviceId) }
            else -> db.findLatestAccessibleTransferByFilename(
                File(filename!!).name, identity.deviceId
            )
        }
        val syntheticHostFile = accessibleId == null && identity.isHostAdmin &&
            !filename.isNullOrBlank() &&
            File(filename).name !in db.getFileNamesWithTransfers()
        if (accessibleId == null && !syntheticHostFile) {
            return notFound("File not found in vault")
        }

        val cleanName = File(
            filename ?: db.getTransferFileName(accessibleId!!) ?: "download.bin"
        ).name
        val downloadsDir = File(stagingDir, "client_downloads").apply {
            if (!exists()) mkdirs()
        }
        val destFile = File(
            downloadsDir, "${UUID.randomUUID()}__tcp_downloaded_$cleanName"
        )

        val client = AtpTcpClient(
            "127.0.0.1", tcpPort,
            socketTimeoutMs = HostSettings.load(context).socketTimeoutSeconds * 1000
        )
        return try {
            client.connect()
            client.performHandshake()
            client.authenticate(
                deviceId = identity.deviceId,
                token = bearerToken(session) ?: ""
            )
            val result = client.downloadFile(
                filename = cleanName,
                transferId = accessibleId,
                outputFile = destFile
            )
            jsonOk(
                JSONObject().apply {
                    put(
                        "message",
                        "TCP Download succeeded with verified AEAD and SHA-256"
                    )
                    put("result", result)
                    put("saved_to", destFile.absolutePath)
                }
            )
        } catch (e: Exception) {
            Log.e(TAG, "TCP download error: ${e.message}", e)
            jsonError(
                Response.Status.INTERNAL_ERROR,
                "TCP Download failed: ${e.message}"
            )
        } finally {
            client.close()
        }
    }

    /**
     * Files for the caller: completed transfers they are a party to,
     * newest first, plus (host admin only) vault files with no
     * transfer row as synthetic host-only entries.
     */
    private fun listFilesForCaller(identity: AuthIdentity): JSONArray {
        val files = db.getCompletedFilesForCaller(identity.deviceId)
        val dateFormat = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.US)
        val result = mutableListOf<JSONObject>()

        for (i in 0 until files.length()) {
            val entry = files.getJSONObject(i)
            val vaultFile = File(receivedVaultDir, File(entry.optString("name")).name)
            if (vaultFile.exists() && vaultFile.isFile) {
                entry.put("size", vaultFile.length())
                entry.put("received_at", dateFormat.format(Date(vaultFile.lastModified())))
            }
            result.add(entry)
        }

        if (identity.isHostAdmin) {
            val knownNames = db.getFileNamesWithTransfers()
            val host = db.getHostDevice()
            receivedVaultDir.listFiles()
                ?.filter { it.isFile && !PartFiles.isPartFile(it.name) && it.name !in knownNames }
                ?.forEach { file ->
                    result.add(
                        JSONObject().apply {
                            put("name", file.name)
                            put("size", file.length())
                            put("transfer_id", "vault:" + file.name)
                            put(
                                "sha256_hash",
                                db.getFileSha256(file.name)
                                    ?: AtpCrypto.computeSha256File(file)
                            )
                            put("sender_device_id", host.deviceId)
                            put("sender_name", host.deviceName)
                            put("target_device_id", host.deviceId)
                            put("target_name", host.deviceName)
                            put("is_broadcast", false)
                            put("recipients", JSONArray())
                            put("delivery_status", PairingLogic.RECIPIENT_DELIVERED)
                            put("verified", true)
                            put(
                                "received_at",
                                dateFormat.format(Date(file.lastModified()))
                            )
                        }
                    )
                }
        }

        result.sortByDescending { it.optString("received_at") }
        val array = JSONArray()
        result.forEach { array.put(it) }
        return array
    }

    /**
     * Resolve a /files/{segment} reference: a transfer_id the caller
     * is a party to, else a filename whose latest accessible transfer
     * is theirs, else (host only) a synthetic vault file.
     * Returns (transferId?, fileName) or null for 404.
     */
    private fun resolveFileReference(
        identity: AuthIdentity,
        segment: String
    ): Pair<String?, String>? {
        if (db.isTransferParty(segment, identity.deviceId)) {
            val fileName = db.getTransferFileName(segment) ?: return null
            return Pair(segment, fileName)
        }
        val cleanName = File(segment.removePrefix("vault:")).name
        db.findLatestAccessibleTransferByFilename(cleanName, identity.deviceId)
            ?.let { return Pair(it, cleanName) }
        if (identity.isHostAdmin &&
            cleanName !in db.getFileNamesWithTransfers() &&
            File(receivedVaultDir, cleanName).exists()
        ) {
            return Pair(null, cleanName)
        }
        return null
    }

    private fun handleFileDownload(identity: AuthIdentity, segment: String): Response {
        val (transferId, fileName) = resolveFileReference(identity, segment)
            ?: return notFound("File not found in vault")
        val targetFile = File(receivedVaultDir, File(fileName).name)
        if (!targetFile.exists() || !targetFile.isFile) {
            return notFound("File not found in vault")
        }
        if (transferId != null) {
            db.markRecipientDelivered(transferId, identity.deviceId)
            db.logActivity(
                transferId, "TRANSFER_DOWNLOADED",
                "${identity.deviceName} downloaded ${targetFile.name}",
                "info", identity.deviceId
            )
        }
        val mime = getMimeTypeForFile(targetFile.name)
        val fis = FileInputStream(targetFile)
        val resp = newFixedLengthResponse(Response.Status.OK, mime, fis, targetFile.length())
        resp.addHeader(
            "Content-Disposition",
            "attachment; filename=\"${targetFile.name}\""
        )
        return resp
    }

    private fun handleFileDelete(identity: AuthIdentity, segment: String): Response {
        val (transferId, fileName) = resolveFileReference(identity, segment)
            ?: return notFound("File not found")
        if (transferId == null) {
            // Synthetic host-only vault file: physical delete.
            val file = File(receivedVaultDir, File(fileName).name)
            if (file.exists()) file.delete()
            return jsonOk(
                JSONObject().apply {
                    put("status", "ok")
                    put("purged", true)
                    put("message", "Deleted ${file.name}")
                }
            )
        }
        val result = db.deleteTransferForCaller(transferId, identity.deviceId)
        if (!result.found) return notFound("File not found")
        purgePhysicalFileIfOrphaned(result)
        return jsonOk(
            JSONObject().apply {
                put("status", "ok")
                put("purged", result.purged)
                put(
                    "message",
                    if (result.purged) {
                        "File removed for everyone"
                    } else {
                        "Removed from your history"
                    }
                )
            }
        )
    }

    private fun handleStaticAsset(uri: String): Response {
        var assetPath = "web" + (if (uri == "/" || uri.isEmpty()) "/index.html" else uri)
        if (assetPath.endsWith("/")) assetPath += "index.html"

        return try {
            val stream: InputStream = context.assets.open(assetPath)
            val mime = resolveMimeType(assetPath)
            newChunkedResponse(Response.Status.OK, mime, stream)
        } catch (e: Exception) {
            // SPA routing fallback: return web/index.html
            try {
                val fallbackStream: InputStream = context.assets.open("web/index.html")
                newChunkedResponse(Response.Status.OK, "text/html", fallbackStream)
            } catch (fe: Exception) {
                newFixedLengthResponse(
                    Response.Status.NOT_FOUND, "text/plain", "Asset not found: $uri"
                )
            }
        }
    }

    private fun resolveMimeType(fileName: String): String {
        return when {
            fileName.endsWith(".html") || fileName.endsWith(".htm") -> "text/html"
            fileName.endsWith(".js") -> "application/javascript"
            fileName.endsWith(".css") -> "text/css"
            fileName.endsWith(".svg") -> "image/svg+xml"
            fileName.endsWith(".png") -> "image/png"
            fileName.endsWith(".jpg") || fileName.endsWith(".jpeg") -> "image/jpeg"
            fileName.endsWith(".json") -> "application/json"
            fileName.endsWith(".woff2") -> "font/woff2"
            fileName.endsWith(".woff") -> "font/woff"
            fileName.endsWith(".ttf") -> "font/ttf"
            else -> "application/octet-stream"
        }
    }

    private fun getRequestBodyJson(session: IHTTPSession): JSONObject {
        val map = HashMap<String, String>()
        session.parseBody(map)
        val postData = map["postData"] ?: ""
        return if (postData.isNotEmpty()) {
            try {
                JSONObject(postData)
            } catch (e: Exception) {
                JSONObject()
            }
        } else {
            JSONObject()
        }
    }
}
