package com.atp.transfer.client

import com.atp.transfer.crypto.AtpCrypto
import com.atp.transfer.protocol.AtpProtocol
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.net.InetSocketAddress
import java.net.Socket
import java.util.UUID

/**
 * TCP transfer client.
 *
 * Phase 2: the handshake only establishes the encrypted session — it
 * is NOT authentication. Call [authenticate] with the device's pairing
 * token before sending/downloading, or let [sendFile]/[downloadFile]
 * do it via their auth parameters. For the phone's own internal use
 * (HTTP send-client on loopback) the default identity is the host:
 * device_id "host" with an empty token, which the server only accepts
 * from loopback.
 */
class AtpTcpClient(
    val host: String,
    val port: Int = 9000,
    /** Read timeout; the hosting service passes the host setting. */
    val socketTimeoutMs: Int = 30000
) {
    private var socket: Socket? = null
    private var inputStream: BufferedInputStream? = null
    private var outputStream: BufferedOutputStream? = null
    private var sessionKey: ByteArray? = null
    private val clientSalt = AtpCrypto.generateSalt()

    var authenticatedDeviceId: String? = null
        private set

    fun connect(timeoutMs: Int = 10000) {
        val s = Socket()
        s.tcpNoDelay = true
        s.soTimeout = socketTimeoutMs
        s.connect(InetSocketAddress(host, port), timeoutMs)
        socket = s
        inputStream = BufferedInputStream(s.getInputStream(), 64 * 1024)
        outputStream = BufferedOutputStream(s.getOutputStream(), 64 * 1024)
    }

    fun close() {
        try {
            socket?.close()
        } catch (e: Exception) {
            // ignore
        }
        socket = null
        inputStream = null
        outputStream = null
        authenticatedDeviceId = null
    }

    fun performHandshake(): ByteArray {
        val inStream = inputStream ?: throw IllegalStateException("Not connected")
        val outStream = outputStream ?: throw IllegalStateException("Not connected")

        // 1. Generate client keypair
        val clientKeyPair = AtpCrypto.generateKeyPair()

        // 2. Send HANDSHAKE_INIT: 32 bytes pub + 4 bytes salt
        val payload = clientKeyPair.publicKeyBytes + clientSalt
        AtpProtocol.writeMessage(outStream, AtpProtocol.MsgType.HANDSHAKE_INIT, payload)

        // 3. Receive HANDSHAKE_RESP: 32 bytes server pub + 4 bytes server salt
        val resp = AtpProtocol.readMessage(inStream)
        if (resp.type != AtpProtocol.MsgType.HANDSHAKE_RESP || resp.body.size < 36) {
            throw AtpProtocol.ProtocolException(
                "Handshake failed: expected HANDSHAKE_RESP (>=36 bytes), got ${resp.type}"
            )
        }

        val serverPubBytes = resp.body.copyOfRange(0, 32)
        val serverSalt = resp.body.copyOfRange(32, 36)
        val combinedSalt = clientSalt + serverSalt

        // 4. Derive symmetric 256-bit AES session key via HKDF
        val key = AtpCrypto.deriveSessionKey(
            clientKeyPair.privateKey,
            serverPubBytes,
            combinedSalt
        )
        sessionKey = key
        return key
    }

    /**
     * Authenticate this session as [deviceId] with its pairing [token].
     * Empty token + deviceId "host" (or the host's ID) is the internal
     * loopback identity and is rejected by remote servers.
     */
    fun authenticate(deviceId: String = "host", token: String = ""): JSONObject {
        val inStream = inputStream ?: throw IllegalStateException("Not connected")
        val outStream = outputStream ?: throw IllegalStateException("Not connected")
        if (sessionKey == null) throw IllegalStateException("Must perform handshake prior to auth")

        val payload = JSONObject().apply {
            put("device_id", deviceId)
            put("token", token)
        }
        AtpProtocol.writeMessage(
            outStream, AtpProtocol.MsgType.AUTH_REQ, payload.toString().toByteArray()
        )
        val resp = AtpProtocol.readMessage(inStream)
        if (resp.type != AtpProtocol.MsgType.AUTH_RESP) {
            throw AtpProtocol.ProtocolException("Expected AUTH_RESP, got ${resp.type}")
        }
        val json = JSONObject(String(resp.body, Charsets.UTF_8))
        if (!json.optBoolean("authenticated", false)) {
            throw AtpProtocol.ProtocolException(
                "Authentication failed: ${json.optString("error", "not paired")}"
            )
        }
        authenticatedDeviceId = json.optString("device_id", deviceId)
        return json
    }

    private fun ensureAuthenticated(deviceId: String, token: String) {
        if (authenticatedDeviceId == null) {
            authenticate(deviceId, token)
        }
    }

    fun sendFile(
        file: File,
        transferId: String = UUID.randomUUID().toString(),
        chunkSize: Int = AtpProtocol.DEFAULT_CHUNK_SIZE,
        targetDeviceId: String? = null,
        broadcast: Boolean = false,
        authDeviceId: String = "host",
        authToken: String = "",
        simulateDropAfterChunks: Int? = null,
        onProgress: ((bytesSent: Long, totalBytes: Long, percent: Float) -> Unit)? = null
    ): JSONObject {
        val inStream = inputStream ?: throw IllegalStateException("Not connected")
        val outStream = outputStream ?: throw IllegalStateException("Not connected")
        val key = sessionKey ?: throw IllegalStateException("Must perform handshake prior to transfer")
        ensureAuthenticated(authDeviceId, authToken)

        val fileSize = file.length()
        val totalChunks = if (fileSize > 0) ((fileSize + chunkSize - 1) / chunkSize).toInt() else 1
        val sha256 = AtpCrypto.computeSha256File(file)

        // 1. Send TRANSFER_INIT with explicit recipient metadata. The
        // sender is the authenticated session identity, never a field.
        // The staged file may carry a unique prefix; the wire filename
        // is the original name the caller wants in the vault.
        val wireFilename = wireFilename(file)
        val initJson = JSONObject().apply {
            put("transfer_id", transferId)
            put("filename", wireFilename)
            put("file_size", fileSize)
            put("total_chunks", totalChunks)
            put("sha256_hash", sha256)
            if (broadcast) {
                put("broadcast", true)
            } else if (!targetDeviceId.isNullOrBlank()) {
                put("target_device_id", targetDeviceId)
            }
        }
        AtpProtocol.writeMessage(
            outStream, AtpProtocol.MsgType.TRANSFER_INIT, initJson.toString().toByteArray()
        )

        // 2. Await TRANSFER_ACK
        val ackMsg = AtpProtocol.readMessage(inStream)
        if (ackMsg.type == AtpProtocol.MsgType.ERROR) {
            val errJson = JSONObject(String(ackMsg.body, Charsets.UTF_8))
            throw AtpProtocol.ProtocolException(
                "Server rejected transfer: ${errJson.optString("error")}"
            )
        }
        if (ackMsg.type != AtpProtocol.MsgType.TRANSFER_ACK) {
            throw AtpProtocol.ProtocolException("Expected TRANSFER_ACK, got ${ackMsg.type}")
        }

        val ackJson = JSONObject(String(ackMsg.body, Charsets.UTF_8))
        val resumeOffset = ackJson.optLong("resume_offset", 0L)

        val startChunk = (resumeOffset / chunkSize).toInt()
        var bytesTransferred = resumeOffset
        var chunksTransmitted = 0

        onProgress?.invoke(
            bytesTransferred, fileSize,
            if (fileSize > 0) (bytesTransferred.toFloat() / fileSize) * 100f else 100f
        )

        // 3. Stream encrypted chunks
        RandomAccessFile(file, "r").use { raf ->
            if (resumeOffset > 0) raf.seek(resumeOffset)
            val buffer = ByteArray(chunkSize)

            for (chunkIdx in startChunk until totalChunks) {
                val bytesRead = raf.read(buffer)
                if (bytesRead <= 0) break

                val plaintext = if (bytesRead == chunkSize) buffer else buffer.copyOfRange(0, bytesRead)
                val byteOffset = bytesTransferred
                val nonce = AtpCrypto.generateNonce(chunkIdx, clientSalt)
                val encrypted = AtpCrypto.encryptChunk(key, plaintext, nonce)

                val chunkPacket = AtpProtocol.packChunk(
                    transferId, chunkIdx, byteOffset, nonce, encrypted.tag, encrypted.ciphertext
                )
                outStream.write(chunkPacket)
                outStream.flush()

                // Await CHUNK_ACK
                val chunkAckMsg = AtpProtocol.readMessage(inStream)
                if (chunkAckMsg.type == AtpProtocol.MsgType.ERROR) {
                    val errJson = JSONObject(String(chunkAckMsg.body, Charsets.UTF_8))
                    throw AtpProtocol.ProtocolException(
                        "Server error during chunk: ${errJson.optString("error")}"
                    )
                }
                if (chunkAckMsg.type != AtpProtocol.MsgType.CHUNK_ACK) {
                    throw AtpProtocol.ProtocolException("Expected CHUNK_ACK, got ${chunkAckMsg.type}")
                }

                bytesTransferred += bytesRead
                chunksTransmitted++
                val pct = if (fileSize > 0) (bytesTransferred.toFloat() / fileSize) * 100f else 100f
                onProgress?.invoke(bytesTransferred, fileSize, pct)

                if (simulateDropAfterChunks != null &&
                    chunksTransmitted >= simulateDropAfterChunks
                ) {
                    // Test hook mirroring the desktop client: drop the
                    // connection mid-transfer so resume can be exercised.
                    close()
                    throw AtpProtocol.ProtocolException(
                        "Simulated connection drop after $chunksTransmitted chunks"
                    )
                }
            }
        }

        // 4. Send COMPLETE
        AtpProtocol.writeMessage(
            outStream, AtpProtocol.MsgType.COMPLETE,
            JSONObject().apply { put("transfer_id", transferId) }.toString().toByteArray()
        )

        // 5. Await COMPLETE response
        val compMsg = AtpProtocol.readMessage(inStream)
        if (compMsg.type != AtpProtocol.MsgType.COMPLETE) {
            throw AtpProtocol.ProtocolException("Expected COMPLETE response, got ${compMsg.type}")
        }

        return JSONObject(String(compMsg.body, Charsets.UTF_8)).apply {
            put("transfer_id", transferId)
            put("filename", wireFilename)
            put("file_size", fileSize)
            put("sha256_hash", sha256)
        }
    }

    /**
     * Download a vault file over TCP. The server checks the
     * authenticated session is a party to the transfer and marks the
     * recipient delivered on completion; no new transfer row is made.
     */
    fun downloadFile(
        filename: String?,
        transferId: String?,
        outputFile: File,
        authDeviceId: String = "host",
        authToken: String = ""
    ): JSONObject {
        val inStream = inputStream ?: throw IllegalStateException("Not connected")
        val outStream = outputStream ?: throw IllegalStateException("Not connected")
        val key = sessionKey ?: throw IllegalStateException("Must perform handshake prior to download")
        ensureAuthenticated(authDeviceId, authToken)

        val initJson = JSONObject().apply {
            if (!filename.isNullOrBlank()) put("filename", filename)
            if (!transferId.isNullOrBlank()) put("transfer_id", transferId)
            put("client_offset", 0L)
        }
        AtpProtocol.writeMessage(
            outStream, AtpProtocol.MsgType.DOWNLOAD_INIT, initJson.toString().toByteArray()
        )

        val ackMsg = AtpProtocol.readMessage(inStream)
        if (ackMsg.type == AtpProtocol.MsgType.ERROR) {
            val errJson = JSONObject(String(ackMsg.body, Charsets.UTF_8))
            throw AtpProtocol.ProtocolException(
                "Server rejected download: ${errJson.optString("error")}"
            )
        }
        if (ackMsg.type != AtpProtocol.MsgType.DOWNLOAD_ACK) {
            throw AtpProtocol.ProtocolException("Expected DOWNLOAD_ACK, got ${ackMsg.type}")
        }
        val ackJson = JSONObject(String(ackMsg.body, Charsets.UTF_8))
        val serverTransferId = ackJson.optString("transfer_id")
        val totalChunks = ackJson.optInt("total_chunks", 0)
        val expectedSha256 = ackJson.optString("sha256_hash", "")

        outputFile.parentFile?.mkdirs()
        RandomAccessFile(outputFile, "rw").use { raf ->
            raf.setLength(0)
            var receivedChunks = 0
            while (receivedChunks < totalChunks) {
                val msg = AtpProtocol.readMessage(inStream)
                if (msg.type == AtpProtocol.MsgType.COMPLETE) break
                if (msg.type != AtpProtocol.MsgType.CHUNK_DATA) {
                    throw AtpProtocol.ProtocolException(
                        "Expected CHUNK_DATA during download, got ${msg.type}"
                    )
                }
                val chunk = AtpProtocol.unpackChunkBody(msg.body)
                val plaintext = AtpCrypto.decryptChunk(
                    key, chunk.nonce, chunk.ciphertext, chunk.tag
                )
                raf.seek(chunk.byteOffset)
                raf.write(plaintext)
                receivedChunks++

                val ackBytes = AtpProtocol.packChunkAck(
                    chunk.chunkIndex, chunk.byteOffset + plaintext.size
                )
                outStream.write(ackBytes)
                outStream.flush()
            }
            if (receivedChunks >= totalChunks) {
                val compMsg = AtpProtocol.readMessage(inStream)
                if (compMsg.type != AtpProtocol.MsgType.COMPLETE) {
                    throw AtpProtocol.ProtocolException(
                        "Expected COMPLETE after download, got ${compMsg.type}"
                    )
                }
            }
        }

        val computedSha256 = AtpCrypto.computeSha256File(outputFile)
        if (expectedSha256.isNotEmpty() &&
            !computedSha256.equals(expectedSha256, ignoreCase = true)
        ) {
            throw AtpProtocol.ProtocolException("Downloaded file SHA-256 mismatch")
        }

        return JSONObject().apply {
            put("transfer_id", serverTransferId)
            put("filename", ackJson.optString("filename", filename ?: outputFile.name))
            put("file_size", outputFile.length())
            put("sha256_hash", computedSha256)
            put("success", true)
        }
    }

    companion object {
        /**
         * Staging files are stored as `<transferId>__<originalName>` so
         * concurrent uploads of the same name cannot collide; the wire
         * (vault) filename is the original name after the prefix.
         */
        fun wireFilename(stagedFile: File): String {
            val name = stagedFile.name
            val separator = name.indexOf("__")
            if (separator > 0) {
                val prefix = name.substring(0, separator)
                try {
                    UUID.fromString(prefix)
                    return name.substring(separator + 2)
                } catch (e: IllegalArgumentException) {
                    // Not a staging prefix; use the name as-is.
                }
            }
            return name
        }
    }
}
