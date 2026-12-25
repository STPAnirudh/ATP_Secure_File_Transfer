package com.atp.transfer.server

import android.util.Log
import com.atp.transfer.AtpApplication
import com.atp.transfer.auth.PairingLogic
import com.atp.transfer.crypto.AtpCrypto
import com.atp.transfer.protocol.AtpProtocol
import com.atp.transfer.protocol.PartFiles
import com.atp.transfer.settings.HostSettingsValues
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.AEADBadTagException

class AtpTcpServer(
    val port: Int = 9000,
    val storageDir: File,
    /** Live host settings (chunk size, max clients, socket timeout). */
    val settingsProvider: () -> HostSettingsValues = { HostSettingsValues() }
) {
    companion object {
        private const val TAG = "AtpTcpServer"
    }

    private var serverSocket: ServerSocket? = null
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private var acceptJob: Job? = null

    val isRunning: Boolean
        get() = serverSocket?.isBound == true && serverSocket?.isClosed == false

    private val activeSessions = ConcurrentHashMap<String, ClientSession>()

    val activeConnectionsCount: Int
        get() = activeSessions.size

    val receivedVaultDir: File by lazy {
        val dir = File(storageDir, "received")
        if (!dir.exists()) dir.mkdirs()
        dir
    }

    val stagingDir: File by lazy {
        val dir = File(storageDir, "staging")
        if (!dir.exists()) dir.mkdirs()
        dir
    }

    data class ClientSession(
        val sessionId: String,
        val socket: Socket,
        val clientIp: String,
        var sessionKey: ByteArray? = null,
        val sessionSalt: ByteArray = AtpCrypto.generateSalt(),
        var transferId: String? = null,
        var state: String = "INIT",
        var activeFile: RandomAccessFile? = null,
        var activePartFile: File? = null,
        var expectedSha256: String = "",
        var expectedSize: Long = 0L,
        var cleanFilename: String = "",
        // Set only by a successful AUTH_REQ. The X25519 handshake
        // alone (state HANDSHAKE_DONE) is NOT authentication.
        var authenticatedDeviceId: String? = null,
        var authenticatedName: String? = null,
        var authenticatedIsHost: Boolean = false
    )

    fun start() {
        if (isRunning) return

        try {
            val s = ServerSocket()
            s.reuseAddress = true
            s.bind(InetSocketAddress("0.0.0.0", port))
            serverSocket = s
            Log.i(TAG, "ATP TCP Server started on 0.0.0.0:$port")

            acceptJob = scope.launch {
                while (isActive && !s.isClosed) {
                    try {
                        val clientSocket = s.accept()
                        val settings = settingsProvider()
                        if (activeSessions.size >= settings.maxClients) {
                            // Host-configured connection limit reached.
                            Log.w(TAG, "Rejecting client: max_clients=${settings.maxClients} reached")
                            clientSocket.close()
                            continue
                        }
                        clientSocket.tcpNoDelay = true
                        clientSocket.soTimeout = settings.socketTimeoutSeconds * 1000
                        val sessionId = "sess_${UUID.randomUUID().toString().take(8)}"
                        val clientIp = clientSocket.inetAddress.hostAddress ?: "unknown"

                        val session = ClientSession(sessionId, clientSocket, clientIp)
                        activeSessions[sessionId] = session

                        launch {
                            handleClient(session)
                        }
                    } catch (e: SocketException) {
                        if (!s.isClosed) Log.e(TAG, "Socket accept error: ${e.message}")
                        break
                    } catch (e: Exception) {
                        Log.e(TAG, "Unexpected error accepting client: ${e.message}")
                    }
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to bind ATP TCP Server on port $port: ${e.message}", e)
            throw e
        }
    }

    fun stop() {
        try {
            acceptJob?.cancel()
            serverSocket?.close()
            serverSocket = null

            for ((_, session) in activeSessions) {
                closeSession(session)
            }
            activeSessions.clear()
            Log.i(TAG, "ATP TCP Server stopped")
        } catch (e: Exception) {
            Log.e(TAG, "Error stopping ATP TCP Server: ${e.message}")
        }
    }

    private fun handleClient(session: ClientSession) {
        val socket = session.socket
        val clientIp = session.clientIp
        Log.i(TAG, "[${session.sessionId}] Client connected from $clientIp")

        try {
            val inputStream = BufferedInputStream(socket.getInputStream(), 64 * 1024)
            val outputStream = BufferedOutputStream(socket.getOutputStream(), 64 * 1024)

            while (!socket.isClosed && socket.isConnected) {
                val message = AtpProtocol.readMessage(inputStream)
                processMessage(session, message, inputStream, outputStream)
            }
        } catch (e: AtpProtocol.ProtocolException) {
            Log.e(TAG, "[${session.sessionId}] Protocol violation from $clientIp: ${e.message}")
            AtpApplication.database.logSecurity("PROTOCOL_VIOLATION", clientIp, "REJECTED", e.message ?: "")
        } catch (e: Exception) {
            Log.i(TAG, "[${session.sessionId}] Session ended: ${e.message}")
        } finally {
            closeSession(session)
            activeSessions.remove(session.sessionId)
        }
    }

    private fun processMessage(
        session: ClientSession,
        message: AtpProtocol.Message,
        inputStream: BufferedInputStream,
        outputStream: BufferedOutputStream
    ) {
        val body = message.body
        val clientIp = session.clientIp

        when (message.type) {
            AtpProtocol.MsgType.HANDSHAKE_INIT -> {
                if (body.size < 36) {
                    throw AtpProtocol.ProtocolException("HANDSHAKE_INIT requires 32-byte pub key + 4-byte salt")
                }
                val clientPubBytes = body.copyOfRange(0, 32)
                val clientSalt = body.copyOfRange(32, 36)

                // Generate server keypair
                val serverKeyPair = AtpCrypto.generateKeyPair()
                val combinedSalt = clientSalt + session.sessionSalt

                // Derive 256-bit AES session key via HKDF-SHA256
                session.sessionKey = AtpCrypto.deriveSessionKey(
                    serverKeyPair.privateKey,
                    clientPubBytes,
                    combinedSalt
                )
                session.state = "HANDSHAKE_DONE"

                // Reply: server pub bytes (32) + server salt (4)
                val respBody = serverKeyPair.publicKeyBytes + session.sessionSalt
                AtpProtocol.writeMessage(outputStream, AtpProtocol.MsgType.HANDSHAKE_RESP, respBody)

                val keyFingerprint = AtpCrypto.computeSha256(session.sessionKey!!).take(16)
                AtpApplication.database.logSecurity(
                    "KEY_EXCHANGE_SUCCESS",
                    clientIp,
                    "ESTABLISHED",
                    "X25519 ECDH established. Fingerprint: $keyFingerprint"
                )
            }

            AtpProtocol.MsgType.AUTH_REQ -> {
                // Pairing-token auth. Legacy username/password payloads
                // are rejected: there is no always-authenticated admin.
                val json = try {
                    JSONObject(String(body, Charsets.UTF_8))
                } catch (e: Exception) {
                    JSONObject()
                }
                val deviceId = json.optString("device_id", "")
                val token = json.optString("token", "")
                val db = AtpApplication.database
                val host = db.getHostDevice()

                val identity = when {
                    // Internal loopback client (HTTP send-client running
                    // on this phone as the host): no token, host ID.
                    token.isEmpty() &&
                        PairingLogic.isLoopbackAddress(clientIp) &&
                        (deviceId == "host" || deviceId == host.deviceId) -> host
                    token.isNotEmpty() -> db.authenticateToken(token)
                        ?.takeIf { deviceId.isEmpty() || it.deviceId == deviceId }
                    else -> null
                }

                if (identity == null) {
                    session.authenticatedDeviceId = null
                    session.authenticatedName = null
                    session.authenticatedIsHost = false
                    db.logSecurity(
                        "AUTH_FAILURE", clientIp, "REJECTED",
                        "TCP authentication failed for device_id=$deviceId"
                    )
                    val resp = JSONObject().apply {
                        put("authenticated", false)
                        put(
                            "error",
                            "Not paired: request access and wait for host approval"
                        )
                    }
                    AtpProtocol.writeMessage(
                        outputStream, AtpProtocol.MsgType.AUTH_RESP,
                        resp.toString().toByteArray()
                    )
                } else {
                    session.authenticatedDeviceId = identity.deviceId
                    session.authenticatedName = identity.deviceName
                    session.authenticatedIsHost = identity.isHost
                    if (session.state == "HANDSHAKE_DONE" || session.state == "INIT") {
                        session.state = "AUTHENTICATED"
                    }
                    db.logSecurity(
                        "AUTH_SUCCESS", clientIp, "AUTHENTICATED",
                        "TCP session authenticated as ${identity.deviceName}"
                    )
                    val resp = JSONObject().apply {
                        put("authenticated", true)
                        put("device_id", identity.deviceId)
                        put("device_name", identity.deviceName)
                        put("is_host", identity.isHost)
                        put("role", if (identity.isHost) "host_admin" else "device")
                    }
                    AtpProtocol.writeMessage(
                        outputStream, AtpProtocol.MsgType.AUTH_RESP,
                        resp.toString().toByteArray()
                    )
                }
            }

            AtpProtocol.MsgType.TRANSFER_INIT -> {
                if (session.sessionKey == null) {
                    throw AtpProtocol.ProtocolException("Transfer initiated before handshake")
                }
                val senderId = session.authenticatedDeviceId
                if (senderId == null) {
                    sendError(outputStream, "Authentication required: pair with the host first")
                    return
                }

                val json = JSONObject(String(body, Charsets.UTF_8))
                val transferId = json.getString("transfer_id")
                val filename = File(json.getString("filename")).name
                val fileSize = json.getLong("file_size")
                val totalChunks = json.getInt("total_chunks")
                val sha256Hash = json.getString("sha256_hash")
                val db = AtpApplication.database
                val host = db.getHostDevice()

                // Existing transfer (resume re-init): only its sender
                // may continue it, and the original recipient snapshot
                // is preserved.
                val existingSender = db.getTransferSenderId(transferId)
                if (existingSender != null && existingSender != senderId) {
                    sendError(outputStream, "Transfer belongs to another device")
                    return
                }

                // Recipient selection. Explicit broadcast snapshots the
                // active approved devices; a direct target must be an
                // approved paired device; no target at all (old
                // clients) defaults to sending TO the host.
                val broadcast = json.optBoolean("broadcast", false)
                val requestedTarget = json.optString("target_device_id", "")
                val targetDeviceId: String
                val targetName: String
                val recipients: List<com.atp.transfer.db.AtpDatabase.RecipientSnapshot>
                if (existingSender != null) {
                    val (existingTarget, existingBroadcast) =
                        db.getTransferTarget(transferId) ?: Pair("broadcast", true)
                    targetDeviceId = existingTarget
                    targetName = if (existingBroadcast) "Broadcast" else {
                        db.getPairedDevice(existingTarget)?.deviceName ?: existingTarget
                    }
                    // Broadcast flag ignored on resume; original snapshot stands.
                    recipients = emptyList()
                } else if (broadcast) {
                    val snapshot = db.resolveRecipients(senderId, null, broadcast = true)
                        ?: emptyList()
                    if (snapshot.isEmpty()) {
                        sendError(
                            outputStream,
                            "No online recipients for broadcast"
                        )
                        return
                    }
                    targetDeviceId = "broadcast"
                    targetName = "Broadcast"
                    recipients = snapshot
                } else {
                    val directTarget = requestedTarget.ifBlank { host.deviceId }
                    val resolved = db.resolveRecipients(senderId, directTarget, broadcast = false)
                    if (resolved == null) {
                        sendError(
                            outputStream,
                            "Recipient is not an approved paired device"
                        )
                        return
                    }
                    targetDeviceId = directTarget
                    targetName = resolved.first().deviceName
                    recipients = resolved
                }
                val isBroadcast = targetDeviceId == "broadcast"

                session.transferId = transferId
                session.cleanFilename = filename
                session.expectedSize = fileSize
                session.expectedSha256 = sha256Hash
                session.state = "TRANSFERRING"

                // Per-transfer partial file: same-named concurrent
                // transfers cannot collide, and a resume (same
                // transfer_id) finds its own partial again. A legacy
                // "<filename>.part" from before this scheme is adopted
                // when an existing transfer resumes.
                val partFile = resolvePartFile(
                    transferId, filename, adoptLegacy = existingSender != null
                )
                session.activePartFile = partFile
                session.activeFile = RandomAccessFile(partFile, "rw")

                val keyFingerprint = AtpCrypto.computeSha256(session.sessionKey!!).take(16)
                db.initTransferRecord(
                    transferId = transferId,
                    fileName = filename,
                    fileSize = fileSize,
                    totalChunks = totalChunks,
                    sha256Hash = sha256Hash,
                    clientIp = clientIp,
                    sessionKeyFingerprint = keyFingerprint,
                    direction = "receive",
                    targetDeviceId = targetDeviceId,
                    senderDeviceId = senderId,
                    senderName = session.authenticatedName ?: senderId,
                    targetName = targetName,
                    isBroadcast = isBroadcast,
                    recipients = recipients
                )
                if (existingSender == null) {
                    db.logActivity(
                        transferId, "TRANSFER_STARTED",
                        "${session.authenticatedName} sending $filename to $targetName",
                        "info", senderId
                    )
                }

                val (resumeOffset, completedCount, canResume) =
                    db.getValidatedResumeState(transferId)

                val ack = JSONObject().apply {
                    put("transfer_id", transferId)
                    put("status", "ready")
                    put("resume_offset", if (canResume) resumeOffset else 0L)
                    put("completed_chunks", if (canResume) completedCount else 0)
                }
                AtpProtocol.writeMessage(outputStream, AtpProtocol.MsgType.TRANSFER_ACK, ack.toString().toByteArray())
            }

            AtpProtocol.MsgType.RESUME_REQ -> {
                val senderId = session.authenticatedDeviceId
                if (senderId == null) {
                    sendError(outputStream, "Authentication required: pair with the host first")
                    return
                }
                val json = JSONObject(String(body, Charsets.UTF_8))
                val transferId = json.getString("transfer_id")
                // Resume is sender-only: recipients and third parties
                // cannot continue (or probe) someone else's upload.
                if (AtpApplication.database.getTransferSenderId(transferId) != senderId) {
                    sendError(outputStream, "Transfer not found or not yours to resume")
                    return
                }
                val (resumeOffset, completedCount, canResume) =
                    AtpApplication.database.getValidatedResumeState(transferId)

                session.transferId = transferId
                session.state = "TRANSFERRING"
                session.cleanFilename =
                    AtpApplication.database.getTransferFileName(transferId) ?: session.cleanFilename
                val partFile = resolvePartFile(
                    transferId, session.cleanFilename, adoptLegacy = true
                )
                session.activePartFile = partFile
                if (session.activeFile == null && session.cleanFilename.isNotEmpty()) {
                    session.activeFile = RandomAccessFile(partFile, "rw")
                }

                val resp = JSONObject().apply {
                    put("transfer_id", transferId)
                    put("can_resume", canResume)
                    put("verified_offset", resumeOffset)
                    put("completed_chunks", completedCount)
                }
                AtpProtocol.writeMessage(outputStream, AtpProtocol.MsgType.RESUME_RESP, resp.toString().toByteArray())
            }

            AtpProtocol.MsgType.CHUNK_DATA -> {
                val key = session.sessionKey ?: throw AtpProtocol.ProtocolException("No session key for chunk")
                if (session.authenticatedDeviceId == null) {
                    sendError(outputStream, "Authentication required: pair with the host first")
                    return
                }
                val chunk = AtpProtocol.unpackChunkBody(body)
                if (chunk.transferId != session.transferId) {
                    sendError(outputStream, "Chunk does not belong to the active transfer")
                    return
                }

                val plaintext: ByteArray
                try {
                    plaintext = AtpCrypto.decryptChunk(key, chunk.nonce, chunk.ciphertext, chunk.tag)
                } catch (e: AEADBadTagException) {
                    Log.e(TAG, "[${session.sessionId}] AEAD Tag Verification Failed on chunk #${chunk.chunkIndex}")
                    AtpApplication.database.logSecurity(
                        "TAMPERING_DETECTED",
                        clientIp,
                        "REJECTED",
                        "Invalid authentication tag for chunk #${chunk.chunkIndex} in transfer ${chunk.transferId}"
                    )
                    AtpApplication.database.logActivity(
                        chunk.transferId,
                        "TAMPER_DETECTED",
                        "Authentication tag verification failed on chunk #${chunk.chunkIndex}. Dropping connection.",
                        "error",
                        session.authenticatedDeviceId
                    )
                    val err = JSONObject().apply {
                        put("error", "AES-GCM Authentication Tag mismatch. Data tampered.")
                    }
                    AtpProtocol.writeMessage(outputStream, AtpProtocol.MsgType.ERROR, err.toString().toByteArray())
                    throw AtpProtocol.ProtocolException("Cryptographic authentication failure on chunk #${chunk.chunkIndex}")
                }

                // Write verified plaintext to exact byte offset
                val raf = session.activeFile ?: run {
                    val pFile = session.activePartFile ?: resolvePartFile(
                        session.transferId, session.cleanFilename, adoptLegacy = false
                    ).also { session.activePartFile = it }
                    val newRaf = RandomAccessFile(pFile, "rw")
                    session.activeFile = newRaf
                    newRaf
                }

                synchronized(raf) {
                    raf.seek(chunk.byteOffset)
                    raf.write(plaintext)
                }

                val (transferredBytes, completedChunks) =
                    AtpApplication.database.writeVerifiedChunkCheckpoint(
                        chunk.transferId,
                        chunk.chunkIndex,
                        chunk.byteOffset,
                        plaintext.size
                    )

                // Send CHUNK_ACK with (chunkIndex, nextOffset)
                val nextOffset = chunk.byteOffset + plaintext.size
                val ackBytes = AtpProtocol.packChunkAck(chunk.chunkIndex, nextOffset)
                outputStream.write(ackBytes)
                outputStream.flush()
            }

            AtpProtocol.MsgType.COMPLETE -> {
                if (session.authenticatedDeviceId == null) {
                    sendError(outputStream, "Authentication required: pair with the host first")
                    return
                }
                val transferId = session.transferId ?: throw AtpProtocol.ProtocolException("No active transfer to complete")

                // Close partial file
                session.activeFile?.close()
                session.activeFile = null

                val partFile = session.activePartFile ?: resolvePartFile(
                    transferId, session.cleanFilename, adoptLegacy = false
                )
                val finalFile = File(receivedVaultDir, session.cleanFilename)

                if (finalFile.exists()) finalFile.delete()
                val renamed = partFile.renameTo(finalFile)

                if (!renamed && partFile.exists()) {
                    partFile.copyTo(finalFile, overwrite = true)
                    partFile.delete()
                }

                // Validate complete SHA-256
                val computedHash = AtpCrypto.computeSha256File(finalFile)
                val expectedHash = session.expectedSha256.lowercase()
                val isValid = expectedHash.isEmpty() || computedHash.equals(expectedHash, ignoreCase = true)

                if (isValid) {
                    AtpApplication.database.markTransferStatus(transferId, "completed")
                    // Recipients stay pending until they download;
                    // sending to yourself is delivered by definition.
                    session.authenticatedDeviceId?.let { senderId ->
                        AtpApplication.database.markRecipientDelivered(transferId, senderId)
                    }
                    AtpApplication.database.logActivity(
                        transferId,
                        "TRANSFER_COMPLETE",
                        "File ${session.cleanFilename} (${finalFile.length()} B) received and verified via SHA-256",
                        "success",
                        session.authenticatedDeviceId
                    )
                } else {
                    AtpApplication.database.markTransferStatus(transferId, "failed", "SHA-256 digest mismatch")
                    AtpApplication.database.logActivity(
                        transferId,
                        "INTEGRITY_FAILURE",
                        "File ${session.cleanFilename} failed end-to-end checksum verification ($computedHash != $expectedHash)",
                        "error",
                        session.authenticatedDeviceId
                    )
                }

                val resp = JSONObject().apply {
                    put("transfer_id", transferId)
                    put("success", isValid)
                    put("sha256", computedHash)
                    put("message", if (isValid) "File reconstructed and verified successfully" else "SHA-256 mismatch")
                }
                AtpProtocol.writeMessage(outputStream, AtpProtocol.MsgType.COMPLETE, resp.toString().toByteArray())
                session.state = "COMPLETE"
            }

            AtpProtocol.MsgType.DOWNLOAD_INIT -> {
                if (session.sessionKey == null) {
                    throw AtpProtocol.ProtocolException("Handshake required before download")
                }
                val callerId = session.authenticatedDeviceId
                if (callerId == null) {
                    sendError(outputStream, "Authentication required: pair with the host first")
                    return
                }

                val json = JSONObject(String(body, Charsets.UTF_8))
                val requestedTransferId = json.optString("transfer_id", "")
                val rawFilename = json.optString("filename", "")
                val clientOffset = json.optLong("client_offset", 0L)
                val db = AtpApplication.database

                // Resolve to a transfer the caller is a party to.
                // transfer_id wins; filename falls back to the latest
                // accessible transfer with that name. A vault file with
                // no transfer row is host-only.
                var transferId: String? = null
                var cleanFilename = File(rawFilename).name
                if (requestedTransferId.isNotBlank()) {
                    if (db.isTransferParty(requestedTransferId, callerId)) {
                        transferId = requestedTransferId
                        cleanFilename = db.getTransferFileName(requestedTransferId)
                            ?: cleanFilename
                    }
                } else if (cleanFilename.isNotBlank()) {
                    transferId = db.findLatestAccessibleTransferByFilename(
                        cleanFilename, callerId
                    )
                }
                val syntheticHostFile = transferId == null &&
                    cleanFilename.isNotBlank() &&
                    session.authenticatedIsHost &&
                    cleanFilename !in db.getFileNamesWithTransfers()
                if (transferId == null && !syntheticHostFile) {
                    // Same error whether it does not exist or is not
                    // theirs: no existence leak.
                    sendError(outputStream, "File not found in vault")
                    return
                }

                val targetFile = File(receivedVaultDir, cleanFilename)
                if (!targetFile.exists() || !targetFile.isFile) {
                    sendError(outputStream, "File not found in vault")
                    return
                }

                val fileSize = targetFile.length()
                val chunkSize = settingsProvider().chunkSize
                val totalChunks = if (fileSize > 0) {
                    ((fileSize + chunkSize - 1) / chunkSize).toInt()
                } else {
                    0
                }
                val sha256 = AtpCrypto.computeSha256File(targetFile)
                // Chunk framing needs a UUID; for a synthetic host file
                // derive one from the name. No new transfer row is
                // created for a download.
                val framingId = transferId ?: UUID.nameUUIDFromBytes(
                    cleanFilename.toByteArray(Charsets.UTF_8)
                ).toString()

                session.state = "STREAMING_DOWNLOAD"

                val ack = JSONObject().apply {
                    put("transfer_id", framingId)
                    put("filename", cleanFilename)
                    put("file_size", fileSize)
                    put("total_chunks", totalChunks)
                    put("sha256_hash", sha256)
                    put("start_offset", clientOffset)
                }
                AtpProtocol.writeMessage(outputStream, AtpProtocol.MsgType.DOWNLOAD_ACK, ack.toString().toByteArray())

                // Stream chunks
                val startChunk = (clientOffset / chunkSize).toInt()
                var bytesSent = clientOffset

                RandomAccessFile(targetFile, "r").use { raf ->
                    if (clientOffset > 0) raf.seek(clientOffset)
                    val buffer = ByteArray(chunkSize)

                    for (chunkIdx in startChunk until totalChunks) {
                        val bytesRead = raf.read(buffer)
                        if (bytesRead <= 0) break

                        val plaintext = if (bytesRead == chunkSize) buffer else buffer.copyOfRange(0, bytesRead)
                        val byteOffset = bytesSent
                        val nonce = AtpCrypto.generateNonce(chunkIdx, session.sessionSalt)
                        val encrypted = AtpCrypto.encryptChunk(session.sessionKey!!, plaintext, nonce)

                        val chunkPacket = AtpProtocol.packChunk(
                            framingId, chunkIdx, byteOffset, nonce, encrypted.tag, encrypted.ciphertext
                        )
                        outputStream.write(chunkPacket)
                        outputStream.flush()

                        // Await client CHUNK_ACK
                        val ackMsg = AtpProtocol.readMessage(inputStream)
                        if (ackMsg.type != AtpProtocol.MsgType.CHUNK_ACK) {
                            throw AtpProtocol.ProtocolException("Expected CHUNK_ACK during download, got ${ackMsg.type}")
                        }

                        bytesSent += bytesRead
                    }
                }

                // Send COMPLETE, then record delivery for the recipient.
                val comp = JSONObject().apply {
                    put("transfer_id", framingId)
                    put("success", true)
                    put("file_size", fileSize)
                    put("sha256", sha256)
                }
                AtpProtocol.writeMessage(outputStream, AtpProtocol.MsgType.COMPLETE, comp.toString().toByteArray())
                if (transferId != null) {
                    db.markRecipientDelivered(transferId, callerId)
                    db.logActivity(
                        transferId, "TRANSFER_DOWNLOADED",
                        "${session.authenticatedName} downloaded $cleanFilename",
                        "info", callerId
                    )
                }
                session.state = "AUTHENTICATED"
            }

            AtpProtocol.MsgType.PING -> {
                AtpProtocol.writeMessage(outputStream, AtpProtocol.MsgType.PONG, "PONG".toByteArray())
            }

            else -> {
                Log.w(TAG, "Unhandled message type: ${message.type}")
            }
        }
    }

    /**
     * The partial file for a transfer, keyed by transfer_id (see
     * [PartFiles]). With [adoptLegacy], a pre-Phase-3
     * "<filename>.part" is renamed into place so an interrupted
     * transfer from an older build can still resume.
     */
    private fun resolvePartFile(
        transferId: String?,
        filename: String,
        adoptLegacy: Boolean
    ): File {
        val partFile = File(receivedVaultDir, PartFiles.partFileName(transferId, filename))
        if (adoptLegacy && !partFile.exists()) {
            val legacy = File(receivedVaultDir, PartFiles.legacyPartFileName(filename))
            if (legacy.exists()) {
                legacy.renameTo(partFile)
            }
        }
        return partFile
    }

    private fun sendError(outputStream: BufferedOutputStream, message: String) {
        val err = JSONObject().apply { put("error", message) }
        AtpProtocol.writeMessage(
            outputStream, AtpProtocol.MsgType.ERROR, err.toString().toByteArray()
        )
    }

    private fun closeSession(session: ClientSession) {
        try {
            session.activeFile?.close()
            session.activeFile = null
            if (session.transferId != null && session.state == "TRANSFERRING") {
                AtpApplication.database.markTransferStatus(session.transferId!!, "interrupted")
                AtpApplication.database.logActivity(
                    session.transferId,
                    "TRANSFER_INTERRUPTED",
                    "Client disconnected; transfer saved as resumable checkpoint",
                    "warning",
                    session.authenticatedDeviceId
                )
            }
            if (!session.socket.isClosed) {
                session.socket.close()
            }
        } catch (e: Exception) {
            // ignore
        }
    }
}
