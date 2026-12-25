import React, { useEffect, useState } from 'react';
import {
  Shield,
  Lock,
  Loader2,
  Clock,
  XCircle,
  Ban,
  Send,
  RotateCcw,
} from 'lucide-react';
import { useDevice } from '../context/DeviceContext';
import { Notice, TrustedNetworkNote } from './StateViews';

/**
 * Shown in place of the /app console until this device is paired with
 * the host (or is the host itself). The landing page stays public.
 */
export const PairingGate: React.FC = () => {
  const {
    pairingStatus,
    deviceName,
    hostDeviceName,
    pairingError,
    requestPairing,
    cancelPairingRequest,
  } = useDevice();

  const [nameInput, setNameInput] = useState(deviceName);
  const [busy, setBusy] = useState(false);
  const [cancelling, setCancelling] = useState(false);
  const [cancelNotice, setCancelNotice] = useState<string | null>(null);

  // Keep the editable name in sync when identity is adopted/renamed,
  // without clobbering what the user is typing in the same state.
  useEffect(() => {
    setNameInput(deviceName);
  }, [deviceName, pairingStatus]);

  const hostLabel = hostDeviceName ? `“${hostDeviceName}”` : 'this host';

  const handleRequest = async () => {
    if (busy || cancelling) return;
    setCancelNotice(null);
    setBusy(true);
    try {
      await requestPairing(nameInput.trim() || deviceName);
    } finally {
      setBusy(false);
    }
  };

  const handleCancel = async () => {
    if (busy || cancelling) return;
    setCancelling(true);
    try {
      const result = await cancelPairingRequest();
      setCancelNotice(
        result === 'cancelled'
          ? 'Pairing request cancelled. You can request access again whenever you are ready.'
          : result === 'approved'
            ? 'The host has already approved this device, so the request can no longer be cancelled. Pairing will finish in a moment; ask the host to revoke this device if you do not want access.'
            : 'Request cancelled on this device, but the host could not be reached to withdraw it there. The host may still see a pending request — this device can no longer claim it, and the host can simply decline it.'
      );
    } finally {
      setCancelling(false);
    }
  };

  const nameField = (
    <div className="text-left">
      <label htmlFor="pairing-device-name" className="text-[11px] font-mono text-zinc-400 block mb-1.5">
        Your device name (shown to the host)
      </label>
      <input
        id="pairing-device-name"
        type="text"
        value={nameInput}
        onChange={(e) => setNameInput(e.target.value)}
        placeholder="e.g. Anirudh's Phone"
        maxLength={64}
        className="w-full px-3.5 py-2.5 rounded-xl bg-black/50 border border-white/[0.1] text-sm text-white placeholder-zinc-500 focus:outline-none focus:border-agnos-vermilion"
      />
    </div>
  );

  const errorBox = pairingError && (
    <Notice tone="error" className="text-left">
      {pairingError}
    </Notice>
  );

  const cancelNoticeBox = cancelNotice && (
    <Notice tone="info" className="text-left">
      {cancelNotice}
    </Notice>
  );

  let body: React.ReactNode;

  if (pairingStatus === 'checking') {
    body = (
      <>
        <div className="w-14 h-14 rounded-2xl bg-white/[0.04] border border-white/[0.08] flex items-center justify-center mx-auto text-agnos-vermilion mb-4">
          <Loader2 className="w-7 h-7 animate-spin" aria-hidden="true" />
        </div>
        <h2 className="text-lg font-semibold text-white mb-1">Checking pairing status…</h2>
        <p className="text-xs text-zinc-400 max-w-sm mx-auto" role="status" aria-live="polite">
          {pairingError ?? `Verifying this device with ${hostLabel}.`}
        </p>
      </>
    );
  } else if (pairingStatus === 'pending') {
    body = (
      <>
        <div className="w-14 h-14 rounded-2xl bg-amber-500/10 border border-amber-500/20 flex items-center justify-center mx-auto text-amber-400 mb-4">
          <Clock className="w-7 h-7" />
        </div>
        <span className="agnos-badge mb-3">
          <span className="w-1.5 h-1.5 rounded-full bg-amber-400 animate-pulse"></span>
          WAITING FOR APPROVAL
        </span>
        <h2 className="text-lg font-semibold text-white mb-1">
          Request sent to {hostLabel}
        </h2>
        <p className="text-xs text-zinc-400 max-w-sm mx-auto mb-6">
          Ask the person hosting to approve <strong className="text-zinc-200">{deviceName}</strong> on
          their device. This page will open automatically once approved.
        </p>
        {errorBox}
        {cancelNoticeBox}
        <div className="flex flex-col sm:flex-row items-center justify-center gap-2.5 mt-2">
          <button
            type="button"
            onClick={handleRequest}
            disabled={busy || cancelling}
            className="inline-flex items-center gap-2 px-5 py-2.5 rounded-full text-xs font-semibold bg-white/[0.06] hover:bg-white/[0.12] text-white border border-white/[0.1] disabled:opacity-50 transition-colors"
          >
            {busy ? <Loader2 className="w-3.5 h-3.5 animate-spin" aria-hidden="true" /> : <RotateCcw className="w-3.5 h-3.5" aria-hidden="true" />}
            Send request again
          </button>
          <button
            type="button"
            onClick={handleCancel}
            disabled={busy || cancelling}
            aria-busy={cancelling}
            className="inline-flex items-center gap-2 px-5 py-2.5 rounded-full text-xs font-medium text-zinc-400 hover:text-white border border-white/[0.08] hover:border-white/[0.16] disabled:opacity-50 transition-colors"
          >
            {cancelling && <Loader2 className="w-3.5 h-3.5 animate-spin" aria-hidden="true" />}
            {cancelling ? 'Cancelling…' : 'Cancel request'}
          </button>
        </div>
      </>
    );
  } else if (pairingStatus === 'denied' || pairingStatus === 'revoked') {
    const denied = pairingStatus === 'denied';
    body = (
      <>
        <div className="w-14 h-14 rounded-2xl bg-rose-500/10 border border-rose-500/20 flex items-center justify-center mx-auto text-rose-400 mb-4">
          {denied ? <XCircle className="w-7 h-7" /> : <Ban className="w-7 h-7" />}
        </div>
        <h2 className="text-lg font-semibold text-white mb-1">
          {denied ? 'Request declined' : 'Access revoked'}
        </h2>
        <p className="text-xs text-zinc-400 max-w-sm mx-auto mb-6">
          {denied
            ? `The host of ${hostLabel} declined this device's pairing request. You can ask again — make sure the name below is one they'll recognise.`
            : `The host of ${hostLabel} revoked this device's access. Your previous transfers are no longer visible from here. You can request access again.`}
        </p>
        <div className="space-y-4 max-w-sm mx-auto">
          {nameField}
          {errorBox}
          <button
            onClick={handleRequest}
            disabled={busy || !nameInput.trim()}
            className="w-full inline-flex items-center justify-center gap-2 px-5 py-3 rounded-full text-sm font-semibold bg-agnos-vermilion text-white hover:bg-agnos-vermilion-hover disabled:opacity-50 shadow-lg shadow-agnos-vermilion/20 transition-all"
          >
            {busy ? <Loader2 className="w-4 h-4 animate-spin" /> : <Send className="w-4 h-4" />}
            Request access again
          </button>
        </div>
      </>
    );
  } else {
    // unpaired
    body = (
      <>
        <div className="w-14 h-14 rounded-2xl bg-agnos-vermilion/10 border border-agnos-vermilion/30 flex items-center justify-center mx-auto text-agnos-vermilion mb-4">
          <Lock className="w-7 h-7" />
        </div>
        <span className="agnos-badge mb-3">
          <Shield className="w-3 h-3 text-agnos-vermilion" />
          PAIRING REQUIRED
        </span>
        <h2 className="text-lg font-semibold text-white mb-1">
          Request access to {hostLabel}
        </h2>
        <p className="text-xs text-zinc-400 max-w-sm mx-auto mb-6">
          Devices must be approved by the host before they can send or receive files.
          Once paired, you see only transfers you sent or received — not anyone else's.
        </p>
        <div className="space-y-4 max-w-sm mx-auto">
          {cancelNoticeBox}
          {nameField}
          {errorBox}
          <button
            type="button"
            onClick={handleRequest}
            disabled={busy || !nameInput.trim()}
            className="w-full inline-flex items-center justify-center gap-2 px-5 py-3 rounded-full text-sm font-semibold bg-agnos-vermilion text-white hover:bg-agnos-vermilion-hover disabled:opacity-50 shadow-lg shadow-agnos-vermilion/20 transition-all"
          >
            {busy ? <Loader2 className="w-4 h-4 animate-spin" aria-hidden="true" /> : <Send className="w-4 h-4" aria-hidden="true" />}
            Request access
          </button>
          <p className="text-[11px] text-zinc-500">
            The host will see your device name and network address and can approve or
            decline. No files are shared until they approve.
          </p>
        </div>
      </>
    );
  }

  return (
    <div className="max-w-xl mx-auto py-10 sm:py-16">
      <div className="agnos-card p-8 sm:p-10 text-center">{body}</div>
      <TrustedNetworkNote className="mt-4 text-left" />
    </div>
  );
};
