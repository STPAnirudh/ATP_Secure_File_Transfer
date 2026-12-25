import hashlib
import secrets
import uuid

import pytest
from fastapi.testclient import TestClient
from backend.app.main import app
from backend.app.database import init_db

@pytest.fixture(scope="module")
def client():
    init_db()
    with TestClient(app) as c:
        yield c

def pair_device(host_client, name, device_type="mobile", ip="192.168.1.60"):
    """Full Phase 2 pairing flow; returns (guest_client, device_id, headers)."""
    device_id = f"test_{uuid.uuid4().hex[:12]}"
    secret = secrets.token_hex(32)
    guest = TestClient(app, client=(ip, 12345))
    res = guest.post("/api/pairing/request", json={
        "device_id": device_id,
        "device_name": name,
        "device_type": device_type,
        "request_secret_hash": hashlib.sha256(secret.encode()).hexdigest(),
    })
    assert res.status_code == 200, res.text
    assert res.json()["status"] == "pending"
    approve = host_client.post(f"/api/pairing/devices/{device_id}/approve")
    assert approve.status_code == 200, approve.text
    claim = guest.post("/api/pairing/claim", json={
        "device_id": device_id,
        "request_secret": secret,
    })
    assert claim.status_code == 200, claim.text
    headers = {"Authorization": f"Bearer {claim.json()['token']}"}
    return guest, device_id, headers

# Shared paired phone for the heartbeat/rename tests below.
_phone = {}

def test_device_heartbeat_and_list(client):
    # Phase 2: heartbeat identity comes from the pairing token, and only
    # approved devices appear in presence. Pair a phone first.
    guest, device_id, headers = pair_device(client, "Test iPhone 15")
    _phone.update(guest=guest, device_id=device_id, headers=headers)

    hb1 = guest.post("/api/devices/heartbeat", json={
        "device_id": device_id,
        "device_name": "Test iPhone 15",
        "device_type": "mobile"
    }, headers=headers)
    assert hb1.status_code == 200
    assert hb1.json()["device_id"] == device_id

    # Unpaired remote device cannot heartbeat or list
    stranger = TestClient(app, client=("192.168.1.99", 12345))
    assert stranger.post("/api/devices/heartbeat", json={
        "device_id": "stranger_01", "device_name": "Stranger"
    }).status_code == 401
    assert stranger.get("/api/devices").status_code == 401

    dev_res = guest.get("/api/devices", headers=headers)
    assert dev_res.status_code == 200
    devices = dev_res.json()
    assert any(d["device_id"] == device_id for d in devices)
    # Host counts as an active device too
    assert any(d["is_host"] for d in devices)

def test_device_rename(client):
    guest, device_id, headers = _phone["guest"], _phone["device_id"], _phone["headers"]
    rename_res = guest.post("/api/devices/rename", json={
        "device_id": device_id,
        "new_name": "Anirudh's Primary iPhone"
    }, headers=headers)
    assert rename_res.status_code == 200
    assert rename_res.json()["new_name"] == "Anirudh's Primary iPhone"

    dev_res = guest.get("/api/devices", headers=headers)
    assert any(d["device_name"] == "Anirudh's Primary iPhone" for d in dev_res.json())

    # Cannot rename someone else's device
    host_id = client.get("/api/pairing/me").json()["device_id"]
    forbidden = guest.post("/api/devices/rename", json={
        "device_id": host_id,
        "new_name": "Hijacked Host"
    }, headers=headers)
    assert forbidden.status_code == 403

def test_presence_expiry_and_health_count_agree(client):
    from backend.app.database import get_db

    # Fresh approved device via pairing + heartbeat
    guest, fresh_id, headers = pair_device(client, "Fresh Device", ip="192.168.1.61")
    hb = guest.post("/api/devices/heartbeat", json={
        "device_name": "Fresh Device",
        "device_type": "mobile"
    }, headers=headers)
    assert hb.status_code == 200

    # Stale approved device (seen 90s ago: outside 60s active window) and
    # an expired legacy presence row (3 minutes: should be pruned).
    # A fresh but UNAPPROVED connected_devices row must not count either:
    # existing connected_devices are not auto-approved in Phase 2.
    suffix = uuid.uuid4().hex[:8]
    stale_id = f"presence_stale_{suffix}"
    expired_id = f"presence_expired_{suffix}"
    unapproved_id = f"presence_unapproved_{suffix}"
    conn = get_db()
    try:
        cur = conn.cursor()
        cur.execute(
            """INSERT OR REPLACE INTO paired_devices
               (device_id, device_name, device_type, status, is_host, client_ip, last_seen)
               VALUES (?, 'Stale Device', 'mobile', 'approved', 0, '192.168.1.50',
                       datetime('now', '-90 seconds'))""",
            (stale_id,),
        )
        cur.execute(
            """INSERT OR REPLACE INTO connected_devices
               (device_id, device_name, device_type, client_ip, last_seen)
               VALUES (?, 'Expired Device', 'mobile', '192.168.1.51',
                       datetime('now', '-3 minutes'))""",
            (expired_id,),
        )
        cur.execute(
            """INSERT OR REPLACE INTO connected_devices
               (device_id, device_name, device_type, client_ip, last_seen)
               VALUES (?, 'Unapproved Device', 'mobile', '192.168.1.52',
                       CURRENT_TIMESTAMP)""",
            (unapproved_id,),
        )
        conn.commit()
    finally:
        conn.close()

    devices = client.get("/api/devices").json()
    device_ids = [d["device_id"] for d in devices]
    assert fresh_id in device_ids
    assert stale_id not in device_ids
    assert expired_id not in device_ids
    assert unapproved_id not in device_ids

    # Health count must use the same active-device definition as the list
    health = client.get("/api/health").json()
    assert health["active_devices_count"] == len(devices)

    # Expired legacy row is pruned, not just hidden
    conn = get_db()
    try:
        cur = conn.cursor()
        cur.execute(
            "SELECT COUNT(*) FROM connected_devices WHERE device_id = ?",
            (expired_id,),
        )
        assert cur.fetchone()[0] == 0
    finally:
        conn.close()

def test_delete_transfers_and_activity(client):
    # Clear my transfers (per-party; no global clear in Phase 2)
    del_t = client.delete("/api/transfers")
    assert del_t.status_code == 200

    # Clear activity logs (host admin only; loopback client is host)
    del_a = client.delete("/api/activity")
    assert del_a.status_code == 200

    # Clear my vault files
    del_f = client.delete("/api/files")
    assert del_f.status_code == 200

def test_cascade_delete_received_file_removes_transfers(client):
    import os
    from backend.app.config import RECEIVED_DIR
    from backend.app.database import get_db

    os.makedirs(RECEIVED_DIR, exist_ok=True)
    test_file_path = os.path.join(RECEIVED_DIR, "cascade_test.txt")
    with open(test_file_path, "w") as f:
        f.write("test cascade deletion payload")

    conn = get_db()
    try:
        cur = conn.cursor()
        cur.execute(
            """INSERT OR REPLACE INTO transfers (id, file_name, file_size, transferred_bytes, total_chunks, completed_chunks, status, direction, sha256_hash)
               VALUES ('cascade-tid-1', 'cascade_test.txt', 100, 100, 1, 1, 'completed', 'receive', 'mockhash_cascade_12345')"""
        )
        cur.execute(
            """INSERT OR REPLACE INTO transfer_chunks (transfer_id, chunk_index, byte_offset, chunk_size, sha256_chunk, status)
               VALUES ('cascade-tid-1', 0, 0, 100, 'mockchunkhash', 'confirmed')"""
        )
        conn.commit()
    finally:
        conn.close()

    # Legacy row (anonymous sender, broadcast target) is host-only; the
    # host deleting it purges row, chunks and physical file.
    res = client.delete("/api/files/cascade_test.txt")
    assert res.status_code == 200
    assert res.json()["purged"] is True
    assert not os.path.exists(test_file_path)

    # Verify that the transfer and chunks were cascaded and removed
    conn = get_db()
    try:
        cur = conn.cursor()
        cur.execute("SELECT COUNT(*) FROM transfers WHERE id = 'cascade-tid-1'")
        transfer_count = cur.fetchone()[0]
        cur.execute("SELECT COUNT(*) FROM transfer_chunks WHERE transfer_id = 'cascade-tid-1'")
        chunk_count = cur.fetchone()[0]
    finally:
        conn.close()

    assert transfer_count == 0
    assert chunk_count == 0
