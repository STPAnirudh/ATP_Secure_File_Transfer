import React, { useEffect, useState } from 'react';
import {
  Key,
  Lock,
  FileCheck2,
  AlertOctagon,
  RefreshCw,
  CheckCircle2,
  Info,
} from 'lucide-react';
import { AppShell } from '../components/AppShell';
import { api } from '../services/api';
import { SecurityStatus } from '../types';
import { useDevice } from '../context/DeviceContext';
import { ErrorState, LoadingState, Notice, TrustedNetworkNote } from '../components/StateViews';

export const SecurityPage: React.FC = () => {
  const { isHostAdmin } = useDevice();
  const [security, setSecurity] = useState<SecurityStatus | null>(null);
  const [loading, setLoading] = useState(true);
  const [loadError, setLoadError] = useState<string | null>(null);

  const loadSecurity = async () => {
    try {
      const data = await api.getSecurityStatus();
      setSecurity(data);
      setLoadError(null);
    } catch {
      setLoadError('Could not load security status from the host. The descriptions below still apply; live values may be missing.');
    } finally {
      setLoading(false);
    }
  };

  useEffect(() => {
    loadSecurity();
    const interval = setInterval(loadSecurity, 5000);
    return () => clearInterval(interval);
  }, []);

  return (
    <AppShell>
      <div className="flex flex-col sm:flex-row sm:items-center justify-between gap-4 mb-8">
        <div>
          <span className="agnos-badge mb-2">
            <span className="w-1.5 h-1.5 rounded-full bg-agnos-vermilion"></span>
            SECURITY
          </span>
          <h1 className="text-2xl sm:text-3xl font-bold tracking-tight text-white">
            Security
          </h1>
          <p className="text-xs sm:text-sm text-zinc-400 mt-1">
            How ATP protects transfers, and where its limits are. Please read the network note first.
          </p>
        </div>

        <button
          onClick={() => {
            setLoading(true);
            loadSecurity();
          }}
          className="inline-flex items-center gap-2 px-4 py-2 rounded-full bg-white/[0.04] hover:bg-white/[0.08] text-xs font-medium text-zinc-300 border border-white/[0.08] transition-colors self-start sm:self-auto"
        >
          <RefreshCw className={`w-3.5 h-3.5 ${loading ? 'animate-spin' : ''}`} />
          Refresh Parameters
        </button>
      </div>

      <TrustedNetworkNote className="mb-8" />
      {loadError && (
        <Notice tone="error" className="mb-8">
          {loadError}
        </Notice>
      )}

      {/* Grid of Cryptographic Pillars */}
      <div className="grid grid-cols-1 md:grid-cols-4 gap-4 mb-8">
        <div className="agnos-card p-5">
          <div className="w-10 h-10 rounded-xl bg-agnos-vermilion/10 text-agnos-vermilion flex items-center justify-center mb-3">
            <Lock className="w-5 h-5" />
          </div>
          <h3 className="text-sm font-semibold text-white mb-1">Authenticated Cipher</h3>
          <div className="font-mono text-xs text-zinc-300 font-bold mb-1">
            {security?.cipher_suite || 'AES-256-GCM'}
          </div>
          <p className="text-[11px] text-zinc-400">
            Confidentiality & chunk authentication tag (128-bit MAC).
          </p>
        </div>

        <div className="agnos-card p-5">
          <div className="w-10 h-10 rounded-xl bg-cyan-500/10 text-cyan-400 flex items-center justify-center mb-3">
            <Key className="w-5 h-5" />
          </div>
          <h3 className="text-sm font-semibold text-white mb-1">Key Establishment</h3>
          <div className="font-mono text-xs text-zinc-300 font-bold mb-1">
            {security?.key_exchange || 'X25519 + HKDF'}
          </div>
          <p className="text-[11px] text-zinc-400">
            Ephemeral Diffie-Hellman per TCP session (forward secrecy against passive recording).
          </p>
        </div>

        <div className="agnos-card p-5">
          <div className="w-10 h-10 rounded-xl bg-emerald-500/10 text-emerald-400 flex items-center justify-center mb-3">
            <FileCheck2 className="w-5 h-5" />
          </div>
          <h3 className="text-sm font-semibold text-white mb-1">Integrity Digest</h3>
          <div className="font-mono text-xs text-zinc-300 font-bold mb-1">
            SHA-256
          </div>
          <p className="text-[11px] text-zinc-400">
            Full-file digest checked after reassembly.
          </p>
        </div>

        <div className="agnos-card p-5">
          <div className="w-10 h-10 rounded-xl bg-amber-500/10 text-amber-400 flex items-center justify-center mb-3">
            <AlertOctagon className="w-5 h-5" />
          </div>
          <h3 className="text-sm font-semibold text-white mb-1">Anti-Replay / Nonce</h3>
          <div className="font-mono text-xs text-zinc-300 font-bold mb-1">
            96-bit Unique Nonce
          </div>
          <p className="text-[11px] text-zinc-400">
            Counter-based nonce, unique per chunk within a session.
          </p>
        </div>
      </div>

      {/* Crucial Concept Clarification: Why each layer exists */}
      <div className="agnos-card p-6 mb-8">
        <div className="flex items-center gap-2 mb-4">
          <Info className="w-4 h-4 text-agnos-vermilion" />
          <h2 className="text-base font-semibold text-white tracking-tight">
            What each layer does — and does not do
          </h2>
        </div>

        <div className="grid grid-cols-1 md:grid-cols-2 gap-4 text-xs leading-relaxed text-zinc-300">
          <div className="p-4 rounded-xl bg-white/[0.02] border border-white/[0.04]">
            <strong className="text-white block mb-1 text-sm">1. Pairing approval decides who can use ATP</strong>
            <p className="text-zinc-400">
              A new device cannot send or receive files until the host approves it. Approved
              devices hold a token the host can revoke at any time, and each device sees only
              transfers it sent or received. Approval is a human decision — only approve
              devices you recognise.
            </p>
          </div>

          <div className="p-4 rounded-xl bg-white/[0.02] border border-white/[0.04]">
            <strong className="text-white block mb-1 text-sm">2. AES-256-GCM protects ATP's TCP leg</strong>
            <p className="text-zinc-400">
              On ATP's TCP connection, each 64 KB chunk is encrypted with AES-256-GCM under a
              session key derived from an ephemeral X25519 exchange. The 128-bit authentication
              tag means a modified chunk is rejected instead of written. This does not cover
              the browser-to-host HTTP leg described above, and the key exchange is not
              certificate-authenticated — another reason to stay on a trusted network.
            </p>
          </div>

          <div className="p-4 rounded-xl bg-white/[0.02] border border-white/[0.04]">
            <strong className="text-white block mb-1 text-sm">3. SHA-256 checks the finished file</strong>
            <p className="text-zinc-400">
              After reassembly, the host compares the file's SHA-256 digest with the expected
              digest. A mismatch — from corruption, missing or reordered chunks — means the
              transfer is not marked complete.
            </p>
          </div>

          <div className="p-4 rounded-xl bg-white/[0.02] border border-white/[0.04]">
            <strong className="text-white block mb-1 text-sm">4. Resume offsets are checked by the host</strong>
            <p className="text-zinc-400">
              When a transfer resumes, the host does not take the client's word for how much
              arrived. It checks its checkpoint records against the partial file on disk before
              agreeing where to continue.
            </p>
          </div>
        </div>
      </div>

      {/* Security Audit Trail */}
      <div>
        <h2 className="text-base font-semibold text-white tracking-tight mb-4">
          Security audit events
        </h2>

        {loading && !security ? (
          <LoadingState label="Loading security status…" />
        ) : loadError && !security ? (
          <ErrorState
            title="Security status unavailable"
            message={loadError}
            onRetry={() => {
              setLoading(true);
              loadSecurity();
            }}
          />
        ) : security?.audit_logs && security.audit_logs.length > 0 ? (
          <div className="agnos-card overflow-hidden">
            <table className="w-full text-left text-xs font-mono">
              <thead className="bg-white/[0.03] border-b border-white/[0.06] text-zinc-400">
                <tr>
                  <th className="py-3 px-4">Timestamp</th>
                  <th className="py-3 px-4">Event</th>
                  <th className="py-3 px-4">Cipher Suite</th>
                  <th className="py-3 px-4">Key Exchange</th>
                  <th className="py-3 px-4">Status</th>
                  <th className="py-3 px-4">Details</th>
                </tr>
              </thead>
              <tbody className="divide-y divide-white/[0.04]">
                {security.audit_logs.map((log) => (
                  <tr key={log.id} className="hover:bg-white/[0.02]">
                    <td className="py-3 px-4 text-zinc-500 whitespace-nowrap">
                      {new Date(log.timestamp).toLocaleTimeString()}
                    </td>
                    <td className="py-3 px-4 font-semibold text-white">
                      {log.event}
                    </td>
                    <td className="py-3 px-4 text-zinc-300">
                      {log.cipher_suite}
                    </td>
                    <td className="py-3 px-4 text-zinc-300">
                      {log.key_exchange}
                    </td>
                    <td className="py-3 px-4">
                      <span className="inline-flex items-center gap-1 text-emerald-400">
                        <CheckCircle2 className="w-3.5 h-3.5" />
                        {log.status}
                      </span>
                    </td>
                    <td className="py-3 px-4 text-zinc-400 font-sans">
                      {log.details}
                    </td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        ) : (
          <div className="agnos-card p-8 text-center text-xs text-zinc-500">
            {isHostAdmin
              ? 'No security audit events recorded yet.'
              : 'Detailed audit events are only visible on the host device.'}
          </div>
        )}
      </div>
    </AppShell>
  );
};
