import asyncio
import logging
import time
from contextlib import asynccontextmanager
from pathlib import Path

from fastapi import FastAPI, Request
from fastapi.middleware.cors import CORSMiddleware
from fastapi.responses import FileResponse
from fastapi.staticfiles import StaticFiles

from backend.app.auth import get_host_row, heartbeat_host, resolve_identity
from backend.app.config import (
    BASE_DIR,
    HOST_DEVICE_NAME,
    HTTP_HOST,
    HTTP_PORT,
    LOCAL_LAN_IP,
    TCP_HOST,
    TCP_PORT,
)
from backend.app.database import count_active_devices, get_db, init_db
from backend.app.routers import (
    activity,
    devices,
    files,
    pairing,
    security,
    settings,
    transfers,
)
from backend.app.tcp_engine.server import TcpTransferServer

logger = logging.getLogger("atp_main")

START_TIME = time.time()
tcp_server_instance: TcpTransferServer | None = None
tcp_task: asyncio.Task | None = None
presence_task: asyncio.Task | None = None

HOST_PRESENCE_INTERVAL_SECONDS = 20


async def _host_presence_loop():
    """Heartbeat the host identity so the PC host counts as an active
    device (and is a broadcast recipient) even with no browser open."""
    while True:
        try:
            await asyncio.to_thread(heartbeat_host)
        except Exception:
            logger.exception("Host presence heartbeat failed")
        await asyncio.sleep(HOST_PRESENCE_INTERVAL_SECONDS)


@asynccontextmanager
async def lifespan(app: FastAPI):
    global tcp_server_instance, tcp_task, presence_task
    # 1. Initialize SQLite Database Schema (incl. Phase 2 migrations)
    init_db()

    # 2. Launch background TCP Transfer Engine
    try:
        tcp_server_instance = TcpTransferServer(host=TCP_HOST, port=TCP_PORT)
        await tcp_server_instance.start()
    except OSError as err:
        logging.getLogger("atp_tcp_server").warning(
            f"TCP Transfer Server bind skipped: {err}"
        )

    # 3. Host self-presence (initial heartbeat + every ~20s)
    try:
        await asyncio.to_thread(heartbeat_host)
    except Exception:
        logger.exception("Initial host presence heartbeat failed")
    presence_task = asyncio.create_task(_host_presence_loop())

    yield

    # Shutdown presence task, then TCP server
    if presence_task is not None:
        presence_task.cancel()
        try:
            await presence_task
        except asyncio.CancelledError:
            pass
        presence_task = None
    if tcp_server_instance and tcp_server_instance.is_running:
        await tcp_server_instance.stop()


app = FastAPI(
    title="ATP — Agnos Transfer Protocol API",
    description="Control plane for secure, authenticated, and resumable TCP file transfer network.",
    version="1.0.0",
    lifespan=lifespan,
)

# Enable CORS for Vite frontend
app.add_middleware(
    CORSMiddleware,
    allow_origins=["*"],
    allow_credentials=True,
    allow_methods=["*"],
    allow_headers=["*"],
)

# Include API Routers
app.include_router(pairing.router, prefix="/api")
app.include_router(transfers.router, prefix="/api")
app.include_router(files.router, prefix="/api")
app.include_router(activity.router, prefix="/api")
app.include_router(security.router, prefix="/api")
app.include_router(settings.router, prefix="/api")
app.include_router(devices.router, prefix="/api")


def _host_info(cursor):
    host = get_host_row(cursor)
    if host is None:
        return HOST_DEVICE_NAME, None
    return host["device_name"], host["device_id"]


@app.get("/api/health")
def get_health(request: Request):
    """Public minimal health; transfer aggregates only when authenticated
    (paired device or loopback host)."""
    uptime = int(time.time() - START_TIME)
    identity = resolve_identity(request)

    conn = get_db()
    try:
        cursor = conn.cursor()
        # Same active-device definition as GET /api/devices (approved +
        # heartbeat within 60s), so health, device list, and UI counts agree.
        active_devices = count_active_devices(cursor)
        device_name, host_device_id = _host_info(cursor)

        aggregates = {}
        if identity is not None:
            cursor.execute(
                "SELECT COUNT(*) FROM transfers WHERE status = 'in_progress'"
            )
            aggregates["active_transfers_count"] = cursor.fetchone()[0]
            cursor.execute(
                "SELECT COUNT(*) FROM transfers WHERE status = 'completed'"
            )
            aggregates["completed_transfers_count"] = cursor.fetchone()[0]
            cursor.execute(
                "SELECT COUNT(*) FROM transfers WHERE status = 'interrupted'"
            )
            aggregates["interrupted_transfers_count"] = cursor.fetchone()[0]
            cursor.execute(
                "SELECT COALESCE(SUM(transferred_bytes), 0) FROM transfers"
            )
            aggregates["total_bytes_transferred"] = cursor.fetchone()[0]
            aggregates["database_status"] = "connected"
        conn.commit()
    finally:
        conn.close()

    active_conns = len(tcp_server_instance.active_sessions) \
        if tcp_server_instance else 0

    result = {
        "status": "healthy",
        "version": "1.0.0",
        "uptime": uptime,
        "uptime_seconds": uptime,
        "tcp_port": TCP_PORT,
        "tcp_active_connections": active_conns,
        "active_devices_count": active_devices,
        "device_name": device_name,
        "host_device_id": host_device_id,
        "local_ip": LOCAL_LAN_IP,
        "lan_available": not LOCAL_LAN_IP.startswith("127."),
        "network_url": f"http://{LOCAL_LAN_IP}:{HTTP_PORT}",
    }
    result.update(aggregates)
    return result


@app.get("/api/network-info")
def get_network_info():
    """Returns local LAN and loopback URLs for cross-device access."""
    conn = get_db()
    try:
        cursor = conn.cursor()
        device_name, host_device_id = _host_info(cursor)
    finally:
        conn.close()
    return {
        "local_ip": LOCAL_LAN_IP,
        "lan_available": not LOCAL_LAN_IP.startswith("127."),
        "device_name": device_name,
        "host_device_id": host_device_id,
        "http_host": HTTP_HOST,
        "http_port": HTTP_PORT,
        "tcp_host": TCP_HOST,
        "tcp_port": TCP_PORT,
        "network_url": f"http://{LOCAL_LAN_IP}:{HTTP_PORT}",
        "local_url": f"http://localhost:{HTTP_PORT}",
    }


# Serve Frontend static assets if built
FRONTEND_DIST = BASE_DIR / "frontend" / "dist"
if FRONTEND_DIST.exists():
    app.mount(
        "/assets",
        StaticFiles(directory=str(FRONTEND_DIST / "assets")),
        name="assets",
    )

    @app.get("/{full_path:path}")
    def serve_frontend_spa(full_path: str):
        # Don't intercept /api routes
        if full_path.startswith("api"):
            return {"error": "API route not found"}
        target_file = FRONTEND_DIST / full_path
        if target_file.exists() and target_file.is_file():
            return FileResponse(target_file)
        return FileResponse(FRONTEND_DIST / "index.html")
