"""Phase 2 pairing + ACL tests.

Unlike the older modules (which share the real data dir), this module
isolates its database and vault/staging dirs in a temp directory by
monkeypatching the module-level path constants, so pairing state and
transfers created here never touch the developer's real data.

The host client is loopback (host admin). Guests use a simulated LAN
remote address plus their pairing Bearer token.
"""
import hashlib
import secrets
import tempfile
import uuid
from pathlib import Path

import pytest
from fastapi.testclient import TestClient

from backend.app import auth as auth_module
from backend.app import database as database_module
from backend.app.main import app
from backend.app.routers import files as files_router
from backend.app.routers import transfers as transfers_router
from backend.app.tcp_engine import server as tcp_server_module
from backend.app.tcp_engine import storage as storage_module


@pytest.fixture(scope="module")
def env():
    tmp = Path(tempfile.mkdtemp(prefix="atp-phase2-test-"))
    data_dir = tmp / "data"
    received_dir = data_dir / "received"
    uploads_dir = data_dir / "uploads"
    received_dir.mkdir(parents=True)
    uploads_dir.mkdir(parents=True)

    mp = pytest.MonkeyPatch()
    mp.setattr(database_module, "DB_PATH", data_dir / "atp_transfers.db")
    mp.setattr(auth_module, "RECEIVED_DIR", received_dir)
    mp.setattr(auth_module, "UPLOADS_DIR", uploads_dir)
    mp.setattr(files_router, "RECEIVED_DIR", received_dir)
    mp.setattr(storage_module, "RECEIVED_DIR", received_dir)
    mp.setattr(storage_module, "UPLOADS_DIR", uploads_dir)
    mp.setattr(tcp_server_module, "RECEIVED_DIR", received_dir)
    mp.setattr(transfers_router, "DATA_DIR", data_dir)

    database_module.init_db()
    with TestClient(app) as host:
        yield {
            "host": host,
            "tmp": tmp,
            "data_dir": data_dir,
            "received_dir": received_dir,
            "host_id": host.get("/api/pairing/me").json()["device_id"],
        }
    mp.undo()


def guest_client(ip="192.168.1.70"):
    return TestClient(app, client=(ip, 12345))


def request_pairing(guest, device_id, name, secret, device_type="mobile"):
    return guest.post("/api/pairing/request", json={
        "device_id": device_id,
        "device_name": name,
        "device_type": device_type,
        "request_secret_hash": hashlib.sha256(secret.encode()).hexdigest(),
    })


def pair(env, name, ip="192.168.1.70"):
    """Request -> host approve -> claim -> heartbeat. Returns guest dict."""
    device_id = f"dev_{uuid.uuid4().hex[:12]}"
    secret = secrets.token_hex(32)
    guest = guest_client(ip)
    res = request_pairing(guest, device_id, name, secret)
    assert res.status_code == 200 and res.json()["status"] == "pending", res.text
    approve = env["host"].post(f"/api/pairing/devices/{device_id}/approve")
    assert approve.status_code == 200, approve.text
    claim = guest.post("/api/pairing/claim", json={
        "device_id": device_id, "request_secret": secret,
    })
    assert claim.status_code == 200, claim.text
    token = claim.json()["token"]
    assert token.startswith("atp_")
    headers = {"Authorization": f"Bearer {token}"}
    hb = guest.post("/api/devices/heartbeat",
                    json={"device_name": name, "device_type": "mobile"},
                    headers=headers)
    assert hb.status_code == 200, hb.text
    return {
        "client": guest, "device_id": device_id, "name": name,
        "secret": secret, "token": token, "headers": headers,
    }


def send(env, sender, filename, content=b"hello atp", target=None,
         broadcast=False):
    data = {}
    if broadcast:
        data["broadcast"] = "true"
    if target:
        data["target_device_id"] = target
    res = sender["client"].post(
        "/api/transfers/send-client",
        files={"file": (filename, content)},
        data=data,
        headers=sender["headers"],
    )
    assert res.status_code == 200, res.text
    return res.json()


def transfer_ids(client, headers=None):
    res = client.get("/api/transfers", headers=headers or {})
    assert res.status_code == 200, res.text
    return [t["id"] for t in res.json()]


# ---------------------------------------------------------------------------
# Pairing lifecycle
# ---------------------------------------------------------------------------

def test_pairing_pending_cannot_access_then_approve_claim_access(env):
    device_id = f"dev_{uuid.uuid4().hex[:12]}"
    secret = secrets.token_hex(32)
    guest = guest_client("192.168.1.71")

    # Unpaired: no access anywhere, /me explains pairing
    assert guest.get("/api/transfers").status_code == 401
    assert guest.get("/api/files").status_code == 401
    assert guest.get("/api/devices").status_code == 401
    me = guest.get("/api/pairing/me")
    assert me.status_code == 401
    assert "pairing_status" in me.json()

    res = request_pairing(guest, device_id, "Pending Phone", secret)
    assert res.json()["status"] == "pending"

    # Pending still cannot access; claim before approval fails
    assert guest.get("/api/transfers").status_code == 401
    status = guest.post("/api/pairing/status", json={
        "device_id": device_id, "request_secret": secret})
    assert status.json()["status"] == "pending"
    claim = guest.post("/api/pairing/claim", json={
        "device_id": device_id, "request_secret": secret})
    assert claim.status_code == 403
    # Wrong secret cannot even read status
    bad = guest.post("/api/pairing/status", json={
        "device_id": device_id, "request_secret": "wrong"})
    assert bad.status_code == 403

    # Host sees the pending request; guests cannot list pairing devices
    devices = env["host"].get("/api/pairing/devices").json()
    pending = [d for d in devices if d["device_id"] == device_id]
    assert pending and pending[0]["status"] == "pending"
    assert guest.get("/api/pairing/devices").status_code == 401

    approve = env["host"].post(f"/api/pairing/devices/{device_id}/approve")
    assert approve.json()["device_status"] == "approved_unclaimed"
    status = guest.post("/api/pairing/status", json={
        "device_id": device_id, "request_secret": secret})
    assert status.json()["status"] == "approved_unclaimed"

    claim = guest.post("/api/pairing/claim", json={
        "device_id": device_id, "request_secret": secret})
    assert claim.status_code == 200
    token = claim.json()["token"]
    headers = {"Authorization": f"Bearer {token}"}
    assert guest.get("/api/transfers", headers=headers).status_code == 200
    me = guest.get("/api/pairing/me", headers=headers).json()
    assert me["device_id"] == device_id
    assert me["is_host"] is False and me["is_host_admin"] is False

    # Approved + claimed re-request must not rotate the token
    other_secret = secrets.token_hex(32)
    again = request_pairing(guest, device_id, "Pending Phone", other_secret)
    assert again.json()["status"] == "approved"
    reclaim = guest.post("/api/pairing/claim", json={
        "device_id": device_id, "request_secret": secret})
    assert reclaim.status_code == 409
    assert guest.get("/api/transfers", headers=headers).status_code == 200


def test_pairing_deny_then_rerequest(env):
    device_id = f"dev_{uuid.uuid4().hex[:12]}"
    secret = secrets.token_hex(32)
    guest = guest_client("192.168.1.72")
    assert request_pairing(guest, device_id, "Denied Phone", secret) \
        .json()["status"] == "pending"

    deny = env["host"].post(f"/api/pairing/devices/{device_id}/deny")
    assert deny.json()["device_status"] == "denied"
    status = guest.post("/api/pairing/status", json={
        "device_id": device_id, "request_secret": secret})
    assert status.json()["status"] == "denied"
    assert guest.post("/api/pairing/claim", json={
        "device_id": device_id, "request_secret": secret}).status_code == 403
    assert guest.get("/api/transfers").status_code == 401

    # Fresh request after denial goes back to pending and can be approved
    assert request_pairing(guest, device_id, "Denied Phone", secret) \
        .json()["status"] == "pending"
    env["host"].post(f"/api/pairing/devices/{device_id}/approve")
    claim = guest.post("/api/pairing/claim", json={
        "device_id": device_id, "request_secret": secret})
    assert claim.status_code == 200
    headers = {"Authorization": f"Bearer {claim.json()['token']}"}
    assert guest.get("/api/transfers", headers=headers).status_code == 200


def test_pairing_revoke_then_access_fails_and_repair(env):
    guest = pair(env, "Revoked Phone", ip="192.168.1.73")
    assert guest["client"].get(
        "/api/transfers", headers=guest["headers"]).status_code == 200

    # Host cannot be revoked
    assert env["host"].post(
        f"/api/pairing/devices/{env['host_id']}/revoke").status_code == 400

    revoke = env["host"].post(
        f"/api/pairing/devices/{guest['device_id']}/revoke")
    assert revoke.json()["device_status"] == "revoked"
    assert guest["client"].get(
        "/api/transfers", headers=guest["headers"]).status_code == 401
    assert guest["client"].get(
        "/api/pairing/me", headers=guest["headers"]).status_code == 401
    # Revoked device disappears from presence
    device_ids = [d["device_id"] for d in env["host"].get("/api/devices").json()]
    assert guest["device_id"] not in device_ids

    # Re-request -> pending -> approve -> claim a NEW token
    assert request_pairing(guest["client"], guest["device_id"],
                           "Revoked Phone", guest["secret"]) \
        .json()["status"] == "pending"
    env["host"].post(f"/api/pairing/devices/{guest['device_id']}/approve")
    claim = guest["client"].post("/api/pairing/claim", json={
        "device_id": guest["device_id"], "request_secret": guest["secret"]})
    assert claim.status_code == 200
    assert claim.json()["token"] != guest["token"]
    headers = {"Authorization": f"Bearer {claim.json()['token']}"}
    assert guest["client"].get("/api/transfers", headers=headers) \
        .status_code == 200


# ---------------------------------------------------------------------------
# Transfer ACLs
# ---------------------------------------------------------------------------

def test_direct_transfer_third_user_cannot_access(env):
    alice = pair(env, "Alice", ip="192.168.1.74")
    bob = pair(env, "Bob", ip="192.168.1.75")
    carol = pair(env, "Carol", ip="192.168.1.76")

    result = send(env, alice, "direct_secret.txt", b"for bob only",
                  target=bob["device_id"])
    transfer_id = result["transfer_id"]
    assert result["transfer"]["sender_device_id"] == alice["device_id"]
    assert result["transfer"]["sender_name"] == "Alice"
    assert result["transfer"]["target_device_id"] == bob["device_id"]
    assert result["transfer"]["target_name"] == "Bob"
    assert result["transfer"]["is_broadcast"] is False
    assert [r["device_id"] for r in result["recipients"]] == [bob["device_id"]]

    # Sender + recipient see it; third user does not (list/detail/files)
    assert transfer_id in transfer_ids(alice["client"], alice["headers"])
    assert transfer_id in transfer_ids(bob["client"], bob["headers"])
    assert transfer_id not in transfer_ids(carol["client"], carol["headers"])
    assert carol["client"].get(f"/api/transfers/{transfer_id}",
                               headers=carol["headers"]).status_code == 404
    carol_files = carol["client"].get("/api/files",
                                      headers=carol["headers"]).json()
    assert transfer_id not in [f["transfer_id"] for f in carol_files]
    # Host is not a party to Alice->Bob and gets no god view
    assert transfer_id not in transfer_ids(env["host"])

    # Third user cannot download/delete/resume it
    assert carol["client"].get(f"/api/files/{transfer_id}/download",
                               headers=carol["headers"]).status_code == 404
    assert carol["client"].delete(f"/api/transfers/{transfer_id}",
                                  headers=carol["headers"]).status_code == 404
    assert carol["client"].post(f"/api/transfers/{transfer_id}/resume",
                                headers=carol["headers"]).status_code == 404
    # Recipient is a party but only the sender may resume
    assert bob["client"].post(f"/api/transfers/{transfer_id}/resume",
                              headers=bob["headers"]).status_code == 403

    # Delivery starts pending for Bob, flips to delivered on download
    bob_view = bob["client"].get(f"/api/transfers/{transfer_id}",
                                 headers=bob["headers"]).json()
    assert bob_view["delivery_status"] == "pending"
    download = bob["client"].get(f"/api/files/{transfer_id}/download",
                                 headers=bob["headers"])
    assert download.status_code == 200
    assert download.content == b"for bob only"
    alice_view = alice["client"].get(f"/api/transfers/{transfer_id}",
                                     headers=alice["headers"]).json()
    assert alice_view["delivery_status"] == "delivered"
    assert alice_view["recipients"][0]["status"] == "delivered"
    assert alice_view["recipients"][0]["delivered_at"]


def test_send_validation(env):
    alice = pair(env, "Validator", ip="192.168.1.77")
    # Neither target nor broadcast -> 400
    res = alice["client"].post(
        "/api/transfers/send-client",
        files={"file": ("no_target.txt", b"x")},
        headers=alice["headers"],
    )
    assert res.status_code == 400
    # Unapproved/unknown target -> 400
    res = alice["client"].post(
        "/api/transfers/send-client",
        files={"file": ("bad_target.txt", b"x")},
        data={"target_device_id": "dev_does_not_exist"},
        headers=alice["headers"],
    )
    assert res.status_code == 400
    # Sender spoofing via form field is ignored
    result = alice["client"].post(
        "/api/transfers/send-client",
        files={"file": ("spoof.txt", b"x")},
        data={"target_device_id": env["host_id"],
              "sender_device_id": "dev_spoofed"},
        headers=alice["headers"],
    )
    assert result.status_code == 200, result.text
    assert result.json()["transfer"]["sender_device_id"] == alice["device_id"]


def test_broadcast_snapshot_and_late_joiner(env):
    alice = pair(env, "Broadcaster", ip="192.168.1.78")
    bob = pair(env, "Broadcast Bob", ip="192.168.1.79")
    carol = pair(env, "Broadcast Carol", ip="192.168.1.80")
    for guest in (alice, bob, carol):
        guest["client"].post("/api/devices/heartbeat", json={},
                             headers=guest["headers"])

    result = send(env, alice, "broadcast_news.txt", b"news for everyone online",
                  broadcast=True)
    transfer_id = result["transfer_id"]
    recipient_ids = [r["device_id"] for r in result["recipients"]]
    assert bob["device_id"] in recipient_ids
    assert carol["device_id"] in recipient_ids
    assert env["host_id"] in recipient_ids  # host self-presence counts
    assert alice["device_id"] not in recipient_ids
    assert result["transfer"]["is_broadcast"] is True
    assert result["transfer"]["target_name"] == "Broadcast"

    # Snapshot recipients can access; download marks only them delivered
    assert transfer_id in transfer_ids(bob["client"], bob["headers"])
    download = bob["client"].get(f"/api/files/{transfer_id}/download",
                                 headers=bob["headers"])
    assert download.status_code == 200
    alice_view = alice["client"].get(f"/api/transfers/{transfer_id}",
                                     headers=alice["headers"]).json()
    assert alice_view["delivery_status"] == "partial"

    # Late joiner (approved after the broadcast) gets no access
    dave = pair(env, "Late Dave", ip="192.168.1.81")
    assert transfer_id not in transfer_ids(dave["client"], dave["headers"])
    assert dave["client"].get(f"/api/transfers/{transfer_id}",
                              headers=dave["headers"]).status_code == 404
    assert dave["client"].get(f"/api/files/{transfer_id}/download",
                              headers=dave["headers"]).status_code == 404


def test_per_party_delete_and_purge(env):
    alice = pair(env, "Delete Alice", ip="192.168.1.82")
    bob = pair(env, "Delete Bob", ip="192.168.1.83")
    result = send(env, alice, "delete_me.txt", b"delete per party",
                  target=bob["device_id"])
    transfer_id = result["transfer_id"]
    vault_file = env["received_dir"] / "delete_me.txt"
    assert vault_file.exists()

    # Recipient deletes: gone for Bob, sender still sees + downloads
    deleted = bob["client"].delete(f"/api/transfers/{transfer_id}",
                                   headers=bob["headers"])
    assert deleted.status_code == 200
    assert deleted.json()["purged"] is False
    assert transfer_id not in transfer_ids(bob["client"], bob["headers"])
    assert transfer_id in transfer_ids(alice["client"], alice["headers"])
    assert vault_file.exists()
    download = alice["client"].get(f"/api/files/{transfer_id}/download",
                                   headers=alice["headers"])
    assert download.status_code == 200
    assert download.content == b"delete per party"

    # Sender deletes last: purged (row + physical file)
    deleted = alice["client"].delete(f"/api/transfers/{transfer_id}",
                                     headers=alice["headers"])
    assert deleted.json()["purged"] is True
    assert transfer_id not in transfer_ids(alice["client"], alice["headers"])
    assert not vault_file.exists()
    conn = database_module.get_db()
    try:
        row = conn.execute("SELECT COUNT(*) FROM transfers WHERE id = ?",
                           (transfer_id,)).fetchone()
        assert row[0] == 0
    finally:
        conn.close()


def test_clear_mine_only(env):
    alice = pair(env, "Clear Alice", ip="192.168.1.84")
    bob = pair(env, "Clear Bob", ip="192.168.1.85")
    result = send(env, alice, "clear_mine.txt", b"clear mine",
                  target=bob["device_id"])
    transfer_id = result["transfer_id"]

    cleared = bob["client"].delete("/api/transfers", headers=bob["headers"])
    assert cleared.status_code == 200
    assert transfer_id not in transfer_ids(bob["client"], bob["headers"])
    # Alice's history is untouched by Bob's clear
    assert transfer_id in transfer_ids(alice["client"], alice["headers"])


# ---------------------------------------------------------------------------
# Legacy migration
# ---------------------------------------------------------------------------

def _insert_legacy_transfer(env, transfer_id, filename, sender, target,
                            content=b"legacy payload"):
    (env["received_dir"] / filename).write_bytes(content)
    conn = database_module.get_db()
    try:
        conn.execute(
            """INSERT OR REPLACE INTO transfers
               (id, file_name, file_size, transferred_bytes, total_chunks,
                completed_chunks, status, direction, sha256_hash,
                sender_device_id, target_device_id)
               VALUES (?, ?, ?, ?, 1, 1, 'completed', 'upload', 'legacyhash',
                       ?, ?)""",
            (transfer_id, filename, len(content), len(content), sender, target),
        )
        conn.commit()
    finally:
        conn.close()
    database_module.init_db()  # run backfill


def test_legacy_broadcast_unknown_sender_host_only(env):
    alice = pair(env, "Legacy Alice", ip="192.168.1.86")
    _insert_legacy_transfer(env, "legacy-broadcast-1", "legacy_broadcast.txt",
                            sender="anonymous", target="broadcast")

    # No invented recipients; host-only access
    assert "legacy-broadcast-1" in transfer_ids(env["host"])
    assert "legacy-broadcast-1" not in transfer_ids(
        alice["client"], alice["headers"])
    assert alice["client"].get("/api/files/legacy-broadcast-1/download",
                               headers=alice["headers"]).status_code == 404
    host_download = env["host"].get("/api/files/legacy-broadcast-1/download")
    assert host_download.status_code == 200
    assert host_download.content == b"legacy payload"

    host_view = env["host"].get("/api/transfers/legacy-broadcast-1").json()
    assert host_view["is_broadcast"] is True
    assert host_view["sender_name"] == "Unknown sender"
    assert host_view["recipients"] == []


def test_legacy_direct_recipient_access(env):
    alice = pair(env, "Legacy Sender", ip="192.168.1.87")
    bob = pair(env, "Legacy Recipient", ip="192.168.1.88")
    carol = pair(env, "Legacy Outsider", ip="192.168.1.89")
    _insert_legacy_transfer(env, "legacy-direct-1", "legacy_direct.txt",
                            sender=alice["device_id"],
                            target=bob["device_id"])

    assert "legacy-direct-1" in transfer_ids(alice["client"], alice["headers"])
    assert "legacy-direct-1" in transfer_ids(bob["client"], bob["headers"])
    assert "legacy-direct-1" not in transfer_ids(
        carol["client"], carol["headers"])
    assert carol["client"].get("/api/files/legacy-direct-1/download",
                               headers=carol["headers"]).status_code == 404
    bob_view = bob["client"].get("/api/transfers/legacy-direct-1",
                                 headers=bob["headers"]).json()
    assert bob_view["sender_name"] == "Legacy Sender"
    assert bob_view["target_name"] == "Legacy Recipient"
    assert bob_view["recipients"][0]["device_id"] == bob["device_id"]
    assert bob_view["recipients"][0]["status"] == "delivered"


def test_vault_orphan_file_host_only(env):
    alice = pair(env, "Orphan Alice", ip="192.168.1.90")
    (env["received_dir"] / "orphan_vault.txt").write_bytes(b"orphan")

    host_files = env["host"].get("/api/files").json()
    orphan = [f for f in host_files if f["name"] == "orphan_vault.txt"]
    assert orphan and orphan[0]["transfer_id"] == "vault:orphan_vault.txt"

    alice_files = alice["client"].get("/api/files",
                                      headers=alice["headers"]).json()
    assert "orphan_vault.txt" not in [f["name"] for f in alice_files]
    assert alice["client"].get("/api/files/orphan_vault.txt/download",
                               headers=alice["headers"]).status_code == 404
    assert env["host"].get(
        "/api/files/vault%3Aorphan_vault.txt/download").status_code == 200


# ---------------------------------------------------------------------------
# Presence, health, activity, security, settings
# ---------------------------------------------------------------------------

def test_presence_counts_agree_and_host_present(env):
    alice = pair(env, "Presence Alice", ip="192.168.1.91")
    devices = env["host"].get("/api/devices").json()
    device_ids = [d["device_id"] for d in devices]
    assert env["host_id"] in device_ids
    assert alice["device_id"] in device_ids
    health = env["host"].get("/api/health").json()
    assert health["active_devices_count"] == len(devices)

    # Make Alice stale: she drops out of both list and count together
    conn = database_module.get_db()
    try:
        conn.execute(
            "UPDATE paired_devices SET last_seen = datetime('now', '-90 seconds') "
            "WHERE device_id = ?", (alice["device_id"],))
        conn.commit()
    finally:
        conn.close()
    devices = env["host"].get("/api/devices").json()
    assert alice["device_id"] not in [d["device_id"] for d in devices]
    health = env["host"].get("/api/health").json()
    assert health["active_devices_count"] == len(devices)
    assert env["host_id"] in [d["device_id"] for d in devices]


def test_health_public_minimal_vs_authenticated(env):
    stranger = guest_client("192.168.1.92")
    public = stranger.get("/api/health")
    assert public.status_code == 200
    data = public.json()
    assert data["status"] == "healthy"
    assert "active_devices_count" in data
    assert "completed_transfers_count" not in data
    assert "total_bytes_transferred" not in data

    host_health = env["host"].get("/api/health").json()
    assert "completed_transfers_count" in host_health
    assert "total_bytes_transferred" in host_health

    info = stranger.get("/api/network-info")
    assert info.status_code == 200
    assert info.json()["host_device_id"] == env["host_id"]


def test_activity_security_settings_acl(env):
    alice = pair(env, "ACL Alice", ip="192.168.1.93")
    bob = pair(env, "ACL Bob", ip="192.168.1.94")
    carol = pair(env, "ACL Carol", ip="192.168.1.95")
    result = send(env, alice, "acl_activity.txt", b"acl",
                  target=bob["device_id"])
    transfer_id = result["transfer_id"]

    # Activity: parties see the transfer's logs; Carol and host do not
    bob_activity = bob["client"].get("/api/activity",
                                     headers=bob["headers"]).json()
    assert any(a["transfer_id"] == transfer_id for a in bob_activity)
    carol_activity = carol["client"].get("/api/activity",
                                         headers=carol["headers"]).json()
    assert not any(a["transfer_id"] == transfer_id for a in carol_activity)
    host_activity = env["host"].get("/api/activity").json()
    assert not any(a["transfer_id"] == transfer_id for a in host_activity)
    assert any(a["event_type"].startswith("PAIRING") for a in host_activity)
    # Clearing activity is host-only
    assert carol["client"].delete("/api/activity",
                                  headers=carol["headers"]).status_code == 403

    # Security audit log is host-only
    guest_security = carol["client"].get("/api/security/status",
                                         headers=carol["headers"]).json()
    assert guest_security["audit_logs"] == []
    host_security = env["host"].get("/api/security/status").json()
    assert isinstance(host_security["audit_logs"], list)

    # Settings: readable by paired devices, writable only by host admin
    assert carol["client"].get("/api/settings",
                               headers=carol["headers"]).status_code == 200
    assert carol["client"].post("/api/settings", json={"socket_timeout": 99},
                                headers=carol["headers"]).status_code == 403
    assert env["host"].post("/api/settings",
                            json={"socket_timeout": 30}).status_code == 200


def test_broadcast_no_online_recipients_400(env):
    # Host broadcasting with every guest stale -> no snapshot recipients.
    conn = database_module.get_db()
    try:
        conn.execute(
            "UPDATE paired_devices SET last_seen = datetime('now', '-5 minutes') "
            "WHERE is_host = 0")
        conn.commit()
    finally:
        conn.close()
    res = env["host"].post(
        "/api/transfers/send-client",
        files={"file": ("nobody_online.txt", b"x")},
        data={"broadcast": "true"},
    )
    assert res.status_code == 400
    assert "online" in res.json()["detail"].lower()


def test_tcp_token_auth_and_download_acl(env, tmp_path):
    """TCP engine: token auth, party-only download, no new transfer row."""
    from backend.app.config import TCP_PORT
    from backend.app.tcp_engine.client import TcpTransferClient
    from backend.app.tcp_engine.protocol import ProtocolError

    alice = pair(env, "TCP Alice", ip="192.168.1.96")
    bob = pair(env, "TCP Bob", ip="192.168.1.97")
    carol = pair(env, "TCP Carol", ip="192.168.1.98")
    result = send(env, alice, "tcp_acl.txt", b"tcp acl payload",
                  target=bob["device_id"])
    transfer_id = result["transfer_id"]

    conn = database_module.get_db()
    try:
        before = conn.execute("SELECT COUNT(*) FROM transfers").fetchone()[0]
    finally:
        conn.close()

    # Bob downloads over TCP with his pairing token
    dest = tmp_path / "tcp_acl_downloaded.txt"
    client = TcpTransferClient(host="127.0.0.1", port=TCP_PORT,
                               device_id=bob["device_id"],
                               token=bob["token"])
    download = client.download_file("tcp_acl.txt", str(dest),
                                    transfer_id=transfer_id)
    assert download["status"] == "completed"
    assert dest.read_bytes() == b"tcp acl payload"

    # Carol (not a party) is refused over TCP too
    carol_client = TcpTransferClient(host="127.0.0.1", port=TCP_PORT,
                                     device_id=carol["device_id"],
                                     token=carol["token"])
    with pytest.raises(ProtocolError):
        carol_client.download_file("tcp_acl.txt",
                                   str(tmp_path / "carol.txt"),
                                   transfer_id=transfer_id)
    carol_client.close()

    # Downloads create no new transfer rows
    conn = database_module.get_db()
    try:
        after = conn.execute("SELECT COUNT(*) FROM transfers").fetchone()[0]
    finally:
        conn.close()
    assert after == before


# ---------------------------------------------------------------------------
# Phase 3: POST /api/pairing/cancel (guest withdraws its own request)
# ---------------------------------------------------------------------------

def _pending_guest(env, name, ip="192.168.1.99"):
    device_id = f"dev_{uuid.uuid4().hex[:12]}"
    secret = secrets.token_urlsafe(32)
    guest = guest_client(ip)
    res = request_pairing(guest, device_id, name, secret)
    assert res.status_code == 200 and res.json()["status"] == "pending", res.text
    return {"client": guest, "device_id": device_id, "name": name,
            "secret": secret}


def _cancel(guest, device_id=None, secret=None):
    return guest["client"].post("/api/pairing/cancel", json={
        "device_id": device_id or guest["device_id"],
        "request_secret": guest["secret"] if secret is None else secret,
    })


def _host_device_ids(env):
    res = env["host"].get("/api/pairing/devices")
    assert res.status_code == 200, res.text
    return [d["device_id"] for d in res.json()]


def test_cancel_pending_request(env):
    guest = _pending_guest(env, "Cancel Pending")
    assert guest["device_id"] in _host_device_ids(env)

    res = _cancel(guest)
    assert res.status_code == 200, res.text
    assert res.json() == {"status": "cancelled",
                          "device_id": guest["device_id"]}

    # Gone from the host's device list, and the secret is dead: both
    # /status and a second /cancel now 404.
    assert guest["device_id"] not in _host_device_ids(env)
    for path in ("/api/pairing/status", "/api/pairing/cancel",
                 "/api/pairing/claim"):
        again = guest["client"].post(path, json={
            "device_id": guest["device_id"],
            "request_secret": guest["secret"],
        })
        assert again.status_code == 404, (path, again.text)

    # A fresh request after cancelling starts cleanly at pending.
    res = request_pairing(guest["client"], guest["device_id"],
                          "Cancel Pending", guest["secret"])
    assert res.status_code == 200 and res.json()["status"] == "pending"
    assert guest["device_id"] in _host_device_ids(env)


def test_cancel_wrong_secret_and_unknown_device(env):
    guest = _pending_guest(env, "Cancel Guarded")
    res = _cancel(guest, secret="not-the-secret")
    assert res.status_code == 403, res.text
    # The request survives a failed cancel attempt.
    assert guest["device_id"] in _host_device_ids(env)
    status = guest["client"].post("/api/pairing/status", json={
        "device_id": guest["device_id"], "request_secret": guest["secret"],
    })
    assert status.status_code == 200 and status.json()["status"] == "pending"

    res = _cancel(guest, device_id="dev_does_not_exist")
    assert res.status_code == 404, res.text


def test_cancel_denied_request(env):
    guest = _pending_guest(env, "Cancel Denied")
    deny = env["host"].post(
        f"/api/pairing/devices/{guest['device_id']}/deny")
    assert deny.status_code == 200, deny.text
    res = _cancel(guest)
    assert res.status_code == 200, res.text
    assert res.json()["status"] == "cancelled"
    assert guest["device_id"] not in _host_device_ids(env)


def test_cancel_approved_or_unclaimed_is_409(env):
    # Approved but unclaimed: host already decided -> 409, row intact,
    # and the guest can still claim afterwards.
    guest = _pending_guest(env, "Cancel Unclaimed")
    approve = env["host"].post(
        f"/api/pairing/devices/{guest['device_id']}/approve")
    assert approve.status_code == 200, approve.text
    res = _cancel(guest)
    assert res.status_code == 409, res.text
    claim = guest["client"].post("/api/pairing/claim", json={
        "device_id": guest["device_id"], "request_secret": guest["secret"],
    })
    assert claim.status_code == 200, claim.text

    # Fully approved (claimed): still 409; host revoke is the way out.
    res = _cancel(guest)
    assert res.status_code == 409, res.text
    assert guest["device_id"] in _host_device_ids(env)
