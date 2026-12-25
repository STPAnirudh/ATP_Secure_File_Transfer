export type TransferStatus = 'pending' | 'in_progress' | 'interrupted' | 'completed' | 'failed';
export type TransferDirection = 'upload' | 'download';

// --- Pairing (Phase 2) ---

/** Status values the server reports for a paired device. */
export type PairingDeviceStatus =
  | 'pending'
  | 'approved'
  | 'approved_unclaimed'
  | 'denied'
  | 'revoked'
  | 'cancelled';

/** Client-side pairing state machine (see DeviceContext). */
export type PairingState =
  | 'checking'
  | 'unpaired'
  | 'pending'
  | 'denied'
  | 'revoked'
  | 'approved'
  | 'host';

/** Identity returned by GET /api/pairing/me. */
export interface PairingIdentity {
  device_id: string;
  device_name: string;
  device_type: string;
  is_host: boolean;
  is_host_admin: boolean;
  status: PairingDeviceStatus | string;
}

/** Row returned by GET /api/pairing/devices (host admin only). */
export interface PairingDevice {
  device_id: string;
  device_name: string;
  device_type: string;
  status: PairingDeviceStatus | string;
  is_host: boolean;
  client_ip?: string;
  requested_at?: string;
  approved_at?: string;
  last_seen?: string;
  active?: boolean;
}

export interface PairingRequestResult {
  status: PairingDeviceStatus | string;
  device_id: string;
  device_name?: string;
}

export interface PairingClaimResult {
  status: PairingDeviceStatus | string;
  token: string;
  device_id: string;
  device_name?: string;
}

// --- Transfers & files ---

/** Per-recipient delivery state. 'partial' is a sender-side aggregate. */
export type DeliveryStatus = 'pending' | 'delivered' | 'failed' | 'partial';

export interface TransferRecipient {
  device_id: string;
  device_name: string;
  status: 'pending' | 'delivered' | 'failed' | string;
  delivered_at?: string;
}

export interface Transfer {
  id: string;
  file_name: string;
  file_size: number;
  total_chunks: number;
  transferred_bytes: number;
  completed_chunks: number;
  sha256_hash: string;
  status: TransferStatus;
  direction: TransferDirection;
  client_ip?: string;
  session_key_fingerprint?: string;
  error_message?: string;
  target_device_id?: string;
  sender_device_id?: string;
  sender_name?: string;
  target_name?: string;
  is_broadcast?: boolean;
  recipients?: TransferRecipient[];
  /** Sender: aggregate across recipients. Recipient: own delivery state. */
  delivery_status?: DeliveryStatus | string;
  created_at: string;
  updated_at: string;
}

export interface TransferChunk {
  transfer_id: string;
  chunk_index: number;
  byte_offset: number;
  chunk_size: number;
  sha256_chunk?: string;
  status: string;
  created_at: string;
}

export interface TransferDetail extends Transfer {
  chunks: TransferChunk[];
}

export interface ActivityLog {
  id: number;
  transfer_id?: string;
  actor_device_id?: string;
  event_type: string;
  details: string;
  severity: 'info' | 'warning' | 'error' | 'success';
  timestamp: string;
}

export interface SecurityAuditItem {
  id: number;
  event: string;
  client_id?: string;
  cipher_suite: string;
  key_exchange: string;
  status: string;
  details: string;
  timestamp: string;
}

export interface SecurityStatus {
  cipher_suite: string;
  key_exchange: string;
  nonce_length_bytes: number;
  tag_length_bytes: number;
  sha256_integrity_enforced: boolean;
  resumable_verification_enforced: boolean;
  active_sessions_count: number;
  total_authenticated_chunks: number;
  /** Only populated for the host admin; empty list for guests. */
  audit_logs?: SecurityAuditItem[];
}

export interface ReceivedFile {
  name: string;
  size: number;
  transfer_id: string;
  sha256_hash: string;
  target_device_id?: string;
  sender_device_id?: string;
  sender_name?: string;
  target_name?: string;
  is_broadcast?: boolean;
  recipients?: TransferRecipient[];
  delivery_status?: DeliveryStatus | string;
  verified: boolean;
  received_at: string;
}

export interface ConnectedDevice {
  device_id: string;
  device_name: string;
  device_type: 'desktop' | 'mobile' | 'tablet';
  client_ip: string;
  last_seen: string;
  is_host?: boolean;
}

export interface ServerHealth {
  status: string;
  version: string;
  uptime_seconds?: number;
  uptime?: number;
  tcp_port: number;
  tcp_active_connections: number;
  active_devices_count?: number;
  device_name?: string;
  lan_available?: boolean;
  local_ip?: string;
  network_url?: string;
  // Transfer aggregates are only present for authenticated callers;
  // the public health response omits them.
  active_transfers_count?: number;
  completed_transfers_count?: number;
  interrupted_transfers_count?: number;
  total_bytes_transferred?: number;
  database_status?: string;
}

export interface NetworkInfo {
  local_ip: string;
  lan_available?: boolean;
  device_name?: string;
  http_host: string;
  http_port: number;
  tcp_host: string;
  tcp_port: number;
  network_url: string;
  local_url: string;
}
