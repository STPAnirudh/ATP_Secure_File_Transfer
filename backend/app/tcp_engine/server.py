import asyncio
import os
import struct
import json
import logging
import socket
import uuid
from typing import Dict, Optional
from backend.app.config import TCP_HOST, TCP_PORT, SOCKET_TIMEOUT, MAX_CONCURRENT_CLIENTS, DEFAULT_CHUNK_SIZE, RECEIVED_DIR
from backend.app.tcp_engine.protocol import ProtocolEngine, MsgType, ProtocolError
from backend.app.tcp_engine.crypto import CryptographyEngine, InvalidTag
from backend.app.tcp_engine.storage import StorageManager
from backend.app.database import get_db, log_activity, log_security, ensure_initialized
from backend.app.auth import (
    active_approved_devices,
    can_access,
    get_approved_device,
    get_host_row,
    get_transfer,
    is_sender,
    mark_delivered,
    party_transfer_filter,
    resolve_tcp_identity,
    touch_presence,
)

logger = logging.getLogger("atp_tcp_server")
logging.basicConfig(level=logging.INFO)

class ClientSession:
    def __init__(self, reader: asyncio.StreamReader, writer: asyncio.StreamWriter,
                 client_ip: str, client_host: Optional[str] = None):
        self.reader = reader
        self.writer = writer
        self.client_ip = client_ip
        self.client_host = client_host
        # INIT -> HANDSHAKE_DONE (key exchange only, NOT authenticated)
        #      -> AUTHENTICATED -> TRANSFERRING / STREAMING_DOWNLOAD
        self.state = "INIT"
        self.session_key: Optional[bytes] = None
        self.session_salt: bytes = os.urandom(4)
        self.transfer_id: Optional[str] = None
        self.download_transfer_id: Optional[str] = None
        self.ephemeral_priv = None
        self.ephemeral_pub_bytes = None
        self.authenticated = False
        self.identity: Optional[dict] = None
        self.username = "anonymous"
        self.role = "guest"

class TcpTransferServer:
    def __init__(self, host: str = TCP_HOST, port: int = TCP_PORT):
        self.host = host
        self.port = port
        self.server: Optional[asyncio.Server] = None
        self.active_sessions: Dict[str, ClientSession] = {}
        self.is_running = False

    async def start(self):
        """Starts the multi-client TCP socket server."""
        ensure_initialized()
        self.server = await asyncio.start_server(
            self.handle_client,
            self.host,
            self.port,
            limit=2 * 1024 * 1024  # 2 MB buffer limit
        )
        self.is_running = True
        logger.info(f"ATP TCP Server listening on {self.host}:{self.port}")

    async def stop(self):
        """Stops the TCP server and cleanly closes all client sessions."""
        if self.server:
            self.server.close()
            try:
                await self.server.wait_closed()
            except Exception:
                pass
            for session in list(self.active_sessions.values()):
                try:
                    if session.writer and not session.writer.is_closing():
                        session.writer.close()
                except Exception:
                    pass
            self.active_sessions.clear()
            self.is_running = False
            logger.info("ATP TCP Server stopped.")

    async def handle_client(self, reader: asyncio.StreamReader, writer: asyncio.StreamWriter):
        peer = writer.get_extra_info("peername")
        client_ip = f"{peer[0]}:{peer[1]}" if peer else "unknown"
        client_host = peer[0] if peer else None

        # Optimize socket for low-latency transmission
        raw_sock = writer.get_extra_info("socket")
        if raw_sock:
            try:
                raw_sock.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
            except Exception:
                pass

        session = ClientSession(reader, writer, client_ip, client_host)
        session_id = f"sess_{os.urandom(6).hex()}"
        self.active_sessions[session_id] = session

        logger.info(f"[{session_id}] New client connected from {client_ip}")

        try:
            while True:
                # Read next message with timeout
                try:
                    msg_type, body = await asyncio.wait_for(
                        ProtocolEngine.read_message_async(reader),
                        timeout=SOCKET_TIMEOUT
                    )
                except asyncio.TimeoutError:
                    logger.warning(f"[{session_id}] Connection timed out")
                    break
                except EOFError:
                    logger.info(f"[{session_id}] Client disconnected cleanly")
                    break

                # Dispatch message
                await self.process_message(session, msg_type, body)

        except ProtocolError as pe:
            logger.error(f"[{session_id}] Protocol violation: {pe}")
            log_security("PROTOCOL_VIOLATION", client_ip, "REJECTED", str(pe))
            try:
                err_resp = ProtocolEngine.pack_json(MsgType.ERROR, {"error": str(pe)})
                writer.write(err_resp)
                await writer.drain()
            except Exception:
                pass
        except Exception as e:
            logger.exception(f"[{session_id}] Unexpected error: {e}")
        finally:
            # Mark active upload transfer as interrupted if not completed.
            # Downloads never create/mark transfer rows.
            if session.transfer_id:
                conn = get_db()
                cursor = conn.cursor()
                cursor.execute(
                    "UPDATE transfers SET status = 'interrupted' WHERE id = ? AND status = 'in_progress'",
                    (session.transfer_id,)
                )
                interrupted = cursor.rowcount > 0
                conn.commit()
                conn.close()
                if interrupted:
                    log_activity(
                        session.transfer_id,
                        "TRANSFER_INTERRUPTED",
                        "Client disconnected; transfer saved as resumable checkpoint",
                        "warning",
                        actor_device_id=session.identity["device_id"]
                        if session.identity else None,
                    )

            self.active_sessions.pop(session_id, None)
            try:
                if not writer.is_closing():
                    writer.close()
                    await writer.wait_closed()
            except Exception:
                pass
            logger.info(f"[{session_id}] Session closed")

    async def _send_error(self, session: ClientSession, message: str):
        session.writer.write(
            ProtocolEngine.pack_json(MsgType.ERROR, {"error": message})
        )
        await session.writer.drain()

    async def process_message(self, session: ClientSession, msg_type: MsgType, body: bytes):
        writer = session.writer

        # 1. Handshake Initiation (key exchange only; NOT authentication)
        if msg_type == MsgType.HANDSHAKE_INIT:
            if len(body) < 36:
                raise ProtocolError("HANDSHAKE_INIT requires 32-byte public key + 4-byte salt")

            client_pub_bytes = body[:32]
            client_salt = body[32:36]

            # Generate server keypair
            server_priv, server_pub_bytes = CryptographyEngine.generate_keypair()
            combined_salt = client_salt + session.session_salt

            # Derive symmetric AES-256 session key
            session.session_key = CryptographyEngine.derive_session_key(
                server_priv,
                client_pub_bytes,
                salt=combined_salt
            )
            session.state = "HANDSHAKE_DONE"

            # Reply with server public key + server salt
            resp_body = server_pub_bytes + session.session_salt
            writer.write(ProtocolEngine.pack_message(MsgType.HANDSHAKE_RESP, resp_body))
            await writer.drain()

            key_fingerprint = CryptographyEngine.compute_sha256_bytes(session.session_key)[:16]
            log_security(
                "KEY_EXCHANGE_SUCCESS",
                session.client_ip,
                "ESTABLISHED",
                f"X25519 ECDH established. Session key fingerprint: {key_fingerprint}"
            )

        # 1b. Session Authentication: pairing token, or loopback host-local.
        # Legacy username/password payloads are rejected.
        elif msg_type == MsgType.AUTH_REQ:
            if not session.session_key:
                raise ProtocolError("Cannot authenticate before key exchange")

            auth_data = json.loads(body.decode("utf-8"))
            if "username" in auth_data or "password" in auth_data:
                log_security("AUTH_FAILURE", session.client_ip, "REJECTED",
                             "Legacy username/password authentication rejected")
                resp = {
                    "authenticated": False,
                    "error": "Username/password authentication is no longer "
                             "accepted; pair this device with the host",
                }
                writer.write(ProtocolEngine.pack_json(MsgType.AUTH_RESP, resp))
                await writer.drain()
                return

            ensure_initialized()
            conn = get_db()
            try:
                cursor = conn.cursor()
                identity = resolve_tcp_identity(
                    cursor,
                    session.client_host,
                    auth_data.get("device_id"),
                    auth_data.get("token") or "",
                )
                if identity is not None:
                    touch_presence(cursor, identity,
                                   client_ip=session.client_host)
                    conn.commit()
            finally:
                conn.close()

            if identity is not None:
                session.authenticated = True
                session.identity = identity
                session.username = identity["device_name"]
                session.role = "admin" if identity["is_host_admin"] else "user"
                session.state = "AUTHENTICATED"
                log_security(
                    "AUTH_SUCCESS", session.client_ip, "AUTHENTICATED",
                    f"Device {identity['device_name']} ({identity['device_id']}) authenticated",
                )
                resp = {
                    "authenticated": True,
                    "device_id": identity["device_id"],
                    "device_name": identity["device_name"],
                    "device_type": identity["device_type"],
                    "is_host": identity["is_host"],
                    "is_host_admin": identity["is_host_admin"],
                    "role": session.role,
                }
            else:
                session.authenticated = False
                session.identity = None
                log_security("AUTH_FAILURE", session.client_ip, "REJECTED",
                             "Invalid or missing pairing token")
                resp = {
                    "authenticated": False,
                    "error": "Device is not paired/approved by the host",
                }

            writer.write(ProtocolEngine.pack_json(MsgType.AUTH_RESP, resp))
            await writer.drain()

        # 2. Transfer Metadata Initiation (authenticated sessions only)
        elif msg_type == MsgType.TRANSFER_INIT:
            if not session.session_key:
                raise ProtocolError("Cannot initiate transfer before successful handshake")
            if not session.authenticated or session.identity is None:
                await self._send_error(
                    session,
                    "Authentication required: pair this device with the host first",
                )
                return

            meta = json.loads(body.decode("utf-8"))
            transfer_id = meta["transfer_id"]
            filename = meta["filename"]
            file_size = meta["file_size"]
            total_chunks = meta["total_chunks"]
            sha256_hash = meta["sha256_hash"]
            sender = session.identity

            ensure_initialized()
            conn = get_db()
            try:
                cursor = conn.cursor()
                existing = get_transfer(cursor, transfer_id)
                if existing is not None \
                        and existing["sender_device_id"] not in (
                            sender["device_id"], "anonymous", "unknown", "", None,
                        ):
                    await self._send_error(
                        session, "Transfer belongs to another device"
                    )
                    return

                # Resolve recipient(s): explicit broadcast snapshot, direct
                # approved target, or (old clients) default to the host.
                is_broadcast = bool(meta.get("broadcast")) \
                    or meta.get("target_device_id") == "broadcast"
                if is_broadcast:
                    snapshot = active_approved_devices(
                        cursor, exclude_device_id=sender["device_id"]
                    )
                    if not snapshot:
                        await self._send_error(
                            session, "No online recipients for broadcast"
                        )
                        return
                    target_device_id = "broadcast"
                    target_name = "Broadcast"
                    recipients = [
                        (r["device_id"], r["device_name"]) for r in snapshot
                    ]
                else:
                    target_device_id = meta.get("target_device_id")
                    if not target_device_id:
                        host = get_host_row(cursor)
                        target_device_id = host["device_id"] if host else "host"
                    target = get_approved_device(cursor, target_device_id)
                    if target is None:
                        await self._send_error(
                            session,
                            "Recipient is not an approved paired device",
                        )
                        return
                    target_name = target["device_name"]
                    recipients = [(target["device_id"], target["device_name"])]
            finally:
                conn.close()

            session.transfer_id = transfer_id
            session.state = "TRANSFERRING"

            key_fingerprint = CryptographyEngine.compute_sha256_bytes(session.session_key)[:16]
            StorageManager.init_transfer_record(
                transfer_id, filename, file_size, total_chunks, sha256_hash,
                session.client_ip, key_fingerprint,
                sender_device_id=sender["device_id"],
                sender_name=sender["device_name"],
                target_device_id=target_device_id,
                target_name=target_name,
                is_broadcast=is_broadcast,
                recipients=recipients,
            )

            # Check if partial resume is possible
            verified_offset, completed_count, can_resume = StorageManager.get_validated_resume_state(transfer_id)

            ack_data = {
                "transfer_id": transfer_id,
                "status": "ready",
                "resume_offset": verified_offset if can_resume else 0,
                "completed_chunks": completed_count if can_resume else 0,
                "sender_device_id": sender["device_id"],
                "target_device_id": target_device_id,
                "is_broadcast": is_broadcast,
                "recipients": [
                    {"device_id": rid, "device_name": rname}
                    for rid, rname in recipients
                ],
            }
            writer.write(ProtocolEngine.pack_json(MsgType.TRANSFER_ACK, ack_data))
            await writer.drain()

        # 3. Resume Request Negotiation (sender only)
        elif msg_type == MsgType.RESUME_REQ:
            if not session.session_key:
                raise ProtocolError("Handshake required before resume")

            data = json.loads(body.decode("utf-8"))
            transfer_id = data["transfer_id"]
            claimed_offset = data.get("claimed_offset", 0)

            def _resume_denied(message):
                return {
                    "transfer_id": transfer_id,
                    "can_resume": False,
                    "verified_offset": 0,
                    "completed_chunks": 0,
                    "error": message,
                }

            if not session.authenticated or session.identity is None:
                writer.write(ProtocolEngine.pack_json(
                    MsgType.RESUME_RESP,
                    _resume_denied("Authentication required: pair this device first"),
                ))
                await writer.drain()
                return

            ensure_initialized()
            conn = get_db()
            try:
                cursor = conn.cursor()
                transfer = get_transfer(cursor, transfer_id)
                if transfer is None or not is_sender(transfer, session.identity):
                    writer.write(ProtocolEngine.pack_json(
                        MsgType.RESUME_RESP,
                        _resume_denied("Only the sender can resume this transfer"),
                    ))
                    await writer.drain()
                    return
            finally:
                conn.close()

            # Strictly validate against local SQLite & disk!
            verified_offset, completed_count, can_resume = StorageManager.get_validated_resume_state(transfer_id)
            session.transfer_id = transfer_id
            session.state = "TRANSFERRING"

            resp_data = {
                "transfer_id": transfer_id,
                "can_resume": can_resume,
                "verified_offset": verified_offset,
                "completed_chunks": completed_count
            }

            conn = get_db()
            cursor = conn.cursor()
            cursor.execute(
                "UPDATE transfers SET status = 'in_progress', updated_at = CURRENT_TIMESTAMP WHERE id = ?",
                (transfer_id,)
            )
            conn.commit()
            conn.close()

            log_activity(
                transfer_id,
                "TRANSFER_RESUMED",
                f"Resuming transfer from verified byte offset {verified_offset} (claimed: {claimed_offset})",
                "info",
                actor_device_id=session.identity["device_id"],
            )

            writer.write(ProtocolEngine.pack_json(MsgType.RESUME_RESP, resp_data))
            await writer.drain()

        # 4. Chunk Data Transmission
        elif msg_type == MsgType.CHUNK_DATA:
            if not session.session_key:
                raise ProtocolError("No session key for decrypting chunk")
            if not session.authenticated or session.identity is None:
                await self._send_error(session, "Authentication required")
                return

            transfer_id, chunk_index, byte_offset, nonce, tag, ciphertext = ProtocolEngine.unpack_chunk_body(body)
            if transfer_id != session.transfer_id:
                await self._send_error(
                    session, "Chunk does not belong to this session's transfer"
                )
                return

            # Attempt AES-256-GCM authenticated decryption
            try:
                plaintext = CryptographyEngine.decrypt_chunk(
                    session.session_key,
                    nonce,
                    ciphertext,
                    tag
                )
            except InvalidTag:
                logger.error(f"[{session.client_ip}] AES-GCM Tag Verification Failed on chunk #{chunk_index}")
                log_security(
                    "TAMPERING_DETECTED",
                    session.client_ip,
                    "REJECTED",
                    f"Invalid authentication tag for chunk #{chunk_index} in transfer {transfer_id}. Potential ciphertext tampering."
                )
                log_activity(
                    transfer_id,
                    "TAMPER_DETECTED",
                    f"Authentication tag verification failed on chunk #{chunk_index}. Dropping connection.",
                    "error",
                    actor_device_id=session.identity["device_id"],
                )
                err_resp = ProtocolEngine.pack_json(MsgType.ERROR, {
                    "error": "AES-GCM Authentication Tag mismatch. Data was corrupted or tampered with."
                })
                writer.write(err_resp)
                await writer.drain()
                raise ProtocolError("Cryptographic authentication failure")

            # Write verified plaintext & checkpoint in SQLite
            transferred_bytes, completed_chunks = StorageManager.write_verified_chunk(
                transfer_id, chunk_index, byte_offset, plaintext
            )

            # Send ACK
            ack_body = struct.pack("!IQ", chunk_index, byte_offset + len(plaintext))
            writer.write(ProtocolEngine.pack_message(MsgType.CHUNK_ACK, ack_body))
            await writer.drain()

        # 5. Finalize Transfer
        elif msg_type == MsgType.COMPLETE:
            if not session.authenticated or session.identity is None:
                await self._send_error(session, "Authentication required")
                return
            transfer_id = session.transfer_id
            if not transfer_id:
                raise ProtocolError("No active transfer to complete")

            success, msg = StorageManager.validate_and_finalize_transfer(transfer_id)
            if success:
                # Recipients stay pending until they download, except a
                # recipient who is the sender themself (send-to-self).
                conn = get_db()
                try:
                    cursor = conn.cursor()
                    mark_delivered(cursor, transfer_id,
                                   session.identity["device_id"])
                    conn.commit()
                finally:
                    conn.close()
            resp_data = {
                "transfer_id": transfer_id,
                "success": success,
                "message": msg
            }
            writer.write(ProtocolEngine.pack_json(MsgType.COMPLETE, resp_data))
            await writer.drain()
            session.state = "COMPLETE"
            session.transfer_id = None

        # 6. TCP Encrypted File Download (party only; creates NO transfer row)
        elif msg_type == MsgType.DOWNLOAD_INIT:
            if not session.session_key:
                raise ProtocolError("Handshake required before download")
            if not session.authenticated or session.identity is None:
                await self._send_error(
                    session,
                    "Authentication required: pair this device with the host first",
                )
                return

            data = json.loads(body.decode("utf-8"))
            raw_filename = data.get("filename") or ""
            requested_transfer_id = data.get("transfer_id")
            client_offset = data.get("client_offset", 0)
            identity = session.identity

            ensure_initialized()
            conn = get_db()
            try:
                cursor = conn.cursor()
                transfer = None
                if requested_transfer_id:
                    candidate = get_transfer(cursor, requested_transfer_id)
                    if candidate is not None \
                            and can_access(cursor, candidate, identity):
                        transfer = candidate
                elif raw_filename:
                    fragment, params = party_transfer_filter(identity)
                    cursor.execute(
                        f"""
                        SELECT transfers.* FROM transfers
                        WHERE {fragment}
                          AND transfers.file_name = ?
                          AND transfers.status = 'completed'
                        ORDER BY transfers.created_at DESC, transfers.rowid DESC
                        LIMIT 1
                        """,
                        tuple(params + [os.path.basename(raw_filename)]),
                    )
                    transfer = cursor.fetchone()

                if transfer is not None:
                    clean_filename = os.path.basename(transfer["file_name"])
                    download_transfer_id = transfer["id"]
                elif identity["is_host"] and raw_filename \
                        and not requested_transfer_id:
                    # Vault file without a transfer row: host-only, and the
                    # ephemeral id below is only chunk framing (no DB row).
                    clean_filename = os.path.basename(raw_filename)
                    download_transfer_id = str(uuid.uuid4())
                else:
                    await self._send_error(
                        session, "File not found or not accessible to this device"
                    )
                    return
            finally:
                conn.close()

            target_path = RECEIVED_DIR / clean_filename
            if not target_path.exists() or not target_path.is_file():
                err_resp = ProtocolEngine.pack_json(MsgType.ERROR, {"error": f"File '{clean_filename}' not found in vault"})
                writer.write(err_resp)
                await writer.drain()
                return

            file_size = target_path.stat().st_size
            total_chunks = (file_size + DEFAULT_CHUNK_SIZE - 1) // DEFAULT_CHUNK_SIZE if file_size > 0 else 1
            sha256_hash = CryptographyEngine.compute_sha256_file(str(target_path))
            session.download_transfer_id = download_transfer_id
            session.state = "STREAMING_DOWNLOAD"

            ack_data = {
                "transfer_id": download_transfer_id,
                "filename": clean_filename,
                "file_size": file_size,
                "total_chunks": total_chunks,
                "sha256_hash": sha256_hash,
                "start_offset": client_offset
            }
            writer.write(ProtocolEngine.pack_json(MsgType.DOWNLOAD_ACK, ack_data))
            await writer.drain()

            log_transfer_id = transfer["id"] if transfer is not None else None
            log_activity(log_transfer_id, "DOWNLOAD_START",
                         f"Streaming TCP download of {clean_filename} to {identity['device_name']}",
                         "info", actor_device_id=identity["device_id"])

            start_chunk = client_offset // DEFAULT_CHUNK_SIZE if DEFAULT_CHUNK_SIZE else 0
            bytes_sent = client_offset
            with open(target_path, "rb") as f:
                if client_offset > 0:
                    f.seek(client_offset)

                for chunk_idx in range(start_chunk, total_chunks):
                    plaintext = f.read(DEFAULT_CHUNK_SIZE)
                    if not plaintext and file_size > 0:
                        break

                    byte_offset = bytes_sent
                    nonce = CryptographyEngine.generate_nonce(chunk_idx, session.session_salt)
                    ciphertext, tag = CryptographyEngine.encrypt_chunk(session.session_key, plaintext, nonce)

                    chunk_packet = ProtocolEngine.pack_chunk(
                        download_transfer_id, chunk_idx, byte_offset, nonce, tag, ciphertext
                    )
                    writer.write(chunk_packet)
                    await writer.drain()

                    # Await client CHUNK_ACK
                    ack_type, ack_b = await ProtocolEngine.read_message_async(session.reader)
                    if ack_type != MsgType.CHUNK_ACK:
                        raise ProtocolError(f"Expected CHUNK_ACK during download, got {ack_type}")

                    bytes_sent += len(plaintext)

            # Send COMPLETE notification
            writer.write(ProtocolEngine.pack_json(MsgType.COMPLETE, {
                "transfer_id": download_transfer_id,
                "success": True,
                "file_size": file_size,
                "sha256": sha256_hash
            }))
            await writer.drain()

            if transfer is not None:
                conn = get_db()
                try:
                    cursor = conn.cursor()
                    mark_delivered(cursor, transfer["id"], identity["device_id"])
                    conn.commit()
                finally:
                    conn.close()
            log_activity(log_transfer_id, "DOWNLOAD_COMPLETE",
                         f"TCP download of {clean_filename} verified and completed",
                         "success", actor_device_id=identity["device_id"])
            session.download_transfer_id = None
            session.state = "AUTHENTICATED"

        # 7. Ping / Pong Keep-Alive
        elif msg_type == MsgType.PING:
            writer.write(ProtocolEngine.pack_message(MsgType.PONG, b"PONG"))
            await writer.drain()
