import {
  ServerHealth,
  Transfer,
  TransferDetail,
  ActivityLog,
  SecurityStatus,
  ReceivedFile,
  NetworkInfo,
  ConnectedDevice,
  PairingIdentity,
  PairingDevice,
  PairingRequestResult,
  PairingClaimResult,
} from '../types';

const API_BASE = '/api';

// --- Pairing token storage ---
// The token is issued by the host after pairing approval. It is sent as
// an Authorization: Bearer header on every authenticated request and is
// never placed in a URL (URLs end up in history/logs and get shared).
const TOKEN_KEY = 'atp_pairing_token';

export function getPairingToken(): string | null {
  try {
    return localStorage.getItem(TOKEN_KEY);
  } catch {
    return null;
  }
}

export function setPairingToken(token: string): void {
  try {
    localStorage.setItem(TOKEN_KEY, token);
  } catch {
    // Storage unavailable (private mode); token lives only for this page.
  }
}

export function clearPairingToken(): void {
  try {
    localStorage.removeItem(TOKEN_KEY);
  } catch {
    // Ignore
  }
}

// --- Errors ---

export class ApiError extends Error {
  status: number;
  /** Server-reported pairing status on 401s, when provided. */
  pairingStatus?: string;

  constructor(message: string, status: number, pairingStatus?: string) {
    super(message);
    this.name = 'ApiError';
    this.status = status;
    this.pairingStatus = pairingStatus;
  }
}

async function parseError(res: Response, fallback: string): Promise<ApiError> {
  const errorText = await res.text().catch(() => '');
  let message = fallback;
  let pairingStatus: string | undefined;
  try {
    const parsed = JSON.parse(errorText);
    if (typeof parsed.detail === 'string') message = parsed.detail;
    if (typeof parsed.pairing_status === 'string') pairingStatus = parsed.pairing_status;
  } catch {
    if (errorText) message = errorText;
  }
  return new ApiError(message, res.status, pairingStatus);
}

// --- Mid-session 401 handling ---
// DeviceContext registers a handler so a 401 on an authenticated route
// (e.g. the host revoked this device) transitions the pairing state
// machine instead of leaving pages polling a dead token. Pairing
// endpoints themselves are excluded: the context drives those directly
// and a 401 from /pairing/me is an expected part of the check flow.
type UnauthorizedHandler = (error: ApiError) => void;
let unauthorizedHandler: UnauthorizedHandler | null = null;

export function setUnauthorizedHandler(handler: UnauthorizedHandler | null): void {
  unauthorizedHandler = handler;
}

function notifyUnauthorized(url: string, error: ApiError): void {
  if (error.status !== 401) return;
  if (url.startsWith('/pairing/')) return;
  unauthorizedHandler?.(error);
}

interface FetchJsonOptions extends RequestInit {
  /** Send the pairing token if one is stored. Default true. */
  auth?: boolean;
}

async function fetchJson<T>(url: string, options?: FetchJsonOptions): Promise<T> {
  const { auth = true, headers, ...rest } = options ?? {};
  const token = auth ? getPairingToken() : null;
  const res = await fetch(`${API_BASE}${url}`, {
    ...rest,
    headers: {
      'Content-Type': 'application/json',
      ...(token ? { Authorization: `Bearer ${token}` } : {}),
      ...headers,
    },
  });

  if (!res.ok) {
    const error = await parseError(res, `Request failed with status ${res.status}`);
    notifyUnauthorized(url, error);
    throw error;
  }

  return res.json();
}

export const api = {
  // Health & Overview (public; aggregates only when authenticated)
  getHealth: () => fetchJson<ServerHealth>('/health'),
  getNetworkInfo: () => fetchJson<NetworkInfo>('/network-info'),

  // --- Pairing ---
  // request/status/claim are public routes authenticated by the
  // per-device request secret, so no bearer token is attached.
  requestPairing: (data: {
    device_id: string;
    device_name: string;
    device_type: string;
    request_secret_hash: string;
  }) =>
    fetchJson<PairingRequestResult>('/pairing/request', {
      method: 'POST',
      body: JSON.stringify(data),
      auth: false,
    }),

  pairingStatus: (data: { device_id: string; request_secret: string }) =>
    fetchJson<{ status: string }>('/pairing/status', {
      method: 'POST',
      body: JSON.stringify(data),
      auth: false,
    }),

  claimPairing: (data: { device_id: string; request_secret: string }) =>
    fetchJson<PairingClaimResult>('/pairing/claim', {
      method: 'POST',
      body: JSON.stringify(data),
      auth: false,
    }),

  // Withdraw a pending request. Authenticated by the same request secret
  // as status/claim; no bearer token exists yet at this point.
  cancelPairing: (data: { device_id: string; request_secret: string }) =>
    fetchJson<{ status: string }>('/pairing/cancel', {
      method: 'POST',
      body: JSON.stringify(data),
      auth: false,
    }),

  // Sends the stored token when present; loopback callers get the host
  // identity, unpaired guests get a 401.
  pairingMe: () => fetchJson<PairingIdentity>('/pairing/me'),

  // Host-admin only device management.
  listPairingDevices: () => fetchJson<PairingDevice[]>('/pairing/devices'),

  approvePairingDevice: (deviceId: string) =>
    fetchJson<{ status: string }>(`/pairing/devices/${encodeURIComponent(deviceId)}/approve`, {
      method: 'POST',
    }),

  denyPairingDevice: (deviceId: string) =>
    fetchJson<{ status: string }>(`/pairing/devices/${encodeURIComponent(deviceId)}/deny`, {
      method: 'POST',
    }),

  revokePairingDevice: (deviceId: string) =>
    fetchJson<{ status: string }>(`/pairing/devices/${encodeURIComponent(deviceId)}/revoke`, {
      method: 'POST',
    }),

  // Devices & Presence. Identity comes from the token/host session;
  // the client never asserts a device_id for authorization.
  getDevices: () => fetchJson<ConnectedDevice[]>('/devices'),
  sendHeartbeat: (data: { device_name: string; device_type?: string }) =>
    fetchJson<{ status: string; device_id: string; device_name: string }>('/devices/heartbeat', {
      method: 'POST',
      body: JSON.stringify(data),
    }),
  renameDevice: (data: { new_name: string }) =>
    fetchJson<{ status: string; device_id: string; new_name: string }>('/devices/rename', {
      method: 'POST',
      body: JSON.stringify(data),
    }),

  // Transfers (server returns only transfers the caller is a party to)
  getTransfers: (status?: string) => {
    const params = new URLSearchParams();
    if (status && status !== 'all') params.append('status', status);
    const queryString = params.toString() ? `?${params.toString()}` : '';
    return fetchJson<Transfer[]>(`/transfers${queryString}`);
  },

  getTransfer: (id: string) => fetchJson<TransferDetail>(`/transfers/${encodeURIComponent(id)}`),

  // Removes the transfer from the caller's history only; other parties
  // keep theirs. The server purges the file when the last party removes it.
  deleteTransfer: (id: string) =>
    fetchJson<{ status: string; message?: string; purged?: boolean }>(
      `/transfers/${encodeURIComponent(id)}`,
      { method: 'DELETE' }
    ),

  clearMyTransfers: () =>
    fetchJson<{ status: string; message?: string }>('/transfers', {
      method: 'DELETE',
    }),

  resumeTransfer: (id: string) =>
    fetchJson<{ message: string; transfer: Transfer }>(
      `/transfers/${encodeURIComponent(id)}/resume`,
      { method: 'POST' }
    ),

  retryTransfer: (id: string) =>
    fetchJson<{ message: string; transfer: Transfer }>(
      `/transfers/${encodeURIComponent(id)}/retry`,
      { method: 'POST' }
    ),

  initiateTransfer: async (formData: FormData) => {
    const token = getPairingToken();
    const res = await fetch(`${API_BASE}/transfers/send-client`, {
      method: 'POST',
      // No Content-Type: the browser sets the multipart boundary.
      headers: token ? { Authorization: `Bearer ${token}` } : undefined,
      body: formData,
    });
    if (!res.ok) {
      const error = await parseError(res, `Transfer failed (${res.status})`);
      notifyUnauthorized('/transfers/send-client', error);
      throw error;
    }
    return res.json();
  },

  // Files (only completed transfers the caller sent or received)
  getReceivedFiles: () => fetchJson<ReceivedFile[]>('/files'),

  deleteReceivedFile: (transferId: string) =>
    fetchJson<{ status: string; message?: string; purged?: boolean }>(
      `/files/${encodeURIComponent(transferId)}`,
      { method: 'DELETE' }
    ),

  clearMyReceivedFiles: () =>
    fetchJson<{ status: string; message?: string }>('/files', {
      method: 'DELETE',
    }),

  // Download via fetch + blob so the Authorization header is sent;
  // the token must never appear in a URL.
  downloadFile: async (transferId: string, fileName: string): Promise<void> => {
    const token = getPairingToken();
    const url = `/files/${encodeURIComponent(transferId)}/download`;
    const res = await fetch(`${API_BASE}${url}`, {
      headers: token ? { Authorization: `Bearer ${token}` } : undefined,
    });
    if (!res.ok) {
      const error = await parseError(res, `Download failed (${res.status})`);
      notifyUnauthorized(url, error);
      throw error;
    }

    let downloadName = fileName;
    const disposition = res.headers.get('Content-Disposition');
    if (disposition) {
      const utf8Match = disposition.match(/filename\*=UTF-8''([^;]+)/i);
      const plainMatch = disposition.match(/filename="?([^";]+)"?/i);
      if (utf8Match) {
        try {
          downloadName = decodeURIComponent(utf8Match[1]);
        } catch {
          downloadName = utf8Match[1];
        }
      } else if (plainMatch) {
        downloadName = plainMatch[1];
      }
    }

    const blob = await res.blob();
    const objectUrl = URL.createObjectURL(blob);
    try {
      const anchor = document.createElement('a');
      anchor.href = objectUrl;
      anchor.download = downloadName;
      document.body.appendChild(anchor);
      anchor.click();
      anchor.remove();
    } finally {
      // Give the browser a moment to start the download before revoking.
      setTimeout(() => URL.revokeObjectURL(objectUrl), 4000);
    }
  },

  // Activity Audit (only events for the caller's own transfers;
  // clearing is host-admin only)
  getActivity: (limit = 50) => fetchJson<ActivityLog[]>(`/activity?limit=${limit}`),
  clearActivity: () =>
    fetchJson<{ status: string; message?: string }>('/activity', {
      method: 'DELETE',
    }),

  // Security Status (audit_logs populated for host admin only)
  getSecurityStatus: () => fetchJson<SecurityStatus>('/security/status'),

  // Settings (readable when paired; writable by host admin only)
  getSettings: () => fetchJson<Record<string, unknown>>('/settings'),

  updateSettings: (settings: Record<string, unknown>) =>
    fetchJson<Record<string, unknown>>('/settings', {
      method: 'POST',
      body: JSON.stringify(settings),
    }),
};
