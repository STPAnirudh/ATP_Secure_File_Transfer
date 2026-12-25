import React, { useState, useEffect } from 'react';
import { Link } from 'react-router-dom';
import {
  ArrowRight,
  Lock,
  Cpu,
  CheckCircle2,
  RotateCcw,
  Terminal,
  Key,
} from 'lucide-react';
import { Navbar } from '../components/Navbar';
import { Footer } from '../components/Footer';
import { ProtocolVisualizer } from '../components/ProtocolVisualizer';
import { NetworkQrCard } from '../components/NetworkQrCard';
import { api } from '../services/api';
import { ServerHealth } from '../types';

export const LandingPage: React.FC = () => {
  const [health, setHealth] = useState<ServerHealth | null>(null);
  const [healthChecked, setHealthChecked] = useState(false);

  useEffect(() => {
    api.getHealth()
      .then(setHealth)
      .catch(() => setHealth(null))
      .finally(() => setHealthChecked(true));
  }, []);

  return (
    <div className="min-h-screen bg-agnos-dark text-white selection:bg-agnos-vermilion selection:text-white w-full max-w-full overflow-x-hidden">
      <Navbar />

      {/* HERO SECTION */}
      <section className="relative pt-20 pb-28 overflow-hidden">
        {/* Subtle background ambient lights (optimized for smooth performance) */}
        <div className="absolute top-1/4 left-1/2 -translate-x-1/2 -translate-y-1/2 w-[500px] h-[300px] bg-agnos-vermilion/10 rounded-full blur-3xl pointer-events-none" />
        <div className="absolute top-10 right-10 w-48 h-48 bg-blue-500/5 rounded-full blur-2xl pointer-events-none" />

        <div className="max-w-7xl mx-auto px-4 sm:px-6 lg:px-8 relative z-10">
          <div className="max-w-4xl mx-auto text-center">
            {/* Pill badge */}
            <div className="inline-flex items-center gap-2 px-4 py-1.5 rounded-full bg-white/[0.04] border border-white/[0.08] text-xs font-medium text-zinc-300 mb-8 backdrop-blur-md">
              <span className="w-2 h-2 rounded-full bg-agnos-vermilion animate-ping" />
              <span>ATP Secure File Transfer • For your local network</span>
            </div>

            {/* Agnos-styled Headline */}
            <h1 className="text-4xl sm:text-6xl lg:text-7xl font-extrabold tracking-tightest leading-[1.08] mb-6">
              Send files between your devices,{' '}
              <span className="font-editorial text-agnos-vermilion font-normal tracking-normal text-5xl sm:text-7xl lg:text-8xl inline-block -rotate-2">
                resume
              </span>{' '}
              if interrupted.
            </h1>

            {/* Lead description */}
            <p className="text-base sm:text-xl text-zinc-400 font-normal leading-relaxed max-w-2xl mx-auto mb-10">
              ATP runs on one host device on your Wi-Fi network. The host approves each device, transfers move in resumable 64 KB chunks, and completed files are checked against their SHA-256 digest. Each device sees only its own transfers.
            </p>

            {/* Dual CTAs */}
            <div className="flex flex-col sm:flex-row items-center justify-center gap-4">
              <Link
                to="/app/send"
                className="w-full sm:w-auto inline-flex items-center justify-center gap-2.5 px-8 py-3.5 rounded-full text-sm font-semibold bg-agnos-vermilion text-white hover:bg-agnos-vermilion-hover shadow-xl shadow-agnos-vermilion/25 transition-all hover:scale-[1.02] active:scale-[0.98]"
              >
                <Terminal className="w-4 h-4" />
                Open the console
                <ArrowRight className="w-4 h-4" />
              </Link>
              <Link
                to="/app/transfers"
                className="w-full sm:w-auto inline-flex items-center justify-center gap-2 px-8 py-3.5 rounded-full text-sm font-medium text-zinc-300 hover:text-white bg-white/[0.04] hover:bg-white/[0.08] border border-white/[0.08] transition-colors"
              >
                View your transfers
              </Link>
            </div>

            {/* Quick status line */}
            <div className="mt-12 flex items-center justify-center gap-6 text-xs text-zinc-500 font-mono">
              <div className="flex items-center gap-1.5">
                <CheckCircle2 className="w-3.5 h-3.5 text-emerald-400" />
                <span>Host-approved pairing</span>
              </div>
              <div className="flex items-center gap-1.5">
                <CheckCircle2 className="w-3.5 h-3.5 text-emerald-400" />
                <span>Resumable 64 KB chunks</span>
              </div>
              <div className="flex items-center gap-1.5">
                <CheckCircle2 className="w-3.5 h-3.5 text-emerald-400" />
                <span>SHA-256 verification</span>
              </div>
            </div>
          </div>

          {/* Interactive Protocol Preview Mockup Frame */}
          <div className="mt-16 max-w-5xl mx-auto rounded-3xl bg-white/[0.02] border border-white/[0.1] p-4 sm:p-8 backdrop-blur-2xl shadow-2xl shadow-black/80">
            <div className="flex items-center justify-between pb-6 mb-6 border-b border-white/[0.06]">
              <div className="flex items-center gap-3">
                <div className="flex gap-1.5">
                  <div className="w-3 h-3 rounded-full bg-rose-500/80" />
                  <div className="w-3 h-3 rounded-full bg-amber-500/80" />
                  <div className="w-3 h-3 rounded-full bg-emerald-500/80" />
                </div>
                <span className="text-xs font-mono text-zinc-400">
                  Example transfer (illustration)
                </span>
              </div>
              <div className="flex items-center gap-2 text-xs font-mono text-emerald-400">
                <span className="w-2 h-2 rounded-full bg-emerald-400 animate-pulse" />
                <span role="status">{!healthChecked ? 'CHECKING HOST…' : health ? `HOST ONLINE${health.device_name ? ` — ${health.device_name}` : ''}` : 'HOST NOT REACHABLE FROM HERE'}</span>
              </div>
            </div>

            {/* Mock live transfer visualizer */}
            <div className="grid grid-cols-1 md:grid-cols-3 gap-6">
              <div className="rounded-2xl bg-white/[0.03] border border-white/[0.06] p-5">
                <div className="flex items-center justify-between text-xs text-zinc-400 mb-2">
                  <span>Transfer Session</span>
                  <span className="font-mono text-zinc-300">#atp-982f</span>
                </div>
                <div className="text-lg font-bold text-white mb-1">dataset-large-archive.tar.gz</div>
                <div className="text-xs text-zinc-400 font-mono mb-4">482.4 MB • 7,719 chunks</div>
                <div className="space-y-1.5">
                  <div className="flex justify-between text-xs font-mono">
                    <span className="text-zinc-400">Transferred: 368.5 MB</span>
                    <span className="text-agnos-vermilion font-bold">76.4%</span>
                  </div>
                  <div className="w-full h-2 rounded-full bg-white/[0.06] overflow-hidden">
                    <div className="w-[76.4%] h-full rounded-full bg-agnos-vermilion" />
                  </div>
                </div>
                <div className="mt-4 flex items-center gap-2 text-[11px] text-emerald-400 font-mono">
                  <CheckCircle2 className="w-3.5 h-3.5" />
                  <span>5,897 AEAD Tags Verified</span>
                </div>
              </div>

              <div className="rounded-2xl bg-white/[0.03] border border-white/[0.06] p-5">
                <div className="text-xs text-zinc-400 mb-2">Resume checkpoint</div>
                <div className="space-y-3 font-mono text-xs">
                  <div className="flex justify-between p-2 rounded bg-black/40 border border-white/[0.04]">
                    <span className="text-zinc-400">Last Acked Offset</span>
                    <span className="text-zinc-200">386,400,256 B</span>
                  </div>
                  <div className="flex justify-between p-2 rounded bg-black/40 border border-white/[0.04]">
                    <span className="text-zinc-400">Server Partial File</span>
                    <span className="text-emerald-400">VALIDATED ON DISK</span>
                  </div>
                  <div className="flex justify-between p-2 rounded bg-black/40 border border-white/[0.04]">
                    <span className="text-zinc-400">If interrupted</span>
                    <span className="text-cyan-400">RESUME FROM CHECKPOINT</span>
                  </div>
                </div>
              </div>

              <div className="rounded-2xl bg-white/[0.03] border border-white/[0.06] p-5">
                <div className="text-xs text-zinc-400 mb-2">ATP TCP leg</div>
                <div className="space-y-2 text-xs">
                  <div>
                    <div className="text-zinc-500 text-[11px]">Session Cipher</div>
                    <div className="font-mono text-white font-medium">AES-256-GCM (RFC 5116)</div>
                  </div>
                  <div>
                    <div className="text-zinc-500 text-[11px]">Key Exchange</div>
                    <div className="font-mono text-white font-medium">X25519 Ephemeral ECDH</div>
                  </div>
                  <div>
                    <div className="text-zinc-500 text-[11px]">Integrity Digest</div>
                    <div className="font-mono text-emerald-400 text-[11px] truncate">
                      SHA256: e3b0c44298fc1c149afbf4c8996fb9...
                    </div>
                  </div>
                </div>
              </div>
            </div>
          </div>

          {/* Cross-Device Access QR Code */}
          <div className="mt-12 max-w-xl mx-auto">
            <NetworkQrCard />
          </div>
        </div>
      </section>

      {/* COMPARISON SECTION — Closely adapted from Agnos "Other agencies vs Agnos" */}
      <section id="comparison" className="py-24 border-t border-white/[0.06] bg-white/[0.01]">
        <div className="max-w-7xl mx-auto px-4 sm:px-6 lg:px-8">
          <div className="text-center max-w-3xl mx-auto mb-16">
            <span className="agnos-badge mb-4">
              <span className="w-1.5 h-1.5 rounded-full bg-agnos-vermilion"></span>
              HOW IT COMPARES
            </span>
            <h2 className="text-3xl sm:text-5xl font-extrabold tracking-tight mb-4">
              What ATP adds over a plain upload.
            </h2>
            <p className="text-zinc-400 text-sm sm:text-base">
              A plain browser upload has no pairing, no resume checkpoint, and no digest check. ATP adds those — while still being a local-network tool, not an internet service.
            </p>
          </div>

          <div className="grid grid-cols-1 md:grid-cols-2 gap-8 max-w-5xl mx-auto">
            {/* Traditional Transfers Card */}
            <div className="rounded-3xl bg-white/[0.02] border border-rose-500/20 p-8 relative overflow-hidden">
              <div className="flex items-center justify-between mb-6">
                <span className="text-xs font-semibold uppercase tracking-wider text-rose-400 font-mono">
                  Plain upload
                </span>
                <span className="px-3 py-1 rounded-full text-xs bg-rose-500/10 text-rose-400 border border-rose-500/20">
                  No safeguards
                </span>
              </div>
              <h3 className="text-xl font-bold text-white mb-6">What can go wrong</h3>

              <ul className="space-y-4 text-sm text-zinc-400">
                <li className="flex items-start gap-3">
                  <div className="w-5 h-5 rounded-full bg-rose-500/10 text-rose-400 flex items-center justify-center flex-shrink-0 mt-0.5">
                    ✕
                  </div>
                  <span><strong>Restart from zero:</strong> A dropped connection can mean sending the whole file again.</span>
                </li>
                <li className="flex items-start gap-3">
                  <div className="w-5 h-5 rounded-full bg-rose-500/10 text-rose-400 flex items-center justify-center flex-shrink-0 mt-0.5">
                    ✕
                  </div>
                  <span><strong>No integrity check:</strong> A truncated or corrupted file may only be noticed when it is opened.</span>
                </li>
                <li className="flex items-start gap-3">
                  <div className="w-5 h-5 rounded-full bg-rose-500/10 text-rose-400 flex items-center justify-center flex-shrink-0 mt-0.5">
                    ✕
                  </div>
                  <span><strong>Anyone with the link:</strong> Without pairing approval, anyone who can reach the page can try to use it.</span>
                </li>
                <li className="flex items-start gap-3">
                  <div className="w-5 h-5 rounded-full bg-rose-500/10 text-rose-400 flex items-center justify-center flex-shrink-0 mt-0.5">
                    ✕
                  </div>
                  <span><strong>No per-user privacy:</strong> Shared folders often show everyone everything.</span>
                </li>
              </ul>
            </div>

            {/* ATP Protocol Card */}
            <div className="rounded-3xl bg-gradient-to-b from-white/[0.05] to-white/[0.02] border border-agnos-vermilion/40 p-8 relative overflow-hidden shadow-xl shadow-agnos-vermilion/5">
              <div className="flex items-center justify-between mb-6">
                <span className="text-xs font-semibold uppercase tracking-wider text-agnos-vermilion font-mono">
                  ATP Secure File Transfer
                </span>
                <span className="px-3 py-1 rounded-full text-xs bg-agnos-vermilion/15 text-agnos-vermilion border border-agnos-vermilion/30">
                  Paired & verified
                </span>
              </div>
              <h3 className="text-xl font-bold text-white mb-6">How ATP handles it</h3>

              <ul className="space-y-4 text-sm text-zinc-300">
                <li className="flex items-start gap-3">
                  <CheckCircle2 className="w-5 h-5 text-agnos-vermilion flex-shrink-0 mt-0.5" />
                  <span><strong>Resume from a checkpoint:</strong> The host records confirmed progress and checks the partial file before resuming.</span>
                </li>
                <li className="flex items-start gap-3">
                  <CheckCircle2 className="w-5 h-5 text-agnos-vermilion flex-shrink-0 mt-0.5" />
                  <span><strong>Authenticated chunks:</strong> On ATP's TCP leg, every chunk carries an AES-256-GCM tag that is checked before writing.</span>
                </li>
                <li className="flex items-start gap-3">
                  <CheckCircle2 className="w-5 h-5 text-agnos-vermilion flex-shrink-0 mt-0.5" />
                  <span><strong>Bounded 64 KB chunks:</strong> Files move in fixed-size chunks instead of one large in-memory payload.</span>
                </li>
                <li className="flex items-start gap-3">
                  <CheckCircle2 className="w-5 h-5 text-agnos-vermilion flex-shrink-0 mt-0.5" />
                  <span><strong>SHA-256 validation:</strong> The assembled file is hashed and compared with the expected digest before it is marked complete.</span>
                </li>
              </ul>
            </div>
          </div>
        </div>
      </section>

      {/* CORE CAPABILITIES BENTO GRID */}
      <section id="features" className="py-24 border-t border-white/[0.06]">
        <div className="max-w-7xl mx-auto px-4 sm:px-6 lg:px-8">
          <div className="text-center max-w-3xl mx-auto mb-16">
            <span className="agnos-badge mb-4">
              <span className="w-1.5 h-1.5 rounded-full bg-agnos-vermilion"></span>
              CORE CAPABILITIES
            </span>
            <h2 className="text-3xl sm:text-5xl font-extrabold tracking-tight mb-4">
              Built for a trusted local network.
            </h2>
            <p className="text-zinc-400 text-sm sm:text-base">
              Pairing, resumable chunks, and digest verification — with the limits stated plainly.
            </p>
          </div>

          <div className="grid grid-cols-1 md:grid-cols-3 gap-6">
            {/* Bento Card 1 (Cryptography Suite) */}
            <div id="security" className="agnos-card agnos-card-hover p-8 md:col-span-2">
              <div className="flex items-center justify-between mb-6">
                <div className="w-12 h-12 rounded-2xl bg-agnos-vermilion/10 border border-agnos-vermilion/20 flex items-center justify-center text-agnos-vermilion">
                  <Lock className="w-6 h-6" />
                </div>
                <Link
                  to="/app/security"
                  className="inline-flex items-center gap-1.5 px-3.5 py-1.5 rounded-full text-xs font-semibold text-agnos-vermilion bg-agnos-vermilion/10 border border-agnos-vermilion/20 hover:bg-agnos-vermilion/20 transition-colors"
                >
                  <span>Security details</span>
                  <ArrowRight className="w-3.5 h-3.5" />
                </Link>
              </div>
              <h3 className="text-2xl font-bold text-white mb-3">
                AES-256-GCM on ATP's TCP leg
              </h3>
              <p className="text-sm text-zinc-400 leading-relaxed mb-6">
                Chunks on ATP's TCP connection are encrypted with AES-256-GCM under a per-session key, each with a unique 96-bit nonce and a 128-bit authentication tag, so modified chunks are rejected. Note the scope: this browser console reaches the host over plain HTTP on the local network (no HTTPS), so use ATP on Wi-Fi you trust — see the Security page.
              </p>
              <div className="flex flex-wrap gap-2 text-xs font-mono text-zinc-300">
                <span className="px-3 py-1 rounded-full bg-white/[0.05] border border-white/[0.08]">256-bit Key</span>
                <span className="px-3 py-1 rounded-full bg-white/[0.05] border border-white/[0.08]">96-bit Nonce</span>
                <span className="px-3 py-1 rounded-full bg-white/[0.05] border border-white/[0.08]">128-bit Tag</span>
                <span className="px-3 py-1 rounded-full bg-emerald-500/10 text-emerald-400 border border-emerald-500/20">Tamper Rejection</span>
              </div>
            </div>

            {/* Bento Card 2 */}
            <div className="agnos-card agnos-card-hover p-8">
              <div className="w-12 h-12 rounded-2xl bg-cyan-500/10 border border-cyan-500/20 flex items-center justify-center text-cyan-400 mb-6">
                <RotateCcw className="w-6 h-6" />
              </div>
              <h3 className="text-2xl font-bold text-white mb-3">
                Resumable transfers
              </h3>
              <p className="text-sm text-zinc-400 leading-relaxed mb-4">
                If a transfer is interrupted, it can be resumed later. The host checks the partial file against its checkpoint records before agreeing where to continue.
              </p>
              <div className="text-xs font-mono text-cyan-400">
                &gt; SQLite checkpoints on the host
              </div>
            </div>

            {/* Bento Card 3 */}
            <div className="agnos-card agnos-card-hover p-8">
              <div className="w-12 h-12 rounded-2xl bg-amber-500/10 border border-amber-500/20 flex items-center justify-center text-amber-400 mb-6">
                <Cpu className="w-6 h-6" />
              </div>
              <h3 className="text-2xl font-bold text-white mb-3">
                Several devices at once
              </h3>
              <p className="text-sm text-zinc-400 leading-relaxed mb-4">
                Multiple approved devices can be online and transfer at the same time, each seeing only its own files.
              </p>
              <div className="text-xs font-mono text-amber-400">
                &gt; Per-device pairing tokens
              </div>
            </div>

            {/* Bento Card 4 */}
            <div className="agnos-card agnos-card-hover p-8 md:col-span-2">
              <div className="w-12 h-12 rounded-2xl bg-emerald-500/10 border border-emerald-500/20 flex items-center justify-center text-emerald-400 mb-6">
                <Key className="w-6 h-6" />
              </div>
              <h3 className="text-2xl font-bold text-white mb-3">
                X25519 session keys & SHA-256 digest
              </h3>
              <p className="text-sm text-zinc-400 leading-relaxed mb-6">
                TCP session keys are derived from an ephemeral X25519 exchange with HKDF-SHA256 and are not sent over the network. After reassembly, a full SHA-256 comparison checks the finished file against the expected digest.
              </p>
              <div className="flex flex-wrap gap-2 text-xs font-mono text-zinc-300">
                <span className="px-3 py-1 rounded-full bg-white/[0.05] border border-white/[0.08]">Curve25519</span>
                <span className="px-3 py-1 rounded-full bg-white/[0.05] border border-white/[0.08]">HKDF-SHA256 Derivation</span>
                <span className="px-3 py-1 rounded-full bg-white/[0.05] border border-white/[0.08]">SHA-256 file digest</span>
              </div>
            </div>
          </div>
        </div>
      </section>

      {/* TECHNICAL FRAMING DIAGRAM */}
      <section id="workflow" className="py-24 border-t border-white/[0.06] bg-white/[0.01]">
        <div className="max-w-7xl mx-auto px-4 sm:px-6 lg:px-8">
          <div className="text-center max-w-3xl mx-auto mb-16">
            <span className="agnos-badge mb-4">
              <span className="w-1.5 h-1.5 rounded-full bg-agnos-vermilion"></span>
              UNDER THE HOOD
            </span>
            <h2 className="text-3xl sm:text-5xl font-extrabold tracking-tight mb-4">
              How chunks are framed
            </h2>
            <p className="text-zinc-400 text-sm sm:text-base">
              Length-prefixed framing lets the receiver reassemble chunk messages from the TCP byte stream.
            </p>
          </div>

          <div className="max-w-5xl mx-auto">
            <ProtocolVisualizer />
          </div>
        </div>
      </section>

      {/* FINAL CALL TO ACTION */}
      <section className="py-24 border-t border-white/[0.06]">
        <div className="max-w-7xl mx-auto px-4 sm:px-6 lg:px-8">
          <div className="relative rounded-3xl bg-gradient-to-r from-agnos-card via-black to-agnos-card border border-white/[0.1] p-10 sm:p-16 text-center overflow-hidden">
            <div className="relative z-10 max-w-2xl mx-auto">
              <span className="agnos-badge mb-6">
                <span className="w-1.5 h-1.5 rounded-full bg-agnos-vermilion"></span>
                YOUR LOCAL NETWORK
              </span>
              <h2 className="text-3xl sm:text-5xl font-black tracking-tight text-white mb-6">
                Ready to send a file?
              </h2>
              <p className="text-sm sm:text-base text-zinc-400 mb-10 leading-relaxed">
                Open the console, pair this device if the host asks, and send to a person — or broadcast to the approved devices online now.
              </p>
              <div className="flex flex-col sm:flex-row items-center justify-center gap-4">
                <Link
                  to="/app/send"
                  className="w-full sm:w-auto inline-flex items-center justify-center gap-2 px-8 py-4 rounded-full text-sm font-semibold bg-agnos-vermilion text-white hover:bg-agnos-vermilion-hover shadow-xl shadow-agnos-vermilion/25 transition-all hover:scale-[1.02]"
                >
                  <Terminal className="w-4 h-4" />
                  Send a file
                </Link>
                <Link
                  to="/app/security"
                  className="w-full sm:w-auto inline-flex items-center justify-center gap-2 px-8 py-4 rounded-full text-sm font-medium text-zinc-300 hover:text-white bg-white/[0.05] hover:bg-white/[0.1] border border-white/[0.08] transition-colors"
                >
                  Security details
                </Link>
              </div>
            </div>
          </div>
        </div>
      </section>

      <Footer />
    </div>
  );
};
