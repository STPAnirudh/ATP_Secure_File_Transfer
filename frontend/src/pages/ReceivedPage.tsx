import React, { useEffect, useState } from 'react';
import {
  FileCheck2,
  Download,
  ShieldCheck,
  RefreshCw,
  FolderOpen,
  Lock,
  Trash2,
  Radio,
  Smartphone,
  ArrowRight,
  CheckCheck,
  Clock,
  Loader2,
} from 'lucide-react';
import { AppShell } from '../components/AppShell';
import { ConfirmModal } from '../components/ConfirmModal';
import { EmptyState, ErrorState, LoadingState, Notice, NoticeTone } from '../components/StateViews';
import { api } from '../services/api';
import { ReceivedFile } from '../types';
import { useDevice } from '../context/DeviceContext';
import { formatDateTime } from '../utils/date';
import {
  isBroadcastTransfer,
  senderLabel,
  targetLabel,
  deliverySummary,
  deliveryToneClasses,
} from '../utils/transfer';

export const ReceivedPage: React.FC = () => {
  const { deviceId } = useDevice();
  const [files, setFiles] = useState<ReceivedFile[]>([]);
  const [loading, setLoading] = useState(true);
  const [downloadingId, setDownloadingId] = useState<string | null>(null);
  const [loadError, setLoadError] = useState<string | null>(null);
  const [actionMessage, setActionMessage] = useState<{ tone: NoticeTone; text: string } | null>(null);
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

  const loadFiles = async () => {
    try {
      const data = await api.getReceivedFiles();
      setFiles(data);
      setLoadError(null);
    } catch {
      setLoadError('Could not load your files from the host. Check your connection and try again.');
    } finally {
      setLoading(false);
    }
  };

  useEffect(() => {
    loadFiles();
  }, [deviceId]);

  const showMessage = (tone: NoticeTone, text: string) => {
    setActionMessage({ tone, text });
    setTimeout(() => setActionMessage(null), 4000);
  };

  const handleDownload = async (file: ReceivedFile) => {
    const id = file.transfer_id || file.name;
    setDownloadingId(id);
    try {
      await api.downloadFile(id, file.name);
      // Downloading marks our copy delivered; refresh delivery badges.
      loadFiles();
    } catch (err: any) {
      showMessage('error', `Download failed: ${err.message || 'unknown error'}`);
    } finally {
      setDownloadingId(null);
    }
  };

  const promptDeleteFile = (file: ReceivedFile) => {
    const id = file.transfer_id || file.name;
    setConfirmState({
      isOpen: true,
      title: 'Remove from your history',
      message: `Remove "${file.name}" from your history? Other people on this transfer keep their own copy — this only removes yours.`,
      confirmLabel: 'Remove',
      onConfirm: async () => {
        try {
          await api.deleteReceivedFile(id);
          setFiles((prev) => prev.filter((f) => (f.transfer_id || f.name) !== id));
          showMessage('success', `Removed "${file.name}" from your history.`);
        } catch (err: any) {
          showMessage('error', `Failed to remove: ${err.message || 'unknown error'}`);
        } finally {
          setConfirmState((prev) => ({ ...prev, isOpen: false }));
        }
      },
    });
  };

  const promptClearAll = () => {
    if (files.length === 0) return;
    setConfirmState({
      isOpen: true,
      title: 'Clear my files',
      message:
        'Remove all of these files from your history? This only clears your own list — other people on these transfers keep their copies. This cannot be undone.',
      confirmLabel: 'Clear my files',
      onConfirm: async () => {
        try {
          await api.clearMyReceivedFiles();
          setFiles([]);
          showMessage('success', 'Your file list has been cleared.');
        } catch (err: any) {
          showMessage('error', `Failed to clear: ${err.message || 'unknown error'}`);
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

  return (
    <AppShell>
      <div className="flex flex-col sm:flex-row sm:items-center justify-between gap-4 mb-8">
        <div>
          <span className="agnos-badge mb-2">
            <span className="w-1.5 h-1.5 rounded-full bg-agnos-vermilion"></span>
            YOUR FILES
          </span>
          <h1 className="text-2xl sm:text-3xl font-bold tracking-tight text-white">
            Your Sent & Received Files
          </h1>
          <p className="text-xs sm:text-sm text-zinc-400 mt-1">
            Only files you sent or received are shown here — nobody else's. Each file is
            verified against its SHA-256 digest.
          </p>
        </div>

        <div className="flex items-center gap-2 self-start sm:self-auto">
          {files.length > 0 && (
            <button
              onClick={promptClearAll}
              className="inline-flex items-center gap-1.5 px-3.5 py-2 rounded-full bg-rose-500/10 hover:bg-rose-500/20 text-xs font-medium text-rose-400 border border-rose-500/20 transition-colors cursor-pointer"
            >
              <Trash2 className="w-3.5 h-3.5" />
              Clear My Files
            </button>
          )}

          <button
            onClick={() => {
              setLoading(true);
              loadFiles();
            }}
            className="inline-flex items-center gap-2 px-4 py-2 rounded-full bg-white/[0.04] hover:bg-white/[0.08] text-xs font-medium text-zinc-300 border border-white/[0.08] transition-colors"
          >
            <RefreshCw className={`w-3.5 h-3.5 ${loading ? 'animate-spin' : ''}`} />
            Refresh
          </button>
        </div>
      </div>

      {actionMessage && (
        <Notice tone={actionMessage.tone} className="mb-6">
          {actionMessage.text}
        </Notice>
      )}

      {/* Files List */}
      {loading && files.length === 0 ? (
        <LoadingState label="Loading your files…" />
      ) : loadError && files.length === 0 ? (
        <ErrorState
          title="Your files are unavailable"
          message={loadError}
          onRetry={() => {
            setLoading(true);
            loadFiles();
          }}
        />
      ) : files.length === 0 ? (
        <EmptyState
          icon={<FolderOpen className="w-6 h-6" />}
          title="No files yet"
          message="Files you send, files sent directly to you, and broadcasts you were online for will appear here once they complete and pass SHA-256 verification."
        />
      ) : (
        <div className="space-y-3">
          {files.map((file) => {
            const isBroadcast = isBroadcastTransfer(file);
            const delivery = deliverySummary(file, deviceId);
            const id = file.transfer_id || file.name;
            const isSender = file.sender_device_id === deviceId;
            return (
              <div
                key={id}
                className="agnos-card agnos-card-hover p-5 flex flex-col sm:flex-row sm:items-center justify-between gap-4"
              >
                <div className="flex items-center gap-3.5 min-w-0">
                  <div className="w-11 h-11 rounded-xl bg-emerald-500/10 border border-emerald-500/20 text-emerald-400 flex items-center justify-center flex-shrink-0">
                    <FileCheck2 className="w-5 h-5" />
                  </div>
                  <div className="min-w-0">
                    <div className="flex items-center gap-2 flex-wrap">
                      <h3 className="text-sm font-semibold text-white truncate max-w-sm">
                        {file.name}
                      </h3>
                      <span className="inline-flex items-center gap-1 px-2 py-0.5 rounded-full text-[10px] font-mono bg-emerald-500/10 text-emerald-400 border border-emerald-500/20">
                        <ShieldCheck className="w-3 h-3" />
                        SHA-256 Verified
                      </span>
                      {isBroadcast ? (
                        <span className="inline-flex items-center gap-1 px-2 py-0.5 rounded-full text-[10px] font-mono bg-white/[0.05] text-zinc-400 border border-white/[0.08]">
                          <Radio className="w-2.5 h-2.5 text-agnos-vermilion" />
                          Broadcast
                        </span>
                      ) : (
                        <span className="inline-flex items-center gap-1 px-2 py-0.5 rounded-full text-[10px] font-mono bg-agnos-vermilion/15 text-agnos-vermilion border border-agnos-vermilion/30">
                          <Smartphone className="w-2.5 h-2.5" />
                          Direct
                        </span>
                      )}
                      {delivery && (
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
                      )}
                    </div>
                    <div className="flex items-center gap-1.5 text-xs text-zinc-300 mt-1 flex-wrap">
                      <span>
                        From{' '}
                        <span className="font-medium text-white">
                          {senderLabel(file, deviceId)}
                        </span>
                      </span>
                      <ArrowRight className="w-3 h-3 text-zinc-500" />
                      <span>
                        To{' '}
                        <span className="font-medium text-white">
                          {targetLabel(file, deviceId)}
                        </span>
                      </span>
                      {isBroadcast && file.recipients && file.recipients.length > 0 && (
                        <span className="text-zinc-500">
                          ({file.recipients.map((r) => r.device_name).join(', ')})
                        </span>
                      )}
                    </div>
                    <div className="flex items-center gap-2 text-xs font-mono text-zinc-400 mt-1 flex-wrap">
                      <span>{formatBytes(file.size)}</span>
                      <span>•</span>
                      <span>
                        {isSender ? 'Sent' : 'Received'}: {formatDateTime(file.received_at)}
                      </span>
                      <span>•</span>
                      <span className="truncate max-w-[140px] text-zinc-500">
                        {file.sha256_hash ? `${file.sha256_hash.slice(0, 16)}...` : ''}
                      </span>
                    </div>
                  </div>
                </div>

                <div className="flex items-center gap-2 flex-shrink-0 self-end sm:self-auto">
                  <button
                    type="button"
                    aria-label={`Download ${file.name}`}
                    onClick={() => handleDownload(file)}
                    disabled={downloadingId === id}
                    className="inline-flex items-center gap-2 px-4 py-2 rounded-full text-xs font-semibold bg-white/[0.08] hover:bg-white/[0.15] text-white border border-white/[0.1] transition-all hover:scale-[1.02] disabled:opacity-50 cursor-pointer"
                  >
                    {downloadingId === id ? (
                      <Loader2 className="w-3.5 h-3.5 animate-spin" />
                    ) : (
                      <Download className="w-3.5 h-3.5" />
                    )}
                    Download File
                  </button>
                  <button
                    type="button"
                    onClick={() => promptDeleteFile(file)}
                    className="p-2 rounded-full text-zinc-400 hover:text-rose-400 hover:bg-rose-500/10 border border-transparent hover:border-rose-500/20 transition-colors cursor-pointer"
                    title="Remove from your history"
                    aria-label={`Remove ${file.name} from your history`}
                  >
                    <Trash2 className="w-4 h-4" />
                  </button>
                </div>
              </div>
            );
          })}
        </div>
      )}

      {/* Privacy note */}
      <div className="mt-8 p-4 rounded-2xl bg-white/[0.02] border border-white/[0.06] flex items-start gap-3 text-xs text-zinc-400">
        <Lock className="w-4 h-4 text-emerald-400 flex-shrink-0 mt-0.5" />
        <div>
          <strong className="text-white block mb-0.5">Private by design:</strong>
          Downloads require your pairing token and are only allowed for transfers you
          sent or received. Removing a file here only removes it from your history —
          other people on the transfer keep their own copy, and the stored file is
          purged only when the last person removes it.
        </div>
      </div>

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
