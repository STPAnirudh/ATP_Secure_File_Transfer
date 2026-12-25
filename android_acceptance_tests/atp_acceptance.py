"""Shared configuration and helpers for the ATP Android acceptance tests.

These scripts run on the desktop against a phone that is hosting ATP
(Android app in hosting mode, same Wi-Fi/LAN). Phase 2 pairing applies:
the desktop is just another paired device, so every script first makes
sure this desktop has an approved identity on the phone host:

  1. ATP_DEVICE_ID + ATP_DEVICE_TOKEN env vars, if set (pre-paired), or
  2. a token cached from a previous run (state file, see below), or
  3. a fresh pairing request — approve "ATP Acceptance (desktop)" on
     the phone when prompted; the script polls and claims its token.

Configuration (CLI flags override env vars, which override defaults):
  --phone-ip / ATP_PHONE_IP          phone LAN IP   (default 192.168.1.6)
  --phone-http-port / ATP_PHONE_HTTP_PORT            (default 8000)
  --phone-tcp-port / ATP_PHONE_TCP_PORT              (default 9000)
  --desktop-ip / ATP_DESKTOP_IP      this PC's LAN IP (default: auto)
  --adb-path / ATP_ADB_PATH          adb executable (default: PATH,
                                     else the usual Windows SDK path)
  --received-dir / ATP_RECEIVED_DIR  where test2 saves the downloaded
                                     file (default: <repo>/data/received)
  ATP_DEVICE_ID / ATP_DEVICE_TOKEN   pre-paired identity on the phone
  ATP_DEVICE_NAME                    pairing request name
  ATP_ACCEPTANCE_STATE               token cache file
                                     (default ~/.atp-acceptance.json)
  ATP_PAIRING_TIMEOUT                seconds to wait for host approval
                                     (default 180)

Only the Python standard library plus the repo's backend package are
used; no third-party packages are required.
"""
import argparse
import hashlib
import json
import os
import secrets
import shutil
import socket
import sys
import time
import urllib.error
import urllib.request
import uuid
from dataclasses import dataclass
from pathlib import Path

TESTS_DIR = Path(__file__).resolve().parent
REPO_ROOT = TESTS_DIR.parent
if str(REPO_ROOT) not in sys.path:
    sys.path.insert(0, str(REPO_ROOT))

WINDOWS_ADB_DEFAULT = (
    r"C:\Users\stpan\AppData\Local\Android\Sdk\platform-tools\adb.exe"
)


def _env(name, default=None):
    value = os.getenv(name)
    return value if value not in (None, "") else default


def detect_lan_ip():
    try:
        sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        sock.connect(("8.8.8.8", 80))
        ip = sock.getsockname()[0]
        sock.close()
        return ip
    except OSError:
        return "127.0.0.1"


def default_adb_path():
    return (
        _env("ATP_ADB_PATH")
        or shutil.which("adb")
        or WINDOWS_ADB_DEFAULT
    )


@dataclass
class Config:
    phone_ip: str
    phone_http_port: int
    phone_tcp_port: int
    desktop_ip: str
    adb_path: str
    received_dir: Path
    device_name: str = "ATP Acceptance (desktop)"

    @property
    def phone_base_url(self):
        return f"http://{self.phone_ip}:{self.phone_http_port}"


def add_common_args(parser):
    parser.add_argument("--phone-ip", default=_env("ATP_PHONE_IP", "192.168.1.6"),
                        help="phone LAN IP (env ATP_PHONE_IP)")
    parser.add_argument("--phone-http-port", type=int,
                        default=int(_env("ATP_PHONE_HTTP_PORT", "8000")))
    parser.add_argument("--phone-tcp-port", type=int,
                        default=int(_env("ATP_PHONE_TCP_PORT", "9000")))
    parser.add_argument("--desktop-ip",
                        default=_env("ATP_DESKTOP_IP") or detect_lan_ip(),
                        help="this PC's LAN IP (env ATP_DESKTOP_IP)")
    parser.add_argument("--adb-path", default=default_adb_path(),
                        help="adb executable (env ATP_ADB_PATH)")
    parser.add_argument(
        "--received-dir",
        default=_env("ATP_RECEIVED_DIR", str(REPO_ROOT / "data" / "received")),
        help="desktop received-files dir (env ATP_RECEIVED_DIR)")
    return parser


def config_from_args(args):
    return Config(
        phone_ip=args.phone_ip,
        phone_http_port=args.phone_http_port,
        phone_tcp_port=args.phone_tcp_port,
        desktop_ip=args.desktop_ip,
        adb_path=args.adb_path,
        received_dir=Path(args.received_dir),
        device_name=_env("ATP_DEVICE_NAME", "ATP Acceptance (desktop)"),
    )


def parse_config(description, extra=None):
    """Parse CLI args (common + optional script-specific) into a Config.

    `extra` is a callable taking the ArgumentParser to add its own flags.
    Returns (config, args).
    """
    parser = argparse.ArgumentParser(description=description)
    add_common_args(parser)
    if extra is not None:
        extra(parser)
    args = parser.parse_args()
    return config_from_args(args), args


# ---------------------------------------------------------------------------
# Small HTTP client (stdlib only)
# ---------------------------------------------------------------------------

class HttpError(Exception):
    def __init__(self, status, body):
        super().__init__(f"HTTP {status}: {body[:300]}")
        self.status = status
        self.body = body


def http_request(method, url, json_body=None, token=None, timeout=30,
                 raw_body=None, content_type=None):
    """Returns (status, parsed_json_or_text). Never raises for HTTP errors."""
    data = raw_body
    headers = {}
    if json_body is not None:
        data = json.dumps(json_body).encode("utf-8")
        headers["Content-Type"] = "application/json"
    if content_type:
        headers["Content-Type"] = content_type
    if token:
        headers["Authorization"] = f"Bearer {token}"
    req = urllib.request.Request(url, data=data, headers=headers,
                                 method=method)
    try:
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            body = resp.read()
            status = resp.status
    except urllib.error.HTTPError as err:
        body = err.read()
        status = err.code
    try:
        return status, json.loads(body.decode("utf-8"))
    except (ValueError, UnicodeDecodeError):
        return status, body.decode("utf-8", "replace")


def http_json(method, url, json_body=None, token=None, timeout=30):
    status, payload = http_request(method, url, json_body=json_body,
                                   token=token, timeout=timeout)
    if status >= 400:
        raise HttpError(status, json.dumps(payload) if not isinstance(
            payload, str) else payload)
    return payload


def http_upload_file(url, file_path, form_fields=None, token=None,
                     timeout=300):
    """Multipart POST of one file field named 'file' plus form fields."""
    boundary = "atp-acceptance-" + uuid.uuid4().hex
    path = Path(file_path)
    parts = []
    for name, value in (form_fields or {}).items():
        parts.append(
            f"--{boundary}\r\nContent-Disposition: form-data; "
            f'name="{name}"\r\n\r\n{value}\r\n'.encode("utf-8"))
    parts.append(
        f"--{boundary}\r\nContent-Disposition: form-data; "
        f'name="file"; filename="{path.name}"\r\n'
        "Content-Type: application/octet-stream\r\n\r\n".encode("utf-8"))
    parts.append(path.read_bytes())
    parts.append(f"\r\n--{boundary}--\r\n".encode("utf-8"))
    status, payload = http_request(
        "POST", url, raw_body=b"".join(parts), token=token,
        timeout=timeout,
        content_type=f"multipart/form-data; boundary={boundary}")
    if status >= 400:
        raise HttpError(status, json.dumps(payload) if not isinstance(
            payload, str) else payload)
    return payload


def http_download(url, dest_path, token=None, timeout=300):
    headers = {"Authorization": f"Bearer {token}"} if token else {}
    req = urllib.request.Request(url, headers=headers, method="GET")
    try:
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            data = resp.read()
    except urllib.error.HTTPError as err:
        raise HttpError(err.code, err.read().decode("utf-8", "replace"))
    dest = Path(dest_path)
    dest.parent.mkdir(parents=True, exist_ok=True)
    dest.write_bytes(data)
    return dest


# ---------------------------------------------------------------------------
# Pairing (Phase 2): request -> host approves on phone -> claim token
# ---------------------------------------------------------------------------

def _state_path():
    return Path(_env("ATP_ACCEPTANCE_STATE",
                     str(Path.home() / ".atp-acceptance.json")))


def _load_state():
    try:
        return json.loads(_state_path().read_text(encoding="utf-8"))
    except (OSError, ValueError):
        return {}


def _save_state(state):
    path = _state_path()
    path.write_text(json.dumps(state, indent=2), encoding="utf-8")
    try:
        os.chmod(path, 0o600)  # holds a pairing token; best effort
    except OSError:
        pass


def pairing_request(base_url, device_id, device_name, secret,
                    device_type="desktop"):
    return http_request("POST", f"{base_url}/api/pairing/request", {
        "device_id": device_id,
        "device_name": device_name,
        "device_type": device_type,
        "request_secret_hash": hashlib.sha256(secret.encode()).hexdigest(),
    })


def pairing_status(base_url, device_id, secret):
    return http_request("POST", f"{base_url}/api/pairing/status",
                        {"device_id": device_id, "request_secret": secret})


def pairing_claim(base_url, device_id, secret):
    return http_request("POST", f"{base_url}/api/pairing/claim",
                        {"device_id": device_id, "request_secret": secret})


def pairing_cancel(base_url, device_id, secret):
    return http_request("POST", f"{base_url}/api/pairing/cancel",
                        {"device_id": device_id, "request_secret": secret})


def verify_token(base_url, token):
    """Return the identity dict for a Bearer token, or None."""
    if not token:
        return None
    status, payload = http_request("GET", f"{base_url}/api/pairing/me",
                                   token=token, timeout=10)
    return payload if status == 200 and isinstance(payload, dict) else None


def ensure_paired(cfg, device_name=None, state_key=None):
    """Return {'device_id', 'token', 'device_name'} approved on the phone.

    Uses ATP_DEVICE_ID/ATP_DEVICE_TOKEN if set, then the cached state
    file, then a fresh pairing request that a human approves on the
    phone host. `state_key` lets a script keep a second identity
    (test3's third device) alongside the main one.
    """
    base_url = cfg.phone_base_url
    name = device_name or cfg.device_name
    key = state_key or base_url

    env_id, env_token = _env("ATP_DEVICE_ID"), _env("ATP_DEVICE_TOKEN")
    if env_id and env_token and state_key is None:
        identity = verify_token(base_url, env_token)
        if identity and identity.get("device_id") == env_id:
            print(f"[pairing] Using ATP_DEVICE_ID identity {env_id}")
            return {"device_id": env_id, "token": env_token,
                    "device_name": identity.get("device_name", name)}
        print("[pairing] ATP_DEVICE_ID/ATP_DEVICE_TOKEN not accepted by "
              "the phone; falling back to cached/fresh pairing")

    state = _load_state()
    cached = state.get(key) or {}
    if cached.get("token"):
        identity = verify_token(base_url, cached["token"])
        if identity:
            print(f"[pairing] Reusing cached identity "
                  f"{identity['device_id']} ({identity.get('device_name')})")
            return {"device_id": identity["device_id"],
                    "token": cached["token"],
                    "device_name": identity.get("device_name", name)}
        print("[pairing] Cached token no longer valid (revoked?); "
              "requesting pairing again")

    device_id = "acceptance_" + uuid.uuid4().hex[:12]
    secret = secrets.token_urlsafe(32)
    status, payload = pairing_request(base_url, device_id, name, secret)
    if status != 200:
        raise HttpError(status, json.dumps(payload))
    print(f"[pairing] Requested pairing as '{name}' ({device_id}).")
    print("[pairing] >>> Approve this device on the phone host now <<<")
    timeout = int(_env("ATP_PAIRING_TIMEOUT", "180"))
    deadline = time.time() + timeout
    while time.time() < deadline:
        status, payload = pairing_status(base_url, device_id, secret)
        current = payload.get("status") if isinstance(payload, dict) else None
        if current == "approved_unclaimed":
            break
        if current in ("denied", "revoked"):
            raise RuntimeError(f"Pairing was {current} by the host")
        if status == 404:
            raise RuntimeError("Pairing request disappeared (cancelled?)")
        time.sleep(2)
    else:
        raise TimeoutError(
            f"No host approval within {timeout}s. Approve '{name}' on "
            "the phone, or set ATP_DEVICE_ID/ATP_DEVICE_TOKEN.")

    status, payload = pairing_claim(base_url, device_id, secret)
    if status != 200 or not payload.get("token"):
        raise HttpError(status, json.dumps(payload))
    identity = {"device_id": device_id, "token": payload["token"],
                "device_name": name}
    state[key] = identity
    _save_state(state)
    print(f"[pairing] Approved and claimed token for {device_id} "
          f"(cached in {_state_path()})")
    return identity


def host_device_id(cfg):
    """The phone host's own device_id, from the public health endpoint."""
    payload = http_json("GET", f"{cfg.phone_base_url}/api/health",
                        timeout=10)
    return payload.get("host_device_id")


def tcp_client(cfg, identity):
    """TcpTransferClient to the phone, authenticated as `identity`."""
    from backend.app.tcp_engine.client import TcpTransferClient
    return TcpTransferClient(host=cfg.phone_ip, port=cfg.phone_tcp_port,
                             device_id=identity["device_id"],
                             token=identity["token"])


# ---------------------------------------------------------------------------
# File helpers
# ---------------------------------------------------------------------------

def generate_file(path, size_bytes):
    """Write a pseudo-random file; return its SHA-256 hex digest."""
    path = Path(path)
    chunk = os.urandom(1024 * 1024)
    remaining = size_bytes
    hasher = hashlib.sha256()
    with open(path, "wb") as f:
        while remaining > 0:
            block = chunk[:min(remaining, len(chunk))]
            f.write(block)
            hasher.update(block)
            remaining -= len(block)
    return hasher.hexdigest()


def sha256_file(path):
    hasher = hashlib.sha256()
    with open(path, "rb") as f:
        for block in iter(lambda: f.read(1024 * 1024), b""):
            hasher.update(block)
    return hasher.hexdigest()


def server_sha256(result):
    return (result.get("server_response", {}).get("sha256")
            or result.get("sha256"))
