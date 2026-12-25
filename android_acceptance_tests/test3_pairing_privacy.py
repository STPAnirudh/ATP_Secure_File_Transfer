"""Test 3: pairing and privacy (Phase 2).

Added in Phase 3 -- the suite previously skipped from test2 to test4,
and pairing/ACL behaviour had no on-device acceptance coverage.

Scenario, against the phone host:
  1. An unapproved device is blocked: no-token HTTP is 401, its TCP
     transfer is refused at AUTH, and it can withdraw its own pending
     request via POST /api/pairing/cancel (after which /status 404s).
  2. An approved device (this desktop) sends a direct transfer to the
     phone host and sees it in its own transfer list/detail.
  3. A third approved device cannot see that transfer: absent from
     its list, detail and download both 404 (existence not leaked).

Step 3 needs a second approval on the phone (a separate identity is
cached next to the main one), unless ATP_THIRD_DEVICE_ID /
ATP_THIRD_DEVICE_TOKEN provide a pre-paired third device.
"""
import os
import secrets
import tempfile
import uuid
from pathlib import Path

from atp_acceptance import (ensure_paired, generate_file, http_request,
                            pairing_cancel, pairing_request, pairing_status,
                            parse_config, server_sha256, tcp_client,
                            verify_token)


def test_unapproved_blocked(cfg):
    print("\n--- 3.1 Unapproved device is blocked ---")
    base = cfg.phone_base_url
    status, _ = http_request("GET", f"{base}/api/transfers")
    assert status == 401, f"Expected 401 without token, got {status}"
    print("[OK] HTTP transfer list without a token -> 401")

    device_id = "acceptance_unapproved_" + uuid.uuid4().hex[:8]
    secret = secrets.token_urlsafe(32)
    status, payload = pairing_request(base, device_id,
                                      "ATP Acceptance (unapproved)", secret)
    assert status == 200 and payload["status"] == "pending", payload
    print(f"[OK] Pairing request pending for {device_id} "
          "(do NOT approve it on the phone)")

    from backend.app.tcp_engine.protocol import ProtocolError
    with tempfile.TemporaryDirectory(prefix="atp-acceptance-") as tmp:
        path = Path(tmp) / "unapproved.bin"
        generate_file(path, 64 * 1024)
        client = tcp_client(cfg, {"device_id": device_id, "token": ""})
        try:
            client.send_file(str(path))
            raise AssertionError("Unapproved device sent a file!")
        except ProtocolError as err:
            print(f"[OK] TCP transfer refused for unapproved device: {err}")

    status, payload = pairing_cancel(base, device_id, secret)
    assert status == 200 and payload["status"] == "cancelled", payload
    status, _ = pairing_status(base, device_id, secret)
    assert status == 404, f"Expected 404 after cancel, got {status}"
    print("[OK] Pending request cancelled by its owner; /status now 404")


def test_approved_direct_and_isolation(cfg):
    print("\n--- 3.2 Approved direct transfer ---")
    base = cfg.phone_base_url
    identity = ensure_paired(cfg)
    with tempfile.TemporaryDirectory(prefix="atp-acceptance-") as tmp:
        path = Path(tmp) / "pairing_privacy.bin"
        expected_hash = generate_file(path, 1024 * 1024)
        result = tcp_client(cfg, identity).send_file(str(path))
    assert server_sha256(result) == expected_hash
    transfer_id = result.get("transfer_id")
    assert transfer_id, f"No transfer_id in result: {result}"
    print(f"[OK] Direct transfer {transfer_id} hash-verified on phone")

    status, listing = http_request("GET", f"{base}/api/transfers",
                                   token=identity["token"])
    assert status == 200 and any(t["id"] == transfer_id for t in listing)
    status, _ = http_request("GET", f"{base}/api/transfers/{transfer_id}",
                             token=identity["token"])
    assert status == 200
    print("[OK] Sender sees the transfer in list and detail")

    print("\n--- 3.3 Third-device isolation ---")
    third_id = os.getenv("ATP_THIRD_DEVICE_ID")
    third_token = os.getenv("ATP_THIRD_DEVICE_TOKEN")
    if third_id and third_token and verify_token(base, third_token):
        third = {"device_id": third_id, "token": third_token}
        print(f"[pairing] Using ATP_THIRD_DEVICE_ID identity {third_id}")
    else:
        print("[pairing] A second identity is needed; approve "
              "'ATP Acceptance (third device)' on the phone.")
        third = ensure_paired(
            cfg, device_name="ATP Acceptance (third device)",
            state_key=f"{base}#third")
    assert third["device_id"] != identity["device_id"]

    status, listing = http_request("GET", f"{base}/api/transfers",
                                   token=third["token"])
    assert status == 200
    assert all(t["id"] != transfer_id for t in listing), (
        "Third device can see a transfer it is not a party to!")
    status, _ = http_request("GET", f"{base}/api/transfers/{transfer_id}",
                             token=third["token"])
    assert status == 404, f"Expected 404 for third device, got {status}"
    status, _ = http_request(
        "GET", f"{base}/api/files/{transfer_id}/download",
        token=third["token"])
    assert status == 404, f"Expected download 404, got {status}"
    print("[OK] Third device: not listed, detail 404, download 404")


def main():
    cfg, _args = parse_config(__doc__)
    print("=== TEST 3: PAIRING & PRIVACY ===")
    test_unapproved_blocked(cfg)
    test_approved_direct_and_isolation(cfg)
    print("\n[PASS] Test 3: pairing gate, approved transfer and "
          "third-device isolation verified")


if __name__ == "__main__":
    main()
