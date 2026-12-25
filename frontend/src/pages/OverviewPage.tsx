import React, { useEffect, useState } from 'react';
import { Link } from 'react-router-dom';
import {
  Server,
  ArrowUpRight,
  CheckCircle2,
  HardDrive,
  RefreshCw,
  UploadCloud,
  Activity,
  ArrowRight,
  Smartphone,
  Edit3,
  Check,
  Wifi,
} from 'lucide-react';
import { AppShell } from '../components/AppShell';
import { TransferCard } from '../components/TransferCard';
import { StatusBadge } from '../components/StatusBadge';
import { NetworkQrCard } from '../components/NetworkQrCard';
import { ConfirmModal } from '../components/ConfirmModal';
import { EmptyState, LoadingState, Notice, NoticeTone } from '../components/StateViews';
import { api } from '../services/api';
import { ServerHealth, Transfer, ActivityLog } from '../types';
import { useDevice } from '../context/DeviceContext';
import { formatTime } from '../utils/date';

export const OverviewPage: React.FC = () => {
  const { deviceId, deviceName, renameDevice, connectedDevices, isHostAdmin, pendingPairingCount } = useDevice();
  const [health, setHealth] = useState<ServerHealth | null>(null);
  const [transfers, setTransfers] = useState<Transfer[]>([]);
  const [activities, setActivities] = useState<ActivityLog[]>([]);
  const [loading, setLoading] = useState(true);
  const [loadError, setLoadError] = useState<string | null>(null);
  const [actionMessage, setActionMessage] = useState<{ tone: NoticeTone; text: string } | null>(null);

  const showMessage = (tone: NoticeTone, text: string) => {
    setActionMessage({ tone, text });
    setTimeout(() => setActionMessage(null), 4000);
  };

  const [editingName, setEditingName] = useState(false);
  const [customNameInput, setCustomNameInput] = useState(deviceName);
  const [savingName, setSavingName] = useState(false);
  const [confirmState, setConfirmState] = useState<{
    isOpen: boolean;
    title: string;
    message: string;
    onConfirm: () => void;
  }>({
    isOpen: false,
    title: '',
    message: '',
    onConfirm: () => {},
  });

  const loadData = async () => {
    try {
      const results = await Promise.allSettled([
        api.getHealth(),
        api.getTransfers('all'),
        api.getActivity(6),
      ]);
      const [h, t, a] = results;
      if (h.status === 'fulfilled') setHealth(h.value);
      if (t.status === 'fulfilled') setTransfers(t.value);
      if (a.status === 'fulfilled') setActivities(a.value);
      // Only call it an error when nothing loaded; a partial failure
      // keeps the last known data on screen.
      setLoadError(
        results.every((r) => r.status === 'rejected')
          ? 'Could not reach the host. Check that ATP is running and this device is on the same Wi-Fi network, then try again.'
          : null
      );
    } finally {
      setLoading(false);
    }
  };

  useEffect(() => {
    loadData();
    const interval = setInterval(loadData, 4000);
    return () => clearInterval(interval);
  }, [deviceId]);

  const handleSaveRename = async () => {
    if (!customNameInput.trim()) return;
    setSavingName(true);
    try {
      await renameDevice(customNameInput.trim());
      setEditingName(false);
    } finally {
      setSavingName(false);
    }
  };

  const handleResume = async (id: string) => {
    try {
      await api.resumeTransfer(id);
      showMessage('success', 'Transfer resumed.');
      loadData();
    } catch (err: any) {
      showMessage('error', `Resume failed: ${err.message || 'unknown error'}`);
    }
  };

  const handleRetry = async (id: string) => {
    try {
      await api.retryTransfer(id);
      showMessage('success', 'Transfer restarted.');
      loadData();
    } catch (err: any) {
      showMessage('error', `Retry failed: ${err.message || 'unknown error'}`);
    }
  };

  const promptDeleteTransfer = (id: string) => {
    const target = transfers.find((t) => t.id === id);
    setConfirmState({
      isOpen: true,
      title: 'Remove from your history',
      message: `Remove "${target?.file_name || id.slice(0, 8)}" from your history? Other people on this transfer keep their own copy — this only removes yours.`,
      onConfirm: async () => {
        try {
          await api.deleteTransfer(id);
          showMessage('success', 'Removed from your history.');
          loadData();
        } catch (err: any) {
          showMessage('error', `Remove failed: ${err.message || 'unknown error'}`);
        } finally {
          setConfirmState((prev) => ({ ...prev, isOpen: false }));
        }
      },
    });
  };

  const formatBytes = (bytes: number) => {
    if (!bytes || bytes === 0) return '0 B';
    const k = 1024;
    const sizes = ['B', 'KB', 'MB', 'GB', 'TB'];
    const i = Math.floor(Math.log(bytes) / Math.log(k));
    return parseFloat((bytes / Math.pow(k, i)).toFixed(2)) + ' ' + sizes[i];
  };

  const activeTransfers = transfers.filter((t) => t.status === 'in_progress');
  const completedTransfers = transfers.filter((t) => t.status === 'completed');
  const interruptedTransfers = transfers.filter((t) => t.status === 'interrupted');

  // Active-device list is the single source of truth (heartbeat within
  // 60s); health count is only a fallback before the list first loads.
  const totalDevicesOnline = connectedDevices.length > 0
    ? connectedDevices.length
    : (health?.active_devices_count ?? 1);

  return (
    <AppShell>
      {/* Overview Top Header */}
      <div className="flex flex-col sm:flex-row sm:items-center justify-between gap-4 mb-8">
        <div>
          <span className="agnos-badge mb-2">
            <span className="w-1.5 h-1.5 rounded-full bg-agnos-vermilion"></span>
            OVERVIEW
          </span>
          <h1 className="text-2xl sm:text-3xl font-bold tracking-tight text-white">
            ATP Secure File Transfer
          </h1>
          <p className="text-xs sm:text-sm text-zinc-400 mt-1">
            Your transfers, devices online on this network, and recent activity.
          </p>
        </div>

        <div className="flex items-center gap-3 self-start sm:self-auto">
          <button
            onClick={() => {
              setLoading(true);
              loadData();
            }}
            className="inline-flex items-center gap-2 px-4 py-2 rounded-full bg-white/[0.04] hover:bg-white/[0.08] text-xs font-medium text-zinc-300 border border-white/[0.08] transition-colors"
          >
            <RefreshCw className={`w-3.5 h-3.5 ${loading ? 'animate-spin' : ''}`} />
            Refresh
          </button>
          <Link
            to="/app/send"
            className="inline-flex items-center gap-1.5 px-4 py-2 rounded-full text-xs font-semibold bg-agnos-vermilion text-white hover:bg-agnos-vermilion-hover shadow-lg shadow-agnos-vermilion/20 transition-all hover:scale-[1.02]"
          >
            <UploadCloud className="w-3.5 h-3.5" />
            Send File
          </Link>
        </div>
      </div>

      {actionMessage && (
        <Notice tone={actionMessage.tone} className="mb-6">
          {actionMessage.text}
        </Notice>
      )}
      {loadError && (
        <Notice tone="error" className="mb-6">
          {loadError}
        </Notice>
      )}

      {/* Host: pending pairing requests */}
      {isHostAdmin && pendingPairingCount > 0 && (
        <Link
          to="/app/settings"
          className="mb-8 flex items-center justify-between gap-3 p-4 rounded-2xl bg-amber-500/10 border border-amber-500/25 hover:bg-amber-500/15 transition-colors"
        >
          <span className="flex items-center gap-2.5 text-sm text-amber-300">
            <Smartphone className="w-4 h-4 flex-shrink-0" />
            <span>
              <strong className="font-semibold">
                {pendingPairingCount} device{pendingPairingCount === 1 ? '' : 's'}
              </strong>{' '}
              waiting for pairing approval
            </span>
          </span>
          <span className="inline-flex items-center gap-1 text-xs font-medium text-amber-200 whitespace-nowrap">
            Review <ArrowRight className="w-3.5 h-3.5" />
          </span>
        </Link>
      )}

      {/* Metrics Row */}
      <div className="grid grid-cols-1 sm:grid-cols-2 lg:grid-cols-4 gap-4 mb-8">
        <div className="agnos-card p-5">
          <div className="flex items-center justify-between text-zinc-400 text-xs mb-3">
            <span>Host</span>
            <Server className="w-4 h-4 text-emerald-400" />
          </div>
          <div className="text-2xl font-bold text-white mb-1">
            {health ? 'Online' : loading ? 'Connecting…' : 'Unreachable'}
          </div>
          <div className="flex items-center gap-1.5 text-xs text-zinc-400 font-mono">
            <span className={`w-2 h-2 rounded-full ${health ? 'bg-emerald-400 animate-pulse' : 'bg-rose-400'}`} />
            <span>
              {health
                ? `${totalDevicesOnline} ${totalDevicesOnline === 1 ? 'device' : 'devices'} online • ${health.tcp_active_connections} active stream${health.tcp_active_connections === 1 ? '' : 's'}`
                : 'offline'}
            </span>
          </div>
        </div>

        <div className="agnos-card p-5">
          <div className="flex items-center justify-between text-zinc-400 text-xs mb-3">
            <span>Active Transfers</span>
            <ArrowUpRight className="w-4 h-4 text-agnos-vermilion" />
          </div>
          <div className="text-2xl font-bold text-white mb-1">
            {activeTransfers.length}
          </div>
          <div className="text-xs text-zinc-400 font-mono">
            {interruptedTransfers.length} interrupted (resumable)
          </div>
        </div>

        <div className="agnos-card p-5">
          <div className="flex items-center justify-between text-zinc-400 text-xs mb-3">
            <span>Verified Transfers</span>
            <CheckCircle2 className="w-4 h-4 text-emerald-400" />
          </div>
          <div className="text-2xl font-bold text-white mb-1">
            {completedTransfers.length}
          </div>
          <div className="text-xs text-zinc-400 font-mono">
            SHA-256 checked
          </div>
        </div>

        <div className="agnos-card p-5">
          <div className="flex items-center justify-between text-zinc-400 text-xs mb-3">
            <span>Total Transferred</span>
            <HardDrive className="w-4 h-4 text-cyan-400" />
          </div>
          <div className="text-2xl font-bold text-white mb-1">
            {formatBytes(
              health?.total_bytes_transferred ??
                completedTransfers.reduce((sum, t) => sum + t.file_size, 0)
            )}
          </div>
          <div className="text-xs text-zinc-400 font-mono">
            Stored on the host
          </div>
        </div>
      </div>

      {/* Main Grid: Left Column transfers + Right Column QR & Feed */}
      <div className="grid grid-cols-1 lg:grid-cols-3 gap-8">
        {/* Left Column: Active & Recent Transfers (2 Cols) */}
        <div className="lg:col-span-2 space-y-6">
          <div className="flex items-center justify-between">
            <div>
              <h2 className="text-base font-semibold text-white tracking-tight">Active & Interrupted Transfers</h2>
              <p className="text-xs text-zinc-400">Streams currently running or saved as checkpoint</p>
            </div>
            <Link
              to="/app/transfers"
              className="text-xs text-zinc-400 hover:text-white flex items-center gap-1 transition-colors"
            >
              <span>View All</span>
              <ArrowRight className="w-3.5 h-3.5" />
            </Link>
          </div>

          {loading && transfers.length === 0 ? (
            <LoadingState label="Loading your transfers…" />
          ) : activeTransfers.length === 0 && interruptedTransfers.length === 0 ? (
            <EmptyState
              icon={<UploadCloud className="w-6 h-6" />}
              title="No active transfers"
              message="Transfers in progress, and interrupted ones you can resume, will appear here."
            >
              <Link
                to="/app/send"
                className="mt-4 inline-flex items-center gap-2 px-4 py-2 rounded-full text-xs font-semibold bg-white/[0.08] hover:bg-white/[0.15] text-white border border-white/[0.1] transition-all"
              >
                Send a file
              </Link>
            </EmptyState>
          ) : (
            <div className="space-y-3">
              {[...activeTransfers, ...interruptedTransfers].map((t) => (
                <TransferCard
                  key={t.id}
                  transfer={t}
                  onResume={handleResume}
                  onRetry={handleRetry}
                  onDelete={promptDeleteTransfer}
                />
              ))}
            </div>
          )}

          {/* Recent Completed Transfers */}
          {completedTransfers.length > 0 && (
            <div className="pt-4">
              <div className="flex items-center justify-between mb-4">
                <h2 className="text-base font-semibold text-white tracking-tight">Recently completed</h2>
                <Link
                  to="/app/received"
                  className="text-xs text-zinc-400 hover:text-white flex items-center gap-1"
                >
                  <span>Your files</span>
                  <ArrowRight className="w-3.5 h-3.5" />
                </Link>
              </div>

              <div className="space-y-3">
                {completedTransfers.slice(0, 3).map((t) => (
                  <TransferCard
                    key={t.id}
                    transfer={t}
                    onDelete={promptDeleteTransfer}
                  />
                ))}
              </div>
            </div>
          )}
        </div>

        {/* Right Column: Connected Devices, Mobile Connect QR & Activity Feed (1 Col) */}
        <div className="space-y-6">
          {/* Connected Devices & Name Card */}
          <div className="agnos-card p-5 text-xs">
            <div className="flex items-center justify-between mb-3">
              <div className="flex items-center gap-2">
                <Wifi className="w-4 h-4 text-agnos-vermilion" />
                <h3 className="font-semibold text-white">Your Device & Peers</h3>
              </div>
              <span className="px-2 py-0.5 rounded-full text-[10px] font-mono bg-emerald-500/10 text-emerald-400 border border-emerald-500/20">
                {totalDevicesOnline} Online
              </span>
            </div>

            {/* Rename device box */}
            <div className="p-3 rounded-xl bg-white/[0.02] border border-white/[0.06] mb-3">
              <div className="text-[10px] uppercase font-mono text-zinc-500 mb-1">
                Your device name
              </div>
              {!editingName ? (
                <div className="flex items-center justify-between">
                  <span className="font-semibold text-white truncate max-w-[150px]">{deviceName}</span>
                  <button
                    onClick={() => {
                      setCustomNameInput(deviceName);
                      setEditingName(true);
                    }}
                    className="inline-flex items-center gap-1 px-2 py-1 rounded bg-white/[0.04] hover:bg-white/[0.08] text-[11px] text-zinc-300 transition-colors"
                  >
                    <Edit3 className="w-3 h-3" />
                    Rename
                  </button>
                </div>
              ) : (
                <div className="flex items-center gap-1.5 mt-1">
                  <input
                    type="text"
                    aria-label="Your device name"
                    value={customNameInput}
                    onChange={(e) => setCustomNameInput(e.target.value)}
                    className="flex-1 px-2 py-1 rounded bg-black/60 border border-agnos-vermilion text-xs text-white focus:outline-none"
                    autoFocus
                  />
                  <button
                    type="button"
                    aria-label="Save device name"
                    disabled={savingName}
                    onClick={handleSaveRename}
                    className="px-2 py-1 rounded bg-agnos-vermilion text-white text-xs font-semibold"
                  >
                    <Check className="w-3 h-3" />
                  </button>
                  <button
                    type="button"
                    aria-label="Cancel renaming"
                    onClick={() => setEditingName(false)}
                    className="px-1.5 py-1 text-xs text-zinc-400 hover:text-white"
                  >
                    ✕
                  </button>
                </div>
              )}
            </div>

            {/* Other peers preview */}
            <div className="space-y-1.5 font-mono text-[11px]">
              {connectedDevices.slice(0, 3).map((d) => (
                <div
                  key={d.device_id}
                  className="flex items-center justify-between py-1 px-2 rounded bg-white/[0.02] text-zinc-400"
                >
                  <span className="truncate max-w-[120px] text-zinc-300">
                    {d.device_id === deviceId
                      ? `${deviceName} (You${d.is_host ? ' · Host' : ''})`
                      : `${d.device_name}${d.is_host ? ' (Host)' : ''}`}
                  </span>
                  <span className="text-[10px] text-zinc-500">{d.client_ip}</span>
                </div>
              ))}
            </div>
          </div>

          {/* Network Access QR Code & Address Card */}
          <NetworkQrCard />

          {/* Activity Feed */}
          <div>
            <h2 className="text-base font-semibold text-white tracking-tight">Recent activity</h2>
            <p className="text-xs text-zinc-400">Events for your transfers</p>
          </div>

          <div className="agnos-card p-5 space-y-4">
            {loading && activities.length === 0 ? (
              <div role="status" className="text-center py-6 text-xs text-zinc-500">
                Loading activity…
              </div>
            ) : activities.length === 0 ? (
              <div className="text-center py-6 text-xs text-zinc-500">
                No activity for your transfers yet.
              </div>
            ) : (
              <div className="space-y-3">
                {activities.map((act) => (
                  <div key={act.id} className="pb-3 border-b border-white/[0.04] last:border-0 last:pb-0">
                    <div className="flex items-center justify-between text-[11px] text-zinc-400 mb-1">
                      <span className="font-mono text-zinc-300 font-semibold uppercase">
                        {act.event_type}
                      </span>
                      <span className="text-[10px] text-zinc-500">
                        {formatTime(act.timestamp)}
                      </span>
                    </div>
                    <p className="text-xs text-zinc-300 leading-snug">
                      {act.details}
                    </p>
                  </div>
                ))}
              </div>
            )}

            <div className="pt-2 border-t border-white/[0.04]">
              <Link
                to="/app/activity"
                className="text-xs text-zinc-400 hover:text-white flex items-center justify-between"
              >
                <span>View all activity</span>
                <ArrowRight className="w-3.5 h-3.5" />
              </Link>
            </div>
          </div>
        </div>
      </div>

      {/* Floating Confirm Modal for Deleting Transfers */}
      <ConfirmModal
        isOpen={confirmState.isOpen}
        title={confirmState.title}
        message={confirmState.message}
        confirmLabel="Remove"
        cancelLabel="Cancel"
        isDestructive={true}
        onConfirm={confirmState.onConfirm}
        onCancel={() => setConfirmState((prev) => ({ ...prev, isOpen: false }))}
      />
    </AppShell>
  );
};
