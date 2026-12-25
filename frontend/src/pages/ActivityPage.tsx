import React, { useEffect, useState } from 'react';
import {
  ShieldCheck,
  AlertTriangle,
  Info,
  XCircle,
  RefreshCw,
  Terminal,
  Trash2,
} from 'lucide-react';
import { AppShell } from '../components/AppShell';
import { ConfirmModal } from '../components/ConfirmModal';
import { EmptyState, ErrorState, LoadingState, Notice, NoticeTone } from '../components/StateViews';
import { api } from '../services/api';
import { ActivityLog } from '../types';
import { formatDateTime } from '../utils/date';
import { useDevice } from '../context/DeviceContext';

export const ActivityPage: React.FC = () => {
  const { isHostAdmin } = useDevice();
  const [activities, setActivities] = useState<ActivityLog[]>([]);
  const [filter, setFilter] = useState<string>('all');
  const [loading, setLoading] = useState(true);
  const [loadError, setLoadError] = useState<string | null>(null);
  const [actionMessage, setActionMessage] = useState<{ tone: NoticeTone; text: string } | null>(null);

  const showMessage = (tone: NoticeTone, text: string) => {
    setActionMessage({ tone, text });
    setTimeout(() => setActionMessage(null), 4000);
  };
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

  const loadActivity = async () => {
    try {
      const data = await api.getActivity(100);
      setActivities(data);
      setLoadError(null);
    } catch {
      setLoadError('Could not load activity from the host. Check your connection and try again.');
    } finally {
      setLoading(false);
    }
  };

  useEffect(() => {
    loadActivity();
    const interval = setInterval(loadActivity, 4000);
    return () => clearInterval(interval);
  }, []);

  const promptClearLogs = () => {
    if (activities.length === 0) return;
    setConfirmState({
      isOpen: true,
      title: 'Clear Activity Logs',
      message: 'Are you sure you want to clear the activity audit logs on the host? This cannot be undone.',
      onConfirm: async () => {
        try {
          await api.clearActivity();
          setActivities([]);
          showMessage('success', 'Activity logs cleared.');
        } catch (err: any) {
          showMessage('error', `Clear failed: ${err.message || 'unknown error'}`);
        } finally {
          setConfirmState((prev) => ({ ...prev, isOpen: false }));
        }
      },
    });
  };

  const filtered = activities.filter((act) => {
    if (filter === 'all') return true;
    return act.severity === filter;
  });

  const getSeverityBadge = (severity: string) => {
    switch (severity) {
      case 'success':
        return (
          <span className="inline-flex items-center gap-1 px-2.5 py-0.5 rounded-full text-[11px] font-mono bg-emerald-500/10 text-emerald-400 border border-emerald-500/20">
            <ShieldCheck className="w-3 h-3" />
            SUCCESS
          </span>
        );
      case 'warning':
        return (
          <span className="inline-flex items-center gap-1 px-2.5 py-0.5 rounded-full text-[11px] font-mono bg-amber-500/10 text-amber-400 border border-amber-500/20">
            <AlertTriangle className="w-3 h-3" />
            WARNING
          </span>
        );
      case 'error':
        return (
          <span className="inline-flex items-center gap-1 px-2.5 py-0.5 rounded-full text-[11px] font-mono bg-rose-500/10 text-rose-400 border border-rose-500/20">
            <XCircle className="w-3 h-3" />
            ERROR
          </span>
        );
      default:
        return (
          <span className="inline-flex items-center gap-1 px-2.5 py-0.5 rounded-full text-[11px] font-mono bg-cyan-500/10 text-cyan-400 border border-cyan-500/20">
            <Info className="w-3 h-3" />
            INFO
          </span>
        );
    }
  };

  return (
    <AppShell>
      <div className="flex flex-col sm:flex-row sm:items-center justify-between gap-4 mb-8">
        <div>
          <span className="agnos-badge mb-2">
            <span className="w-1.5 h-1.5 rounded-full bg-agnos-vermilion"></span>
            YOUR ACTIVITY
          </span>
          <h1 className="text-2xl sm:text-3xl font-bold tracking-tight text-white">
            Activity
          </h1>
          <p className="text-xs sm:text-sm text-zinc-400 mt-1">
            Events for your own transfers{isHostAdmin ? ' plus pairing and host events' : ''}. Other devices' activity stays private to them.
          </p>
        </div>

        <div className="flex items-center gap-2 self-start sm:self-auto">
          {isHostAdmin && activities.length > 0 && (
            <button
              onClick={promptClearLogs}
              className="inline-flex items-center gap-1.5 px-3.5 py-2 rounded-full bg-rose-500/10 hover:bg-rose-500/20 text-xs font-medium text-rose-400 border border-rose-500/20 transition-colors cursor-pointer"
            >
              <Trash2 className="w-3.5 h-3.5" />
              Clear Logs
            </button>
          )}

          <button
            onClick={() => {
              setLoading(true);
              loadActivity();
            }}
            className="inline-flex items-center gap-2 px-4 py-2 rounded-full bg-white/[0.04] hover:bg-white/[0.08] text-xs font-medium text-zinc-300 border border-white/[0.08] transition-colors"
          >
            <RefreshCw className={`w-3.5 h-3.5 ${loading ? 'animate-spin' : ''}`} />
            Refresh Audit
          </button>
        </div>
      </div>

      {actionMessage && (
        <Notice tone={actionMessage.tone} className="mb-6">
          {actionMessage.text}
        </Notice>
      )}

      {/* Filter Tabs */}
      <div className="flex items-center gap-2 mb-6 overflow-x-auto no-scrollbar">
        {[
          { id: 'all', label: 'All Events' },
          { id: 'info', label: 'Info' },
          { id: 'success', label: 'Success & Verified' },
          { id: 'warning', label: 'Warnings' },
          { id: 'error', label: 'Errors & Violations' },
        ].map((tab) => (
          <button
            key={tab.id}
            type="button"
            aria-pressed={filter === tab.id}
            onClick={() => setFilter(tab.id)}
            className={`px-3.5 py-1.5 rounded-full text-xs font-medium whitespace-nowrap transition-all ${
              filter === tab.id
                ? 'bg-white/[0.12] text-white border border-white/[0.15]'
                : 'text-zinc-400 hover:text-white hover:bg-white/[0.04]'
            }`}
          >
            {tab.label}
          </button>
        ))}
      </div>

      {/* Table */}
      {loading && activities.length === 0 ? (
        <LoadingState label="Loading activity…" />
      ) : loadError && activities.length === 0 ? (
        <ErrorState
          title="Activity unavailable"
          message={loadError}
          onRetry={() => {
            setLoading(true);
            loadActivity();
          }}
        />
      ) : filtered.length === 0 ? (
        <EmptyState
          icon={<Terminal className="w-6 h-6" />}
          title={activities.length === 0 ? 'No activity yet' : 'Nothing matches this filter'}
          message={
            activities.length === 0
              ? `Events for transfers you sent or received${isHostAdmin ? ', plus pairing and host events,' : ''} will appear here. Other people's activity is not shown.`
              : 'Try a different filter to see other events.'
          }
        />
      ) : (
        <div className="agnos-card overflow-hidden">
          <div className="overflow-x-auto">
            <table className="w-full text-left text-xs font-mono">
              <thead className="bg-white/[0.03] border-b border-white/[0.06] text-zinc-400">
                <tr>
                  <th className="py-3 px-4">Date & Time</th>
                  <th className="py-3 px-4">Severity</th>
                  <th className="py-3 px-4">Event Type</th>
                  <th className="py-3 px-4">Transfer Ref</th>
                  <th className="py-3 px-4">Details</th>
                </tr>
              </thead>
              <tbody className="divide-y divide-white/[0.04]">
                {filtered.map((act) => (
                  <tr key={act.id} className="hover:bg-white/[0.02] transition-colors">
                    <td className="py-3 px-4 text-zinc-400 whitespace-nowrap">
                      {formatDateTime(act.timestamp)}
                    </td>
                    <td className="py-3 px-4 whitespace-nowrap">
                      {getSeverityBadge(act.severity)}
                    </td>
                    <td className="py-3 px-4 font-semibold text-white whitespace-nowrap">
                      {act.event_type}
                    </td>
                    <td className="py-3 px-4 text-zinc-400 whitespace-nowrap">
                      {act.transfer_id ? `${act.transfer_id.slice(0, 8)}...` : '—'}
                    </td>
                    <td className="py-3 px-4 text-zinc-300 font-sans">
                      {act.details}
                    </td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        </div>
      )}

      {/* Floating Confirm Modal for Clearing Activity Logs */}
      <ConfirmModal
        isOpen={confirmState.isOpen}
        title={confirmState.title}
        message={confirmState.message}
        confirmLabel="Clear Logs"
        cancelLabel="Cancel"
        isDestructive={true}
        onConfirm={confirmState.onConfirm}
        onCancel={() => setConfirmState((prev) => ({ ...prev, isOpen: false }))}
      />
    </AppShell>
  );
};
