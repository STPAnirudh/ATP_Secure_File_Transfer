import React from 'react';
import { AlertCircle, CheckCircle2, Info, Loader2, RefreshCw, Wifi } from 'lucide-react';

/**
 * Shared empty / loading / error / feedback states so every page reports
 * the same way: errors look like errors (not green, not an empty list),
 * loading is announced, and failures offer a retry.
 */

export type NoticeTone = 'success' | 'error' | 'info';

const noticeClasses: Record<NoticeTone, string> = {
  success: 'bg-emerald-500/10 border-emerald-500/20 text-emerald-400',
  error: 'bg-rose-500/10 border-rose-500/20 text-rose-400',
  info: 'bg-white/[0.04] border-white/[0.1] text-zinc-300',
};

export const Notice: React.FC<{
  tone?: NoticeTone;
  children: React.ReactNode;
  className?: string;
}> = ({ tone = 'info', children, className = '' }) => (
  <div
    role={tone === 'error' ? 'alert' : 'status'}
    className={`p-3 rounded-xl border text-xs flex items-start gap-2 ${noticeClasses[tone]} ${className}`}
  >
    {tone === 'success' ? (
      <CheckCircle2 className="w-4 h-4 flex-shrink-0 mt-px" aria-hidden="true" />
    ) : tone === 'error' ? (
      <AlertCircle className="w-4 h-4 flex-shrink-0 mt-px" aria-hidden="true" />
    ) : (
      <Info className="w-4 h-4 flex-shrink-0 mt-px" aria-hidden="true" />
    )}
    <span className="leading-relaxed">{children}</span>
  </div>
);

export const LoadingState: React.FC<{ label: string; className?: string }> = ({
  label,
  className = '',
}) => (
  <div
    role="status"
    aria-live="polite"
    className={`agnos-card p-10 text-center ${className}`}
  >
    <Loader2 className="w-6 h-6 animate-spin text-agnos-vermilion mx-auto mb-3" aria-hidden="true" />
    <p className="text-xs text-zinc-400">{label}</p>
  </div>
);

export const ErrorState: React.FC<{
  title: string;
  message: string;
  onRetry?: () => void;
  className?: string;
}> = ({ title, message, onRetry, className = '' }) => (
  <div role="alert" className={`agnos-card p-10 text-center ${className}`}>
    <AlertCircle className="w-8 h-8 text-rose-400 mx-auto mb-3" aria-hidden="true" />
    <h3 className="text-sm font-semibold text-white mb-1">{title}</h3>
    <p className="text-xs text-zinc-400 max-w-sm mx-auto">{message}</p>
    {onRetry && (
      <button
        type="button"
        onClick={onRetry}
        className="mt-4 inline-flex items-center gap-2 px-4 py-2 rounded-full text-xs font-semibold bg-white/[0.08] hover:bg-white/[0.15] text-white border border-white/[0.1] transition-colors cursor-pointer"
      >
        <RefreshCw className="w-3.5 h-3.5" aria-hidden="true" />
        Try again
      </button>
    )}
  </div>
);

export const EmptyState: React.FC<{
  icon: React.ReactNode;
  title: string;
  message: React.ReactNode;
  children?: React.ReactNode;
  className?: string;
}> = ({ icon, title, message, children, className = '' }) => (
  <div className={`agnos-card p-12 text-center ${className}`}>
    <div
      className="w-12 h-12 rounded-2xl bg-white/[0.04] border border-white/[0.08] flex items-center justify-center mx-auto text-zinc-500 mb-3"
      aria-hidden="true"
    >
      {icon}
    </div>
    <h3 className="text-sm font-semibold text-white mb-1">{title}</h3>
    <p className="text-xs text-zinc-400 max-w-sm mx-auto">{message}</p>
    {children}
  </div>
);

/**
 * Plain, non-alarmist guidance about the transport: the web console talks
 * to the host over plain HTTP on the local network, so ATP is meant for a
 * Wi-Fi network you trust. The AES-GCM encryption covers ATP's TCP leg;
 * it does not turn the browser-to-host HTTP leg into HTTPS.
 */
export const TrustedNetworkNote: React.FC<{ className?: string }> = ({ className = '' }) => (
  <div
    className={`p-4 rounded-2xl bg-white/[0.02] border border-white/[0.06] flex items-start gap-3 text-xs text-zinc-400 ${className}`}
  >
    <Wifi className="w-4 h-4 text-agnos-vermilion flex-shrink-0 mt-0.5" aria-hidden="true" />
    <div className="leading-relaxed">
      <strong className="text-white block mb-0.5">Use ATP on a Wi-Fi network you trust</strong>
      This console reaches the host over plain HTTP on your local network — there is no
      HTTPS — so someone else on the same network could observe that traffic, including
      files uploaded or downloaded through the browser. Pairing approval controls who
      can use ATP, and ATP's own TCP leg encrypts chunks with AES-256-GCM, but neither
      replaces a trusted network. Avoid public or shared Wi-Fi for sensitive files.
    </div>
  </div>
);
