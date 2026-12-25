import React, { useState, useRef } from 'react';
import { useNavigate } from 'react-router-dom';
import {
  UploadCloud,
  FileText,
  Zap,
  RotateCw,
  CheckCircle2,
  AlertTriangle,
  Radio,
  Smartphone,
  Share2,
} from 'lucide-react';
import { AppShell } from '../components/AppShell';
import { ProtocolVisualizer } from '../components/ProtocolVisualizer';
import { ConfirmModal } from '../components/ConfirmModal';
import { Notice } from '../components/StateViews';
import { api } from '../services/api';
import { useDevice } from '../context/DeviceContext';

export const SendPage: React.FC = () => {
  const navigate = useNavigate();
  const fileInputRef = useRef<HTMLInputElement>(null);
  const { deviceId, deviceName, connectedDevices } = useDevice();

  const [file, setFile] = useState<File | null>(null);
  // Direct to one chosen recipient is the default; broadcast is an
  // explicit opt-in with a snapshot of who is online right now.
  const [targetMode, setTargetMode] = useState<'broadcast' | 'direct'>('direct');
  const [selectedTargetDevice, setSelectedTargetDevice] = useState<string>('');

  const [simulateDrop, setSimulateDrop] = useState(false);
  const [dropAfterChunks, setDropAfterChunks] = useState(3);
  const [uploading, setUploading] = useState(false);
  const [transferId, setTransferId] = useState<string | null>(null);
  const [progress, setProgress] = useState<number>(0);
  const [statusMessage, setStatusMessage] = useState<string>('');
  const [error, setError] = useState<string | null>(null);
  const [completed, setCompleted] = useState(false);
  const [confirmBroadcast, setConfirmBroadcast] = useState(false);

  // Active approved devices (host first, then by name). Sending
  // directly to yourself or to the host is allowed.
  const recipientDevices = [...connectedDevices].sort((a, b) => {
    if (!!a.is_host !== !!b.is_host) return a.is_host ? -1 : 1;
    return a.device_name.localeCompare(b.device_name);
  });
  // Broadcast snapshot: everyone online now except the sender.
  const broadcastRecipients = connectedDevices.filter((d) => d.device_id !== deviceId);
  const selectedRecipient = recipientDevices.find(
    (d) => d.device_id === selectedTargetDevice
  );
  const canSend =
    targetMode === 'direct' ? !!selectedRecipient : broadcastRecipients.length > 0;

  const recipientLabel = (dev: (typeof connectedDevices)[number]) => {
    const tags: string[] = [];
    if (dev.device_id === deviceId) tags.push('You');
    if (dev.is_host) tags.push('Host');
    const name = dev.device_id === deviceId ? deviceName : dev.device_name;
    return tags.length > 0 ? `${name} (${tags.join(' · ')})` : name;
  };

  const handleFileChange = (e: React.ChangeEvent<HTMLInputElement>) => {
    if (e.target.files && e.target.files[0]) {
      setFile(e.target.files[0]);
      setError(null);
      setCompleted(false);
      setProgress(0);
      setStatusMessage('');
    }
  };

  const handleDrop = (e: React.DragEvent) => {
    e.preventDefault();
    if (e.dataTransfer.files && e.dataTransfer.files[0]) {
      setFile(e.dataTransfer.files[0]);
      setError(null);
      setCompleted(false);
      setProgress(0);
      setStatusMessage('');
    }
  };

  const calculateChunks = (size: number) => {
    const CHUNK_SIZE = 64 * 1024;
    return Math.ceil(size / CHUNK_SIZE) || 1;
  };

  const formatBytes = (bytes: number) => {
    if (bytes === 0) return '0 B';
    const k = 1024;
    const sizes = ['B', 'KB', 'MB', 'GB', 'TB'];
    const i = Math.floor(Math.log(bytes) / Math.log(k));
    return parseFloat((bytes / Math.pow(k, i)).toFixed(2)) + ' ' + sizes[i];
  };

  const handleStartTransfer = async () => {
    if (!file || !canSend) return;

    setUploading(true);
    setError(null);
    setProgress(0);
    setStatusMessage('Uploading to the host…');

    try {
      const formData = new FormData();
      formData.append('file', file);
      if (simulateDrop) {
        formData.append('simulate_drop_after_chunks', dropAfterChunks.toString());
      }

      // Target recipient. The sender is derived from the pairing token
      // on the server; the client never asserts a sender identity.
      if (targetMode === 'broadcast') {
        formData.append('broadcast', 'true');
      } else {
        formData.append('target_device_id', selectedTargetDevice);
      }

      const res = await api.initiateTransfer(formData);
      setTransferId(res.transfer_id);

      if (res.interrupted) {
        setProgress(50);
        setStatusMessage(
          `Simulated interruption after chunk #${dropAfterChunks}. The checkpoint is saved on the host — resume it from Transfer history.`
        );
        setUploading(false);
      } else {
        setProgress(100);
        setStatusMessage(
          targetMode === 'broadcast'
            ? `Sent to ${broadcastRecipients.length} online device${broadcastRecipients.length === 1 ? '' : 's'}. Stored on the host and verified with SHA-256.`
            : `Sent to ${selectedRecipient ? recipientLabel(selectedRecipient) : 'recipient'}. Stored on the host and verified with SHA-256.`
        );
        setCompleted(true);
        setUploading(false);
      }
    } catch (err: any) {
      let errMsg = err.message || 'Transfer failed. Check your connection and try again.';
      try {
        const parsed = JSON.parse(errMsg);
        if (parsed.detail) errMsg = parsed.detail;
      } catch {}
      setError(errMsg);
      setUploading(false);
    }
  };

  return (
    <AppShell>
      <div className="max-w-4xl mx-auto">
        <div className="mb-8">
          <span className="agnos-badge mb-2">
            <span className="w-1.5 h-1.5 rounded-full bg-agnos-vermilion"></span>
            SEND A FILE
          </span>
          <h1 className="text-2xl sm:text-3xl font-bold tracking-tight text-white">
            Send a file
          </h1>
          <p className="text-xs sm:text-sm text-zinc-400 mt-1">
            Choose a recipient, or broadcast to the approved devices online right now. Files are stored on the host; only the people on a transfer can see it.
          </p>
        </div>

        {/* Drag and Drop Zone */}
        <div
          role="button"
          tabIndex={0}
          aria-label={file ? `Selected file ${file.name}. Activate to choose a different file` : 'Choose a file to send, or drag and drop it here'}
          onDragOver={(e) => e.preventDefault()}
          onDrop={handleDrop}
          onClick={() => fileInputRef.current?.click()}
          onKeyDown={(e) => {
            if (e.key === 'Enter' || e.key === ' ') {
              e.preventDefault();
              fileInputRef.current?.click();
            }
          }}
          className="agnos-card border-2 border-dashed border-white/[0.12] hover:border-agnos-vermilion/50 p-10 text-center cursor-pointer transition-all mb-8 group"
        >
          <input
            type="file"
            ref={fileInputRef}
            onChange={handleFileChange}
            className="hidden"
            aria-hidden="true"
            tabIndex={-1}
          />

          <div className="w-14 h-14 rounded-2xl bg-white/[0.04] border border-white/[0.08] group-hover:scale-105 group-hover:border-agnos-vermilion/40 flex items-center justify-center mx-auto text-zinc-400 group-hover:text-agnos-vermilion transition-all mb-4">
            <UploadCloud className="w-7 h-7" />
          </div>

          <h3 className="text-base font-semibold text-white mb-1">
            {file ? file.name : 'Choose a file or drag & drop here'}
          </h3>
          <p className="text-xs text-zinc-400 max-w-sm mx-auto">
            {file
              ? `${formatBytes(file.size)} • ${calculateChunks(file.size)} chunks to transmit`
              : 'Documents, archives, media — large files transfer in 64 KB chunks and can be resumed if interrupted.'}
          </p>
        </div>

        {/* File Details & Options */}
        {file && (
          <div className="agnos-card p-6 mb-8 space-y-6">
            <div className="flex items-center justify-between pb-4 border-b border-white/[0.06]">
              <div className="flex items-center gap-3">
                <div className="w-10 h-10 rounded-xl bg-agnos-vermilion/10 text-agnos-vermilion flex items-center justify-center">
                  <FileText className="w-5 h-5" />
                </div>
                <div>
                  <h4 className="text-sm font-semibold text-white truncate max-w-sm">{file.name}</h4>
                  <div className="flex items-center gap-2 text-xs font-mono text-zinc-400 mt-0.5">
                    <span>{formatBytes(file.size)}</span>
                    <span>•</span>
                    <span>{calculateChunks(file.size)} Chunks (64 KB each)</span>
                  </div>
                </div>
              </div>

              <span className="agnos-badge">Ready to send</span>
            </div>

            {/* Target Delivery Destination (Direct default, Broadcast opt-in) */}
            <div className="p-4 rounded-xl bg-white/[0.02] border border-white/[0.06]">
              <div className="text-xs font-semibold text-white mb-2 flex items-center gap-2">
                <Share2 className="w-4 h-4 text-agnos-vermilion" />
                <span>Delivery Recipient</span>
              </div>
              <p className="text-xs text-zinc-400 mb-3">
                Files are private by default: only you and the recipient can see them.
                Broadcast shares with the devices online right now — devices that join
                later will not get access.
              </p>

              <div className="grid grid-cols-1 sm:grid-cols-2 gap-3 mb-3">
                {/* Direct to Device Option (default) */}
                <label
                  onClick={() => setTargetMode('direct')}
                  className={`p-3 rounded-xl border flex items-center gap-3 cursor-pointer transition-all ${
                    targetMode === 'direct'
                      ? 'bg-agnos-vermilion/10 border-agnos-vermilion text-white'
                      : 'bg-white/[0.02] border-white/[0.08] text-zinc-400 hover:text-white'
                  }`}
                >
                  <input
                    type="radio"
                    name="targetMode"
                    checked={targetMode === 'direct'}
                    onChange={() => {}}
                    className="text-agnos-vermilion focus:ring-agnos-vermilion"
                  />
                  <div>
                    <div className="text-xs font-semibold text-white flex items-center gap-1.5">
                      <Smartphone className="w-3.5 h-3.5 text-emerald-400" />
                      Direct to a Device
                    </div>
                    <span className="text-[11px] text-zinc-400">Only you and the recipient see it</span>
                  </div>
                </label>

                {/* Broadcast Option (explicit opt-in) */}
                <label
                  onClick={() => setTargetMode('broadcast')}
                  className={`p-3 rounded-xl border flex items-center gap-3 cursor-pointer transition-all ${
                    targetMode === 'broadcast'
                      ? 'bg-agnos-vermilion/10 border-agnos-vermilion text-white'
                      : 'bg-white/[0.02] border-white/[0.08] text-zinc-400 hover:text-white'
                  }`}
                >
                  <input
                    type="radio"
                    name="targetMode"
                    checked={targetMode === 'broadcast'}
                    onChange={() => {}}
                    className="text-agnos-vermilion focus:ring-agnos-vermilion"
                  />
                  <div>
                    <div className="text-xs font-semibold text-white flex items-center gap-1.5">
                      <Radio className="w-3.5 h-3.5 text-agnos-vermilion" />
                      Broadcast to Online Devices
                    </div>
                    <span className="text-[11px] text-zinc-400">
                      {broadcastRecipients.length === 0
                        ? 'No other devices online right now'
                        : `${broadcastRecipients.length} device${broadcastRecipients.length === 1 ? '' : 's'} online now`}
                    </span>
                  </div>
                </label>
              </div>

              {/* Direct recipient picker */}
              {targetMode === 'direct' && (
                <div className="mt-3 p-3 rounded-lg bg-black/40 border border-white/[0.08]">
                  {recipientDevices.length === 0 ? (
                    <div className="text-xs text-amber-400 flex items-center gap-2">
                      <AlertTriangle className="w-4 h-4 flex-shrink-0" />
                      <span>No active devices found yet. Wait a few seconds for presence to sync, then try again.</span>
                    </div>
                  ) : (
                    <div>
                      <label htmlFor="send-recipient" className="text-[11px] font-mono text-zinc-400 block mb-1.5">
                        Select recipient device
                      </label>
                      <select
                        id="send-recipient"
                        value={selectedTargetDevice}
                        onChange={(e) => setSelectedTargetDevice(e.target.value)}
                        className="w-full px-3 py-2 rounded-lg bg-black/60 border border-white/[0.1] text-xs text-white focus:outline-none focus:border-agnos-vermilion"
                      >
                        <option value="" disabled>
                          Select a recipient…
                        </option>
                        {recipientDevices.map((dev) => (
                          <option key={dev.device_id} value={dev.device_id}>
                            {recipientLabel(dev)} ({dev.client_ip}) — {dev.device_type}
                          </option>
                        ))}
                      </select>
                      {!selectedRecipient && (
                        <p className="text-[11px] text-zinc-500 mt-1.5">
                          Choose who this file is for. Only online, approved devices are listed.
                        </p>
                      )}
                    </div>
                  )}
                </div>
              )}

              {/* Broadcast snapshot confirmation */}
              {targetMode === 'broadcast' && (
                <div className="mt-3 p-3 rounded-lg bg-black/40 border border-white/[0.08]">
                  {broadcastRecipients.length === 0 ? (
                    <div className="text-xs text-amber-400 flex items-center gap-2">
                      <AlertTriangle className="w-4 h-4 flex-shrink-0" />
                      <span>
                        No other devices are online right now, so a broadcast would reach
                        nobody. Wait for a device to come online, or send directly instead.
                      </span>
                    </div>
                  ) : (
                    <div className="text-xs text-zinc-300 space-y-1.5">
                      <p>
                        This file will be shared with the{' '}
                        <strong className="text-white">
                          {broadcastRecipients.length} device
                          {broadcastRecipients.length === 1 ? '' : 's'} online now
                        </strong>
                        :
                      </p>
                      <p className="font-mono text-[11px] text-zinc-400">
                        {broadcastRecipients.map((dev) => recipientLabel(dev)).join(', ')}
                      </p>
                      <p className="text-[11px] text-zinc-500">
                        Only these devices will get access. Devices that join later won't
                        see this file.
                      </p>
                    </div>
                  )}
                </div>
              )}
            </div>

            <Notice tone="info">
              From this browser, the file travels to the host over plain HTTP on your local
              network (no HTTPS), so use a Wi-Fi network you trust. On the host, ATP stores
              it in 64 KB chunks over its AES-256-GCM-encrypted TCP leg and verifies the
              finished file with SHA-256.
            </Notice>

            {/* Resumable Transfer Simulation Toggle */}
            <div className="p-4 rounded-xl bg-amber-500/5 border border-amber-500/20">
              <div className="flex items-center justify-between mb-2">
                <div className="flex items-center gap-2">
                  <AlertTriangle className="w-4 h-4 text-amber-400" />
                  <span className="text-xs font-semibold text-white">Simulate Connection Drop (Test Resume)</span>
                </div>
                <input
                  type="checkbox"
                  aria-label="Simulate a connection drop to test resume"
                  checked={simulateDrop}
                  onChange={(e) => setSimulateDrop(e.target.checked)}
                  className="rounded text-agnos-vermilion focus:ring-agnos-vermilion w-4 h-4"
                />
              </div>
              <p className="text-xs text-zinc-400 leading-relaxed">
                Interrupts the socket connection after sending a specified chunk number to test persistent checkpoint storage and client resumption.
              </p>

              {simulateDrop && (
                <div className="mt-3 flex items-center gap-3 text-xs font-mono">
                  <span className="text-zinc-300">Drop after chunk #:</span>
                  <input
                    type="number"
                    aria-label="Drop after chunk number"
                    min="1"
                    max={Math.max(1, calculateChunks(file.size) - 1)}
                    value={dropAfterChunks}
                    onChange={(e) => setDropAfterChunks(parseInt(e.target.value) || 1)}
                    className="w-20 px-2 py-1 rounded bg-black/60 border border-white/[0.1] text-white focus:outline-none focus:border-amber-400"
                  />
                </div>
              )}
            </div>

            {/* Action Button */}
            {!completed ? (
              <button
                type="button"
                disabled={uploading || !canSend}
                onClick={() => {
                  if (targetMode === 'broadcast') setConfirmBroadcast(true);
                  else handleStartTransfer();
                }}
                className="w-full py-3.5 rounded-full text-sm font-semibold bg-agnos-vermilion text-white hover:bg-agnos-vermilion-hover disabled:opacity-50 shadow-lg shadow-agnos-vermilion/20 flex items-center justify-center gap-2 transition-all"
              >
                {uploading ? (
                  <>
                    <RotateCw className="w-4 h-4 animate-spin" />
                    <span>Sending…</span>
                  </>
                ) : (
                  <>
                    <Zap className="w-4 h-4" />
                    <span>
                      {targetMode === 'direct' && !selectedRecipient
                        ? 'Select a Recipient to Send'
                        : targetMode === 'broadcast' && broadcastRecipients.length === 0
                        ? 'No Online Recipients for Broadcast'
                        : targetMode === 'broadcast'
                        ? 'Review Broadcast Recipients'
                        : 'Send File'}
                    </span>
                  </>
                )}
              </button>
            ) : (
              <div className="flex flex-col sm:flex-row items-center gap-3">
                <button
                  onClick={() => navigate('/app/received')}
                  className="w-full sm:flex-1 py-3 rounded-full text-sm font-semibold bg-emerald-500 text-white hover:bg-emerald-600 transition-colors flex items-center justify-center gap-2"
                >
                  <CheckCircle2 className="w-4 h-4" />
                  <span>View in Your Files</span>
                </button>
                <button
                  onClick={() => {
                    setFile(null);
                    setCompleted(false);
                    setProgress(0);
                    setStatusMessage('');
                  }}
                  className="w-full sm:w-auto px-6 py-3 rounded-full text-xs font-medium text-zinc-300 hover:text-white bg-white/[0.05] border border-white/[0.08]"
                >
                  Send Another
                </button>
              </div>
            )}

            {/* Live Progress feedback */}
            {statusMessage && (
              <div
                role="status"
                aria-live="polite"
                className="p-4 rounded-xl bg-white/[0.02] border border-white/[0.06] space-y-2"
              >
                <div className="flex items-center justify-between text-xs font-mono">
                  <span className="text-zinc-300">{statusMessage}</span>
                  {!uploading && (
                    <span className="text-agnos-vermilion font-bold">{progress}%</span>
                  )}
                </div>
                <div
                  className="w-full h-1.5 rounded-full bg-white/[0.06] overflow-hidden"
                  role="progressbar"
                  aria-label="Send progress"
                  aria-valuemin={0}
                  aria-valuemax={100}
                  aria-valuenow={uploading ? undefined : progress}
                >
                  <div
                    className={`h-full rounded-full bg-agnos-vermilion transition-all duration-300 ${uploading ? 'animate-pulse' : ''}`}
                    style={{ width: uploading ? '60%' : `${progress}%` }}
                  />
                </div>
              </div>
            )}

            {error && <Notice tone="error">{error}</Notice>}
          </div>
        )}

        <ConfirmModal
          isOpen={confirmBroadcast}
          title="Broadcast this file?"
          message={
            file
              ? `“${file.name}” will be shared with the ${broadcastRecipients.length} device${broadcastRecipients.length === 1 ? '' : 's'} online now: ${broadcastRecipients.map((dev) => recipientLabel(dev)).join(', ')}. Devices that join later will not get access.`
              : ''
          }
          confirmLabel="Send broadcast"
          cancelLabel="Not yet"
          isDestructive={false}
          onConfirm={async () => {
            setConfirmBroadcast(false);
            await handleStartTransfer();
          }}
          onCancel={() => setConfirmBroadcast(false)}
        />

        {/* Visualizer */}
        <ProtocolVisualizer />
      </div>
    </AppShell>
  );
};
