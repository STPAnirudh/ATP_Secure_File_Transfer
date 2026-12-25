import React, { useCallback, useEffect, useState } from 'react';
import {
  ShieldCheck,
  Smartphone,
  Monitor,
  Tablet,
  Check,
  X,
  Ban,
  Loader2,
  Clock,
} from 'lucide-react';
import { api } from '../services/api';
import { PairingDevice } from '../types';
import { useDevice } from '../context/DeviceContext';
import { ConfirmModal } from './ConfirmModal';
import { Notice } from './StateViews';
import { formatDateTime } from '../utils/date';

/**
 * Host-admin only: approve/deny pending pairing requests and revoke
 * paired devices. Renders nothing for guests.
 */
export const PairingPanel: React.FC = () => {
  const { isHostAdmin, deviceId } = useDevice();
  const [devices, setDevices] = useState<PairingDevice[]>([]);
  const [loading, setLoading] = useState(true);
  const [busyId, setBusyId] = useState<string | null>(null);
  const [error, setError] = useState<string | null>(null);
  const [notice, setNotice] = useState<string | null>(null);
  const [loadError, setLoadError] = useState<string | null>(null);
  const [revokeTarget, setRevokeTarget] = useState<PairingDevice | null>(null);
  const [denyTarget, setDenyTarget] = useState<PairingDevice | null>(null);

  const load = useCallback(async () => {
    try {
      const list = await api.listPairingDevices();
      setDevices(list);
      setLoadError(null);
    } catch {
      // Keep the last known list, but say so instead of presenting an
      // empty list as if no devices existed.
      setLoadError('Could not load the device list from the host. Showing the last known list; retrying automatically.');
    } finally {
      setLoading(false);
    }
  }, []);

  useEffect(() => {
    if (!isHostAdmin) return;
    void load();
    const interval = setInterval(load, 5000);
    return () => clearInterval(interval);
  }, [isHostAdmin, load]);

  if (!isHostAdmin) return null;

  const pending = devices.filter((d) => d.status === 'pending');
  const paired = devices.filter(
    (d) => d.status === 'approved' || d.status === 'approved_unclaimed'
  );
  const inactive = devices.filter(
    (d) => d.status === 'denied' || d.status === 'revoked' || d.status === 'cancelled'
  );

  const act = async (device: PairingDevice, action: 'approve' | 'deny' | 'revoke') => {
    setBusyId(device.device_id);
    setError(null);
    setNotice(null);
    try {
      if (action === 'approve') await api.approvePairingDevice(device.device_id);
      else if (action === 'deny') await api.denyPairingDevice(device.device_id);
      else await api.revokePairingDevice(device.device_id);
      await load();
      setNotice(
        action === 'approve'
          ? `Approved “${device.device_name}”. It can now connect and send or receive files.`
          : action === 'deny'
            ? `Declined “${device.device_name}”. It can request access again.`
            : `Revoked access for “${device.device_name}”.`
      );
    } catch (err: any) {
      setError(err.message || `Failed to ${action} ${device.device_name}`);
    } finally {
      setBusyId(null);
      setRevokeTarget(null);
      setDenyTarget(null);
    }
  };

  const deviceIcon = (type?: string) => {
    if (type === 'mobile') return <Smartphone className="w-4 h-4 text-agnos-vermilion" />;
    if (type === 'tablet') return <Tablet className="w-4 h-4 text-cyan-400" />;
    return <Monitor className="w-4 h-4 text-emerald-400" />;
  };

  const deviceMeta = (device: PairingDevice) => (
    <div className="text-[11px] font-mono text-zinc-400 mt-0.5 flex flex-wrap gap-x-2">
      <span className="capitalize">{device.device_type || 'device'}</span>
      {device.client_ip && <span>• {device.client_ip}</span>}
      {device.status === 'pending' && device.requested_at && (
        <span>• requested {formatDateTime(device.requested_at)}</span>
      )}
      {device.last_seen && device.status !== 'pending' && (
        <span>• last seen {formatDateTime(device.last_seen)}</span>
      )}
    </div>
  );

  return (
    <div className="agnos-card p-6 mb-6 space-y-5">
      <div className="flex items-center justify-between pb-3 border-b border-white/[0.06]">
        <div className="flex items-center gap-2">
          <ShieldCheck className="w-4 h-4 text-agnos-vermilion" />
          <h2 className="text-sm font-semibold text-white">Paired Devices</h2>
        </div>
        {pending.length > 0 && (
          <span className="px-2 py-0.5 rounded-full text-[10px] font-mono bg-amber-500/10 text-amber-400 border border-amber-500/20">
            {pending.length} waiting for approval
          </span>
        )}
      </div>

      <p className="text-xs text-zinc-400 -mt-2">
        Only devices you approve can connect, send, or receive files. Each device sees
        only its own transfers. Revoking a device cuts off its access immediately.
      </p>

      {error && <Notice tone="error">{error}</Notice>}
      {notice && <Notice tone="success">{notice}</Notice>}
      {loadError && !error && <Notice tone="error">{loadError}</Notice>}

      {loading && devices.length === 0 ? (
        <div role="status" aria-live="polite" className="flex items-center gap-2 text-xs text-zinc-400 py-2">
          <Loader2 className="w-4 h-4 animate-spin" aria-hidden="true" />
          Loading devices…
        </div>
      ) : (
        <>
          {/* Pending requests */}
          {pending.length > 0 && (
            <div className="space-y-2">
              <div className="text-[11px] font-mono uppercase tracking-wider text-amber-400">
                Waiting for approval
              </div>
              {pending.map((device) => (
                <div
                  key={device.device_id}
                  className="p-3.5 rounded-xl bg-amber-500/5 border border-amber-500/20 flex flex-col sm:flex-row sm:items-center justify-between gap-3"
                >
                  <div className="flex items-center gap-3 min-w-0">
                    <div className="w-9 h-9 rounded-xl bg-white/[0.05] border border-white/[0.08] flex items-center justify-center flex-shrink-0">
                      {deviceIcon(device.device_type)}
                    </div>
                    <div className="min-w-0">
                      <div className="text-sm font-semibold text-white truncate">
                        {device.device_name}
                      </div>
                      {deviceMeta(device)}
                    </div>
                  </div>
                  <div className="flex items-center gap-2 flex-shrink-0">
                    <button
                      type="button"
                      aria-label={`Approve pairing for ${device.device_name}`}
                      onClick={() => act(device, 'approve')}
                      disabled={busyId === device.device_id}
                      className="inline-flex items-center gap-1.5 px-4 py-2 rounded-full text-xs font-semibold bg-emerald-500 hover:bg-emerald-600 text-white disabled:opacity-50 transition-colors"
                    >
                      {busyId === device.device_id ? (
                        <Loader2 className="w-3.5 h-3.5 animate-spin" />
                      ) : (
                        <Check className="w-3.5 h-3.5" />
                      )}
                      Approve
                    </button>
                    <button
                      type="button"
                      aria-label={`Deny pairing for ${device.device_name}`}
                      onClick={() => setDenyTarget(device)}
                      disabled={busyId === device.device_id}
                      className="inline-flex items-center gap-1.5 px-4 py-2 rounded-full text-xs font-medium bg-white/[0.05] hover:bg-rose-500/15 text-zinc-300 hover:text-rose-400 border border-white/[0.08] disabled:opacity-50 transition-colors"
                    >
                      <X className="w-3.5 h-3.5" />
                      Deny
                    </button>
                  </div>
                </div>
              ))}
            </div>
          )}

          {/* Paired devices */}
          <div className="space-y-2">
            <div className="text-[11px] font-mono uppercase tracking-wider text-zinc-500">
              Approved devices
            </div>
            {paired.length === 0 ? (
              <div className="text-xs text-zinc-500 py-1">No approved devices yet.</div>
            ) : (
              paired.map((device) => (
                <div
                  key={device.device_id}
                  className="p-3.5 rounded-xl bg-white/[0.02] border border-white/[0.06] flex flex-col sm:flex-row sm:items-center justify-between gap-3"
                >
                  <div className="flex items-center gap-3 min-w-0">
                    <div className="w-9 h-9 rounded-xl bg-white/[0.05] border border-white/[0.08] flex items-center justify-center flex-shrink-0">
                      {deviceIcon(device.device_type)}
                    </div>
                    <div className="min-w-0">
                      <div className="flex items-center gap-2 flex-wrap">
                        <span className="text-sm font-semibold text-white truncate">
                          {device.device_name}
                        </span>
                        {device.is_host && (
                          <span className="px-1.5 py-0.5 rounded text-[10px] font-mono bg-agnos-vermilion/15 text-agnos-vermilion">
                            Host
                          </span>
                        )}
                        {device.device_id === deviceId && !device.is_host && (
                          <span className="px-1.5 py-0.5 rounded text-[10px] font-mono bg-white/[0.06] text-zinc-400">
                            This device
                          </span>
                        )}
                        {device.status === 'approved_unclaimed' && (
                          <span className="inline-flex items-center gap-1 px-1.5 py-0.5 rounded text-[10px] font-mono bg-amber-500/10 text-amber-400">
                            <Clock className="w-2.5 h-2.5" />
                            Approved — waiting to connect
                          </span>
                        )}
                        <span
                          role="img"
                          aria-label={device.active ? 'Online now' : 'Offline'}
                          className={`w-2 h-2 rounded-full ${
                            device.active ? 'bg-emerald-400 animate-pulse' : 'bg-zinc-600'
                          }`}
                          title={device.active ? 'Online now' : 'Offline'}
                        />
                      </div>
                      {deviceMeta(device)}
                    </div>
                  </div>
                  {!device.is_host && (
                    <button
                      type="button"
                      aria-label={`Revoke access for ${device.device_name}`}
                      onClick={() => setRevokeTarget(device)}
                      disabled={busyId === device.device_id}
                      className="inline-flex items-center gap-1.5 px-3.5 py-1.5 rounded-full text-xs font-medium text-zinc-400 hover:text-rose-400 bg-white/[0.04] hover:bg-rose-500/10 border border-white/[0.08] disabled:opacity-50 transition-colors flex-shrink-0 self-start sm:self-auto"
                    >
                      <Ban className="w-3.5 h-3.5" />
                      Revoke
                    </button>
                  )}
                </div>
              ))
            )}
          </div>

          {/* Denied / revoked */}
          {inactive.length > 0 && (
            <div className="space-y-2">
              <div className="text-[11px] font-mono uppercase tracking-wider text-zinc-500">
                Denied, revoked or cancelled
              </div>
              {inactive.map((device) => (
                <div
                  key={device.device_id}
                  className="p-3 rounded-xl bg-white/[0.01] border border-white/[0.04] flex items-center justify-between gap-3 opacity-70"
                >
                  <div className="flex items-center gap-3 min-w-0">
                    <div className="w-8 h-8 rounded-lg bg-white/[0.03] border border-white/[0.06] flex items-center justify-center flex-shrink-0">
                      {deviceIcon(device.device_type)}
                    </div>
                    <div className="min-w-0">
                      <div className="text-xs font-medium text-zinc-300 truncate">
                        {device.device_name}
                      </div>
                      {deviceMeta(device)}
                    </div>
                  </div>
                  <span className="px-2 py-0.5 rounded-full text-[10px] font-mono bg-rose-500/10 text-rose-400 border border-rose-500/20 capitalize flex-shrink-0">
                    {device.status}
                  </span>
                </div>
              ))}
              <p className="text-[11px] text-zinc-500">
                These devices can request access again; you'll be asked to approve them.
              </p>
            </div>
          )}
        </>
      )}

      <ConfirmModal
        isOpen={!!denyTarget}
        title="Deny pairing request"
        message={
          denyTarget
            ? `Deny access for “${denyTarget.device_name}”? It will not be able to send or receive files. It can request access again, and you'll be asked to approve it.`
            : ''
        }
        confirmLabel="Deny request"
        cancelLabel="Keep waiting"
        isDestructive={true}
        onConfirm={async () => { if (denyTarget) await act(denyTarget, 'deny'); }}
        onCancel={() => setDenyTarget(null)}
      />

      <ConfirmModal
        isOpen={!!revokeTarget}
        title="Revoke device access"
        message={
          revokeTarget
            ? `Revoke access for “${revokeTarget.device_name}”? It will be disconnected immediately and will no longer see its transfers. It can request access again, and you'll need to approve it.`
            : ''
        }
        confirmLabel="Revoke"
        cancelLabel="Cancel"
        isDestructive={true}
        onConfirm={async () => { if (revokeTarget) await act(revokeTarget, 'revoke'); }}
        onCancel={() => setRevokeTarget(null)}
      />
    </div>
  );
};
