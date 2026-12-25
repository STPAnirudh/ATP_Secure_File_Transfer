import React, { useEffect, useState } from 'react';
import {
  Search,
  Filter,
  RefreshCw,
  CheckCircle2,
  Clock,
  X,
  Layers,
  ShieldCheck,
  Trash2,
  Radio,
  Smartphone,
  Download,
  Loader2,
  CheckCheck,
} from 'lucide-react';
import { AppShell } from '../components/AppShell';
import { TransferCard } from '../components/TransferCard';
import { StatusBadge } from '../components/StatusBadge';
import { ConfirmModal } from '../components/ConfirmModal';
import { EmptyState, ErrorState, LoadingState, Notice, NoticeTone } from '../components/StateViews';
import { api } from '../services/api';
import { Transfer, TransferDetail } from '../types';
import { useDevice } from '../context/DeviceContext';
import { formatDateTime } from '../utils/date';
import {
  isBroadcastTransfer,
  senderLabel,
  targetLabel,
  deliverySummary,
  deliveryToneClasses,
} from '../utils/transfer';

export const TransfersPage: React.FC = () => {
  const { deviceId } = useDevice();
  const [transfers, setTransfers] = useState<Transfer[]>([]);
  const [search, setSearch] = useState('');
  const [statusFilter, setStatusFilter] = useState<string>('all');
  const [selectedTransfer, setSelectedTransfer] = useState<TransferDetail | null>(null);
  const [loadingDetails, setLoadingDetails] = useState(false);
  const [refreshing, setRefreshing] = useState(false);
  const [loading, setLoading] = useState(true);
  const [loadError, setLoadError] = useState<string | null>(null);
  const [actionMessage, setActionMessage] = useState<{ tone: NoticeTone; text: string } | null>(null);

  const showMessage = (tone: NoticeTone, text: string) => {
    setActionMessage({ tone, text });
    setTimeout(() => setActionMessage(null), 4000);
  };
  const [downloading, setDownloading] = useState(false);
  const [confirmState, setConfirmState] = useState<{
    isOpen: boolean;
    title: string;
    message: string;
    confirmLabel: string;
    onConfirm: () => void;
  }>({
    isOpen: false,
    title: '',
    message: '',
    confirmLabel: 'Remove',
    onConfirm: () => {},
  });

  const loadTransfers = async () => {
    try {
      const data = await api.getTransfers(statusFilter);
      setTransfers(data);
      setLoadError(null);
    } catch {
      setLoadError('Could not load your transfers from the host. Check your connection and try again.');
    } finally {
      setLoading(false);
    }
  };

  useEffect(() => {
    loadTransfers();
    const interval = setInterval(loadTransfers, 3000);
    return () => clearInterval(interval);
  }, [statusFilter]);

  const handleSelectTransfer = async (transfer: Transfer) => {
    setLoadingDetails(true);
    try {
      const detail = await api.getTransfer(transfer.id);
      setSelectedTransfer(detail);
    } catch {
      setSelectedTransfer({ ...transfer, chunks: [] });
      showMessage('error', 'Could not load full transfer details; showing what is already known.');
    } finally {
      setLoadingDetails(false);
    }
  };

  const handleResume = async (id: string) => {
    try {
      await api.resumeTransfer(id);
      showMessage('success', 'Transfer resumed.');
      loadTransfers();
    } catch (err: any) {
      showMessage('error', `Resume failed: ${err.message || 'unknown error'}`);
    }
  };

  const handleRetry = async (id: string) => {
    try {
      await api.retryTransfer(id);
      showMessage('success', 'Transfer restarted.');
      loadTransfers();
    } catch (err: any) {
      showMessage('error', `Retry failed: ${err.message || 'unknown error'}`);
    }
  };

  const promptDeleteTransfer = (id: string) => {
    const target = transfers.find((t) => t.id === id);
    setConfirmState({
      isOpen: true,
      title: 'Remove from your history',
      confirmLabel: 'Remove',
      message: `Remove "${target?.file_name || id.slice(0, 8)}" from your history? Other people on this transfer keep their own copy — this only removes yours.`,
      onConfirm: async () => {
        try {
          await api.deleteTransfer(id);
          setTransfers((prev) => prev.filter((t) => t.id !== id));
          if (selectedTransfer?.id === id) setSelectedTransfer(null);
          showMessage('success', 'Removed from your history.');
        } catch (err: any) {
          showMessage('error', `Remove failed: ${err.message || 'unknown error'}`);
        } finally {
          setConfirmState((prev) => ({ ...prev, isOpen: false }));
        }
      },
    });
  };

  const promptClearAll = () => {
    if (transfers.length === 0) return;
    setConfirmState({
      isOpen: true,
      title: 'Clear my transfer history',
      confirmLabel: 'Clear my history',
      message: 'Remove all of these transfers from your history? This only clears your own list — other people on these transfers keep their copies. This cannot be undone.',
      onConfirm: async () => {
        try {
          await api.clearMyTransfers();
          setTransfers([]);
          setSelectedTransfer(null);
          showMessage('success', 'Your transfer history has been cleared.');
        } catch (err: any) {
          showMessage('error', `Failed to clear: ${err.message || 'unknown error'}`);
        } finally {
          setConfirmState((prev) => ({ ...prev, isOpen: false }));
        }
      },
    });
  };

  const filteredTransfers = transfers.filter((t) => {
    const query = search.toLowerCase();
    const matchesSearch =
      t.file_name.toLowerCase().includes(query) ||
      t.id.toLowerCase().includes(query) ||
      t.sha256_hash?.toLowerCase().includes(query) ||
      t.sender_name?.toLowerCase().includes(query) ||
      t.target_name?.toLowerCase().includes(query);

    const matchesStatus =
      statusFilter === 'all' || t.status === statusFilter;

    return matchesSearch && matchesStatus;
  });

  const formatBytes = (bytes: number) => {
    if (!bytes || bytes === 0) return '0 B';
    const k = 1024;
    const sizes = ['B', 'KB', 'MB', 'GB', 'TB'];
    const i = Math.floor(Math.log(bytes) / Math.log(k));
    return parseFloat((bytes / Math.pow(k, i)).toFixed(2)) + ' ' + sizes[i];
  };

  return (
    <AppShell>
      <div className="flex flex-col sm:flex-row sm:items-center justify-between gap-4 mb-8">
        <div>
          <span className="agnos-badge mb-2">
            <span className="w-1.5 h-1.5 rounded-full bg-agnos-vermilion"></span>
            YOUR TRANSFERS
          </span>
          <h1 className="text-2xl sm:text-3xl font-bold tracking-tight text-white">
            Transfer history
          </h1>
          <p className="text-xs sm:text-sm text-zinc-400 mt-1">
            Only transfers you sent or received. Search, filter, inspect details, or resume an interrupted send.
          </p>
        </div>

        <div className="flex items-center gap-2 self-start sm:self-auto">
          {transfers.length > 0 && (
            <button
              onClick={promptClearAll}
              className="inline-flex items-center gap-1.5 px-3.5 py-2 rounded-full bg-rose-500/10 hover:bg-rose-500/20 text-xs font-medium text-rose-400 border border-rose-500/20 transition-colors cursor-pointer"
            >
              <Trash2 className="w-3.5 h-3.5" />
              Clear My History
            </button>
          )}

          <button
            onClick={() => {
              setRefreshing(true);
              loadTransfers().finally(() => setRefreshing(false));
            }}
            className="inline-flex items-center gap-2 px-4 py-2 rounded-full bg-white/[0.04] hover:bg-white/[0.08] text-xs font-medium text-zinc-300 border border-white/[0.08] transition-colors"
          >
            <RefreshCw className={`w-3.5 h-3.5 ${refreshing ? 'animate-spin' : ''}`} />
            Refresh Streams
          </button>
        </div>
      </div>

      {actionMessage && (
        <Notice tone={actionMessage.tone} className="mb-6">
          {actionMessage.text}
        </Notice>
      )}
      {loadError && transfers.length > 0 && (
        <Notice tone="error" className="mb-6">
          {loadError} Showing the last known list.
        </Notice>
      )}

      {/* Filter and Search Bar */}
      <div className="flex flex-col md:flex-row items-stretch md:items-center justify-between gap-4 mb-6">
        <div className="relative flex-1 max-w-md">
          <Search className="w-4 h-4 text-zinc-400 absolute left-3.5 top-1/2 -translate-y-1/2" />
          <input
            type="search"
            aria-label="Search your transfers by filename, person, ID or SHA-256"
            value={search}
            onChange={(e) => setSearch(e.target.value)}
            placeholder="Search by filename, person, ID or SHA-256..."
            className="w-full pl-10 pr-4 py-2 rounded-full bg-white/[0.03] border border-white/[0.08] text-xs text-white placeholder-zinc-500 focus:outline-none focus:border-agnos-vermilion focus:ring-1 focus:ring-agnos-vermilion transition-all"
          />
        </div>

        {/* Status Filter Pills */}
        <div className="flex items-center gap-1.5 overflow-x-auto no-scrollbar py-1">
          {[
            { id: 'all', label: 'All Transfers' },
            { id: 'in_progress', label: 'In Progress' },
            { id: 'completed', label: 'Completed' },
            { id: 'interrupted', label: 'Interrupted' },
            { id: 'failed', label: 'Failed' },
          ].map((tab) => (
            <button
              key={tab.id}
              type="button"
              aria-pressed={statusFilter === tab.id}
              onClick={() => setStatusFilter(tab.id)}
              className={`px-3.5 py-1.5 rounded-full text-xs font-medium whitespace-nowrap transition-all ${
                statusFilter === tab.id
                  ? 'bg-white/[0.12] text-white border border-white/[0.15]'
                  : 'text-zinc-400 hover:text-white hover:bg-white/[0.04]'
              }`}
            >
              {tab.label}
            </button>
          ))}
        </div>
      </div>

      {/* Transfers Grid */}
      {loading && transfers.length === 0 ? (
        <LoadingState label="Loading your transfers…" />
      ) : loadError && transfers.length === 0 ? (
        <ErrorState
          title="Transfers unavailable"
          message={loadError}
          onRetry={() => {
            setLoading(true);
            loadTransfers();
          }}
        />
      ) : filteredTransfers.length === 0 ? (
        <EmptyState
          icon={<Layers className="w-6 h-6" />}
          title={transfers.length === 0 ? 'No transfers yet' : 'No transfers match your filter'}
          message={
            transfers.length === 0
              ? 'Files you send or receive will appear here.'
              : 'Try adjusting your search or status filter.'
          }
        />
      ) : (
        <div className="space-y-3">
          {filteredTransfers.map((transfer) => (
            <TransferCard
              key={transfer.id}
              transfer={transfer}
              onResume={handleResume}
              onRetry={handleRetry}
              onSelect={handleSelectTransfer}
              onDelete={promptDeleteTransfer}
            />
          ))}
        </div>
      )}

      {/* Transfer Detail Inspection Modal */}
      {selectedTransfer && (
        <div className="fixed inset-0 z-50 flex items-center justify-center p-4 bg-black/80 backdrop-blur-sm animate-in fade-in duration-150">
          <div role="dialog" aria-modal="true" aria-label={`Transfer details for ${selectedTransfer.file_name}`} className="relative w-full max-w-2xl bg-[#141428] text-white rounded-2xl p-6 sm:p-8 max-h-[90vh] overflow-y-auto shadow-2xl border border-white/[0.1] modal-box">
            <button
              type="button"
              aria-label="Close transfer details"
              onClick={() => setSelectedTransfer(null)}
              className="absolute top-5 right-5 p-1 rounded-full text-zinc-400 hover:text-white transition-colors cursor-pointer"
            >
              <X className="w-5 h-5" />
            </button>

            <div className="flex items-center gap-2 mb-2">
              <span className="agnos-badge">TRANSFER INSPECTION</span>
              <StatusBadge status={selectedTransfer.status} />
            </div>

            <h2 className="text-xl font-bold modal-heading mb-1 break-all">
              {selectedTransfer.file_name}
            </h2>
            <div className="text-xs font-mono text-zinc-400 modal-subtext mb-6">
              ID: {selectedTransfer.id}
            </div>

            <div className="grid grid-cols-2 sm:grid-cols-3 gap-3 p-4 rounded-xl bg-white/[0.02] border border-white/[0.06] mb-6 font-mono text-xs">
              <div>
                <span className="text-zinc-400 modal-subtext text-[11px] block">Total Size</span>
                <span className="modal-heading font-semibold">{formatBytes(selectedTransfer.file_size)}</span>
              </div>
              <div>
                <span className="text-zinc-400 modal-subtext text-[11px] block">Transferred</span>
                <span className="modal-heading font-semibold">{formatBytes(selectedTransfer.transferred_bytes)}</span>
              </div>
              <div>
                <span className="text-zinc-400 modal-subtext text-[11px] block">Chunks</span>
                <span className="modal-heading font-semibold">{selectedTransfer.completed_chunks} / {selectedTransfer.total_chunks}</span>
              </div>
              <div>
                <span className="text-zinc-400 modal-subtext text-[11px] block">Direction</span>
                <span className="modal-heading uppercase">{selectedTransfer.direction}</span>
              </div>
              <div>
                <span className="text-zinc-400 modal-subtext text-[11px] block">Date & Time</span>
                <span className="modal-heading">{formatDateTime(selectedTransfer.created_at)}</span>
              </div>
              <div>
                <span className="text-zinc-400 modal-subtext text-[11px] block">From</span>
                <span className="modal-heading">{senderLabel(selectedTransfer, deviceId)}</span>
              </div>
              <div>
                <span className="text-zinc-400 modal-subtext text-[11px] block">To</span>
                <span className="modal-heading flex items-center gap-1.5">
                  {isBroadcastTransfer(selectedTransfer) ? (
                    <>
                      <Radio className="w-3.5 h-3.5 text-agnos-vermilion" /> Broadcast
                    </>
                  ) : (
                    targetLabel(selectedTransfer, deviceId)
                  )}
                </span>
              </div>
            </div>

            {/* Recipients & delivery */}
            {selectedTransfer.recipients && selectedTransfer.recipients.length > 0 && (
              <div className="mb-6">
                <div className="flex items-center justify-between mb-2">
                  <div className="text-xs font-semibold modal-heading flex items-center gap-1.5">
                    <Smartphone className="w-4 h-4 text-agnos-vermilion" />
                    <span>
                      {isBroadcastTransfer(selectedTransfer)
                        ? 'Broadcast recipients (online at send time)'
                        : 'Recipient'}
                    </span>
                  </div>
                  {(() => {
                    const delivery = deliverySummary(selectedTransfer, deviceId);
                    return delivery ? (
                      <span
                        className={`inline-flex items-center gap-1 px-2 py-0.5 rounded-full text-[10px] font-mono border ${deliveryToneClasses(delivery.tone)}`}
                      >
                        {delivery.tone === 'delivered' ? (
                          <CheckCheck className="w-2.5 h-2.5" />
                        ) : (
                          <Clock className="w-2.5 h-2.5" />
                        )}
                        {delivery.label}
                      </span>
                    ) : null;
                  })()}
                </div>
                <div className="rounded-xl bg-black/30 border border-white/[0.04] divide-y divide-white/[0.04]">
                  {selectedTransfer.recipients.map((recipient) => (
                    <div
                      key={recipient.device_id}
                      className="flex items-center justify-between py-2 px-3 text-xs"
                    >
                      <span className="text-zinc-200">
                        {recipient.device_name}
                        {recipient.device_id === deviceId && (
                          <span className="text-zinc-500"> (You)</span>
                        )}
                      </span>
                      <span
                        className={`font-mono text-[11px] ${
                          recipient.status === 'delivered'
                            ? 'text-emerald-400'
                            : recipient.status === 'failed'
                            ? 'text-rose-400'
                            : 'text-amber-400'
                        }`}
                      >
                        {recipient.status === 'delivered'
                          ? `Delivered${recipient.delivered_at ? ` • ${formatDateTime(recipient.delivered_at)}` : ''}`
                          : recipient.status === 'failed'
                          ? 'Failed'
                          : 'Pending download'}
                      </span>
                    </div>
                  ))}
                </div>
              </div>
            )}

            {/* SHA-256 Digest */}
            <div className="mb-6">
              <div className="text-xs font-semibold modal-heading mb-1 flex items-center gap-1.5">
                <ShieldCheck className="w-4 h-4 text-emerald-400" />
                <span>SHA-256 checksum</span>
              </div>
              <div className="p-3 rounded-lg bg-black/50 border border-white/[0.06] font-mono text-xs text-emerald-400 break-all select-all">
                {selectedTransfer.sha256_hash}
              </div>
            </div>

            {/* Chunks Checklist */}
            <div className="mb-6">
              <div className="flex items-center justify-between text-xs font-semibold modal-heading mb-2">
                <span>Checkpoint Chunk Verification ({selectedTransfer.chunks?.length || 0} chunks logged)</span>
                <span className="font-mono text-zinc-400 modal-subtext text-[11px]">64 KB atomic segments</span>
              </div>

              <div className="max-h-48 overflow-y-auto space-y-1 rounded-xl bg-black/30 p-2 border border-white/[0.04]">
                {(!selectedTransfer.chunks || selectedTransfer.chunks.length === 0) ? (
                  <div className="text-center py-6 text-xs text-zinc-400 modal-subtext">
                    No individual chunk records logged for this transfer.
                  </div>
                ) : (
                  selectedTransfer.chunks.map((c) => (
                    <div
                      key={c.chunk_index}
                      className="flex items-center justify-between py-1.5 px-3 rounded bg-white/[0.02] text-[11px] font-mono"
                    >
                      <div className="flex items-center gap-2">
                        <CheckCircle2 className="w-3.5 h-3.5 text-emerald-400" />
                        <span className="text-zinc-300">Chunk #{c.chunk_index}</span>
                        <span className="text-zinc-400 modal-subtext">Offset: {c.byte_offset} B</span>
                      </div>
                      <span className="text-emerald-400 text-[10px]">VERIFIED (AEAD)</span>
                    </div>
                  ))
                )}
              </div>
            </div>

            {/* Modal Actions */}
            <div className="flex items-center justify-between pt-4 border-t border-white/[0.08] modal-divider">
              <div className="flex items-center gap-2">
                <button
                  onClick={() => promptDeleteTransfer(selectedTransfer.id)}
                  className="inline-flex items-center gap-1.5 px-3.5 py-1.5 rounded-lg text-xs font-medium text-rose-400 bg-rose-500/10 hover:bg-rose-500/20 transition-colors cursor-pointer"
                >
                  <Trash2 className="w-3.5 h-3.5" />
                  Remove from My History
                </button>
                {selectedTransfer.status === 'completed' && (
                  <button
                    disabled={downloading}
                    onClick={async () => {
                      setDownloading(true);
                      try {
                        await api.downloadFile(selectedTransfer.id, selectedTransfer.file_name);
                      } catch (err: any) {
                        showMessage('error', `Download failed: ${err.message || 'unknown error'}`);
                      } finally {
                        setDownloading(false);
                      }
                    }}
                    className="inline-flex items-center gap-1.5 px-3.5 py-1.5 rounded-lg text-xs font-medium text-white bg-white/[0.08] hover:bg-white/[0.15] disabled:opacity-50 transition-colors cursor-pointer"
                  >
                    {downloading ? (
                      <Loader2 className="w-3.5 h-3.5 animate-spin" />
                    ) : (
                      <Download className="w-3.5 h-3.5" />
                    )}
                    Download
                  </button>
                )}
              </div>

              <button
                onClick={() => setSelectedTransfer(null)}
                className="px-5 py-2 rounded-full text-xs font-medium bg-white/[0.08] hover:bg-white/[0.15] text-white modal-cancel-btn transition-colors cursor-pointer"
              >
                Close
              </button>
            </div>
          </div>
        </div>
      )}

      {/* Floating Confirm Modal for Deleting Transfers */}
      <ConfirmModal
        isOpen={confirmState.isOpen}
        title={confirmState.title}
        message={confirmState.message}
        confirmLabel={confirmState.confirmLabel}
        cancelLabel="Cancel"
        isDestructive={true}
        onConfirm={confirmState.onConfirm}
        onCancel={() => setConfirmState((prev) => ({ ...prev, isOpen: false }))}
      />
    </AppShell>
  );
};
