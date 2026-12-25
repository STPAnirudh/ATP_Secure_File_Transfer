import React, {
  createContext,
  useContext,
  useEffect,
  useState,
  ReactNode,
  useCallback,
  useRef,
} from 'react';
import { ConnectedDevice, PairingIdentity, PairingState } from '../types';
import {
  api,
  ApiError,
  getPairingToken,
  setPairingToken,
  clearPairingToken,
  setUnauthorizedHandler,
} from '../services/api';
import { sha256Hex } from '../utils/sha256';

type DeviceType = 'desktop' | 'mobile' | 'tablet';

interface DeviceContextType {
  deviceId: string;
  deviceName: string;
  deviceType: DeviceType;
  connectedDevices: ConnectedDevice[];
  renameDevice: (newName: string) => Promise<void>;
  refreshDevices: () => Promise<void>;
  // Pairing (Phase 2)
  pairingStatus: PairingState;
  isHostAdmin: boolean;
  hostDeviceName?: string;
  pairingError: string | null;
  /** Pending pairing requests awaiting host approval (host admin only). */
  pendingPairingCount: number;
  requestPairing: (name?: string) => Promise<void>;
  /**
   * Withdraws the pending request on the host.
   * 'cancelled'  — withdrawn on the host (or already gone there).
   * 'approved'   — host already approved; cancellation is no longer
   *                possible, state stays pending and pairing completes.
   * 'unreachable'— host could not be reached/confirmed; local state is
   *                still reset so this browser cannot claim the request.
   */
  cancelPairingRequest: () => Promise<'cancelled' | 'approved' | 'unreachable'>;
  refreshPairing: () => Promise<void>;
}

const DeviceContext = createContext<DeviceContextType | undefined>(undefined);

const REQUEST_SECRET_KEY = 'atp_pairing_request_secret';

function detectDeviceType(): DeviceType {
  const ua = navigator.userAgent.toLowerCase();
  if (/(tablet|ipad|playbook|silk)|(android(?!.*mobi))/i.test(ua)) {
    return 'tablet';
  }
  if (/Mobile|Android|iP(hone|od)|IEMobile|BlackBerry|Kindle|Silk-Accelerated/i.test(ua)) {
    return 'mobile';
  }
  return 'desktop';
}

function getDefaultDeviceName(type: DeviceType): string {
  const ua = navigator.userAgent;
  let os = 'Device';
  if (/iPhone/i.test(ua)) os = 'iPhone';
  else if (/iPad/i.test(ua)) os = 'iPad';
  else if (/Android/i.test(ua)) os = 'Android Phone';
  else if (/Windows/i.test(ua)) os = 'Windows PC';
  else if (/Macintosh|Mac OS X/i.test(ua)) os = 'MacBook';
  else if (/Linux/i.test(ua)) os = 'Linux Station';

  const randomSuffix = Math.floor(100 + Math.random() * 900);
  return `${os} #${randomSuffix}`;
}

// The Android app seeds its persistent native identity into the in-app
// console via query params, so the phone is ONE device with ONE name
// whether it connects to a PC host or opens its own hosted console —
// instead of a fresh localStorage identity per origin. Params are
// stripped from the URL after seeding (see effect below). A pairing
// token is NEVER seeded this way: tokens only come from the claim flow
// and live in localStorage.
function seededIdentityParam(key: string): string | null {
  try {
    const value = new URLSearchParams(window.location.search).get(key);
    return value && value.trim() ? value.trim() : null;
  } catch {
    return null;
  }
}

function generateRequestSecret(): string {
  const bytes = new Uint8Array(32);
  if (window.crypto?.getRandomValues) {
    window.crypto.getRandomValues(bytes);
  } else {
    for (let i = 0; i < bytes.length; i++) {
      bytes[i] = Math.floor(Math.random() * 256);
    }
  }
  return Array.from(bytes, (b) => b.toString(16).padStart(2, '0')).join('');
}

export const DeviceProvider: React.FC<{ children: ReactNode }> = ({ children }) => {
  const [deviceId, setDeviceId] = useState<string>(() => {
    const seeded = seededIdentityParam('atp_device_id');
    if (seeded) {
      localStorage.setItem('atp_device_id', seeded);
      return seeded;
    }
    let id = localStorage.getItem('atp_device_id');
    if (!id) {
      id = 'dev_' + Math.random().toString(36).substring(2, 9) + Date.now().toString(36).substring(4);
      localStorage.setItem('atp_device_id', id);
    }
    return id;
  });

  const [deviceType, setDeviceType] = useState<DeviceType>(() => detectDeviceType());

  const [deviceName, setDeviceNameState] = useState<string>(() => {
    const seeded = seededIdentityParam('atp_device_name');
    if (seeded) {
      localStorage.setItem('atp_device_name', seeded);
      return seeded;
    }
    const saved = localStorage.getItem('atp_device_name');
    if (saved && saved.trim()) return saved.trim();
    const generated = getDefaultDeviceName(detectDeviceType());
    localStorage.setItem('atp_device_name', generated);
    return generated;
  });

  const [connectedDevices, setConnectedDevices] = useState<ConnectedDevice[]>([]);
  const [pairingStatus, setPairingStatus] = useState<PairingState>('checking');
  const [isHostAdmin, setIsHostAdmin] = useState(false);
  const [hostDeviceName, setHostDeviceName] = useState<string | undefined>(undefined);
  const [pairingError, setPairingError] = useState<string | null>(null);
  const [pendingPairingCount, setPendingPairingCount] = useState(0);

  // Refs mirror state for interval/async callbacks that must not act on
  // stale closures (the Phase 1 rename race came from exactly that).
  const deviceIdRef = useRef(deviceId);
  const deviceNameRef = useRef(deviceName);
  const deviceTypeRef = useRef(deviceType);
  const pairingStatusRef = useRef(pairingStatus);
  useEffect(() => {
    deviceIdRef.current = deviceId;
    deviceNameRef.current = deviceName;
    deviceTypeRef.current = deviceType;
    pairingStatusRef.current = pairingStatus;
  }, [deviceId, deviceName, deviceType, pairingStatus]);
  const checkingRef = useRef(false);
  // Bumped when a pending request is cancelled so an in-flight status
  // poll cannot resurrect (or claim) the cancelled request.
  const pairingGenerationRef = useRef(0);
  const retryTimerRef = useRef<ReturnType<typeof setTimeout> | null>(null);

  const isPaired = pairingStatus === 'approved' || pairingStatus === 'host';

  // Remove seeded identity params from the address bar/history. Also
  // strip any token-looking param: tokens are never accepted via URL.
  useEffect(() => {
    try {
      const url = new URL(window.location.href);
      let changed = false;
      for (const key of ['atp_device_id', 'atp_device_name', 'atp_pairing_token']) {
        if (url.searchParams.has(key)) {
          url.searchParams.delete(key);
          changed = true;
        }
      }
      if (changed) {
        window.history.replaceState(null, '', url.toString());
      }
    } catch {
      // Ignore URL cleanup failures
    }
  }, []);

  const adoptIdentity = useCallback((identity: PairingIdentity) => {
    // The server is authoritative for who we are: on loopback this is
    // the host identity (adopt its id/name so "you" labelling and the
    // recipient picker line up); for a guest it is the paired device.
    setDeviceId(identity.device_id);
    localStorage.setItem('atp_device_id', identity.device_id);
    if (identity.device_name?.trim()) {
      setDeviceNameState(identity.device_name.trim());
      localStorage.setItem('atp_device_name', identity.device_name.trim());
    }
    if (
      identity.device_type === 'desktop' ||
      identity.device_type === 'mobile' ||
      identity.device_type === 'tablet'
    ) {
      setDeviceType(identity.device_type);
    }
    setIsHostAdmin(identity.is_host_admin);
    if (identity.is_host && identity.device_name) {
      setHostDeviceName(identity.device_name);
    }
    setPairingStatus(identity.is_host && identity.is_host_admin ? 'host' : 'approved');
  }, []);

  const getStoredSecret = useCallback((): string | null => {
    try {
      return localStorage.getItem(REQUEST_SECRET_KEY);
    } catch {
      return null;
    }
  }, []);

  const ensureRequestSecret = useCallback((): string => {
    const existing = getStoredSecret();
    if (existing) return existing;
    const secret = generateRequestSecret();
    try {
      localStorage.setItem(REQUEST_SECRET_KEY, secret);
    } catch {
      // Ignore storage failures; the secret still works for this page.
    }
    return secret;
  }, [getStoredSecret]);

  const clearRequestSecret = useCallback(() => {
    try {
      localStorage.removeItem(REQUEST_SECRET_KEY);
    } catch {
      // Ignore
    }
  }, []);

  // Exchange the request secret for the pairing token after approval.
  const claimToken = useCallback(
    async (secret: string): Promise<boolean> => {
      try {
        const result = await api.claimPairing({
          device_id: deviceIdRef.current,
          request_secret: secret,
        });
        setPairingToken(result.token);
        clearRequestSecret();
        const identity = await api.pairingMe();
        adoptIdentity(identity);
        setPairingError(null);
        return true;
      } catch (err) {
        if (err instanceof ApiError && err.status === 409) {
          // Already claimed, but we hold no token (e.g. storage was
          // cleared). Per contract the host must revoke, then we re-pair.
          clearRequestSecret();
          setPairingStatus('unpaired');
          setPairingError(
            'This device was already paired, but its access token is missing on this browser. Ask the host to revoke this device, then request access again.'
          );
        } else if (err instanceof ApiError) {
          setPairingError(err.message);
        } else {
          setPairingError('Could not finish pairing. Check your connection and try again.');
        }
        return false;
      }
    },
    [adoptIdentity, clearRequestSecret]
  );

  // If a pairing request was already in flight (previous visit), resume
  // from the stored secret instead of showing the request form again.
  const resumeFromStoredSecret = useCallback(async (): Promise<boolean> => {
    const secret = getStoredSecret();
    if (!secret) return false;
    try {
      const { status } = await api.pairingStatus({
        device_id: deviceIdRef.current,
        request_secret: secret,
      });
      if (status === 'pending') {
        setPairingStatus('pending');
        return true;
      }
      if (status === 'approved_unclaimed' || status === 'approved') {
        await claimToken(secret);
        return true;
      }
      if (status === 'denied') {
        setPairingStatus('denied');
        return true;
      }
      if (status === 'revoked') {
        setPairingStatus('revoked');
        return true;
      }
      if (status === 'cancelled') {
        clearRequestSecret();
        setPairingStatus('unpaired');
        return true;
      }
      return false;
    } catch (err) {
      if (err instanceof ApiError && (err.status === 403 || err.status === 404)) {
        // Secret no longer matches any request (host reset, re-requested
        // elsewhere, ...). Start clean.
        clearRequestSecret();
        return false;
      }
      // Transient failure: report as unreachable and let the caller retry.
      throw err;
    }
  }, [getStoredSecret, claimToken, clearRequestSecret]);

  const checkPairing = useCallback(async () => {
    if (checkingRef.current) return;
    checkingRef.current = true;
    try {
      const identity = await api.pairingMe();
      adoptIdentity(identity);
      setPairingError(null);
    } catch (err) {
      if (err instanceof ApiError && err.status === 401) {
        const hadToken = !!getPairingToken();
        if (hadToken) clearPairingToken();
        setIsHostAdmin(false);
        setConnectedDevices([]);
        const reported = err.pairingStatus;
        if (reported === 'denied') {
          setPairingStatus('denied');
        } else if (reported === 'revoked') {
          setPairingStatus('revoked');
        } else if (hadToken) {
          // We held a token and the host no longer accepts it.
          setPairingStatus('revoked');
        } else {
          try {
            const resumed = await resumeFromStoredSecret();
            if (!resumed) setPairingStatus('unpaired');
          } catch {
            // Status check unreachable mid-resume; retry the whole check.
            setPairingStatus('checking');
            setPairingError('Cannot reach the host right now. Retrying…');
            if (retryTimerRef.current) clearTimeout(retryTimerRef.current);
            retryTimerRef.current = setTimeout(() => {
              void checkPairingRef.current();
            }, 5000);
          }
        }
        setPairingError(null);
      } else {
        // Server unreachable. If we were already paired, keep the state
        // (heartbeat retries will recover); otherwise stay in checking
        // and retry rather than claiming the device is unpaired.
        const current = pairingStatusRef.current;
        if (current !== 'approved' && current !== 'host') {
          setPairingStatus('checking');
          setPairingError('Cannot reach the host right now. Retrying…');
          if (retryTimerRef.current) clearTimeout(retryTimerRef.current);
          retryTimerRef.current = setTimeout(() => {
            void checkPairingRef.current();
          }, 5000);
        }
      }
    } finally {
      checkingRef.current = false;
    }
  }, [adoptIdentity, resumeFromStoredSecret]);

  const checkPairingRef = useRef(checkPairing);
  useEffect(() => {
    checkPairingRef.current = checkPairing;
  }, [checkPairing]);

  const refreshPairing = useCallback(async () => {
    await checkPairingRef.current();
  }, []);

  // Initial pairing check.
  useEffect(() => {
    void checkPairingRef.current();
    return () => {
      if (retryTimerRef.current) clearTimeout(retryTimerRef.current);
    };
  }, []);

  // A 401 mid-session (host revoked/denied this device) ends the
  // session immediately: drop the token and stop presence polling
  // (the presence effect keys off pairingStatus).
  useEffect(() => {
    setUnauthorizedHandler((error) => {
      const current = pairingStatusRef.current;
      if (current === 'approved') {
        clearPairingToken();
        setIsHostAdmin(false);
        setConnectedDevices([]);
        setPendingPairingCount(0);
        setPairingError(null);
        setPairingStatus(error.pairingStatus === 'denied' ? 'denied' : 'revoked');
      } else if (current === 'host') {
        // Loopback host identity should never 401; re-check who we are.
        void checkPairingRef.current();
      }
    });
    return () => setUnauthorizedHandler(null);
  }, []);

  // Host name for the pairing gate (public health endpoint).
  useEffect(() => {
    if (isPaired) return;
    let cancelled = false;
    api
      .getHealth()
      .then((health) => {
        if (!cancelled && health.device_name) setHostDeviceName(health.device_name);
      })
      .catch(() => {});
    return () => {
      cancelled = true;
    };
  }, [isPaired, pairingStatus]);

  const requestPairing = useCallback(
    async (name?: string) => {
      const cleanName = (name ?? deviceNameRef.current).trim() || deviceNameRef.current;
      setDeviceNameState(cleanName);
      localStorage.setItem('atp_device_name', cleanName);
      setPairingError(null);
      const secret = ensureRequestSecret();
      try {
        const result = await api.requestPairing({
          device_id: deviceIdRef.current,
          device_name: cleanName,
          device_type: deviceTypeRef.current,
          request_secret_hash: sha256Hex(secret),
        });
        if (result.status === 'pending') {
          setPairingStatus('pending');
        } else if (result.status === 'approved_unclaimed' || result.status === 'approved') {
          await claimToken(secret);
        } else if (result.status === 'denied') {
          setPairingStatus('denied');
        } else if (result.status === 'revoked') {
          setPairingStatus('revoked');
        } else if (result.status === 'cancelled') {
          clearRequestSecret();
          setPairingStatus('unpaired');
        } else {
          setPairingStatus('pending');
        }
      } catch (err) {
        setPairingError(
          err instanceof ApiError
            ? err.message
            : 'Could not send the pairing request. Check your connection and try again.'
        );
      }
    },
    [ensureRequestSecret, claimToken, clearRequestSecret]
  );

  const cancelPairingRequest = useCallback(
    async (): Promise<'cancelled' | 'approved' | 'unreachable'> => {
      // Withdraw the request on the host first (POST /api/pairing/cancel,
      // authenticated by the request secret). Except when the host has
      // already approved (409), reset locally either way: forgetting the
      // secret means this browser can no longer claim the request even
      // if the host never heard the cancellation.
      const secret = getStoredSecret();
      if (!secret) {
        pairingGenerationRef.current += 1;
        setPairingError(null);
        setPairingStatus('unpaired');
        return 'cancelled';
      }
      try {
        await api.cancelPairing({
          device_id: deviceIdRef.current,
          request_secret: secret,
        });
      } catch (err) {
        if (err instanceof ApiError && err.status === 409) {
          // Already approved: do not reset — the pending poll will claim
          // the token. Revoking is the host's action from here.
          return 'approved';
        }
        pairingGenerationRef.current += 1;
        clearRequestSecret();
        setPairingError(null);
        setPairingStatus('unpaired');
        // 404: the request is already gone on the host (e.g. cancelled
        // or reset), which is the outcome the user asked for.
        return err instanceof ApiError && err.status === 404
          ? 'cancelled'
          : 'unreachable';
      }
      pairingGenerationRef.current += 1;
      clearRequestSecret();
      setPairingError(null);
      setPairingStatus('unpaired');
      return 'cancelled';
    },
    [getStoredSecret, clearRequestSecret]
  );

  // Poll for the host's decision while a request is pending.
  useEffect(() => {
    if (pairingStatus !== 'pending') return;
    let cancelled = false;

    const generation = pairingGenerationRef.current;
    const poll = async () => {
      const secret = getStoredSecret();
      if (!secret) {
        if (!cancelled) setPairingStatus('unpaired');
        return;
      }
      try {
        const { status } = await api.pairingStatus({
          device_id: deviceIdRef.current,
          request_secret: secret,
        });
        if (cancelled || generation !== pairingGenerationRef.current) return;
        if (status === 'approved_unclaimed' || status === 'approved') {
          await claimToken(secret);
        } else if (status === 'denied') {
          setPairingStatus('denied');
        } else if (status === 'revoked') {
          setPairingStatus('revoked');
        } else if (status === 'cancelled') {
          clearRequestSecret();
          setPairingStatus('unpaired');
        }
        // 'pending' (or anything unexpected): keep waiting.
      } catch (err) {
        if (cancelled) return;
        if (err instanceof ApiError && (err.status === 403 || err.status === 404)) {
          clearRequestSecret();
          setPairingError('This pairing request is no longer valid. Please request access again.');
          setPairingStatus('unpaired');
        }
        // Transient network errors: keep polling.
      }
    };

    const interval = setInterval(poll, 3000);
    return () => {
      cancelled = true;
      clearInterval(interval);
    };
  }, [pairingStatus, getStoredSecret, claimToken, clearRequestSecret]);

  // nameOverride lets renameDevice heartbeat with the NEW name immediately;
  // reading deviceName from state there would send the stale pre-rename
  // value and overwrite the rename on the server.
  const sendPresenceHeartbeat = useCallback(async (nameOverride?: string) => {
    try {
      await api.sendHeartbeat({
        device_name: nameOverride ?? deviceNameRef.current,
        device_type: deviceTypeRef.current,
      });
    } catch {
      // Ignore heartbeat network drops; a 401 is handled globally.
    }
  }, []);

  const refreshDevices = useCallback(async () => {
    const current = pairingStatusRef.current;
    if (current !== 'approved' && current !== 'host') return;
    try {
      const list = await api.getDevices();
      setConnectedDevices(list);
    } catch {
      // Ignore; a 401 is handled globally.
    }
  }, []);

  // Heartbeat & device list polling — only once paired (or host).
  // Unpaired/pending devices must not appear in presence.
  useEffect(() => {
    if (!isPaired) return;
    void sendPresenceHeartbeat();
    void refreshDevices();

    const heartbeatInterval = setInterval(() => {
      void sendPresenceHeartbeat();
    }, 20000);

    const refreshInterval = setInterval(() => {
      void refreshDevices();
    }, 10000);

    return () => {
      clearInterval(heartbeatInterval);
      clearInterval(refreshInterval);
    };
  }, [isPaired, sendPresenceHeartbeat, refreshDevices]);

  // Pending-request count for the host banner/badge.
  useEffect(() => {
    if (!isHostAdmin || !isPaired) return;
    let cancelled = false;
    const load = async () => {
      try {
        const devices = await api.listPairingDevices();
        if (!cancelled) {
          setPendingPairingCount(devices.filter((d) => d.status === 'pending').length);
        }
      } catch {
        // Keep the last known count on transient failures.
      }
    };
    void load();
    const interval = setInterval(load, 8000);
    return () => {
      cancelled = true;
      clearInterval(interval);
    };
  }, [isHostAdmin, isPaired]);

  const renameDevice = async (newName: string) => {
    const clean = newName.trim();
    if (!clean) return;

    setDeviceNameState(clean);
    localStorage.setItem('atp_device_name', clean);

    // Only our own device can be renamed, and only once paired; before
    // pairing the name is simply what the request will carry.
    const current = pairingStatusRef.current;
    if (current !== 'approved' && current !== 'host') return;

    try {
      await api.renameDevice({ new_name: clean });
      await sendPresenceHeartbeat(clean);
      await refreshDevices();
    } catch (err) {
      console.error('Failed to sync device rename:', err);
    }
  };

  return (
    <DeviceContext.Provider
      value={{
        deviceId,
        deviceName,
        deviceType,
        connectedDevices,
        renameDevice,
        refreshDevices,
        pairingStatus,
        isHostAdmin,
        hostDeviceName,
        pairingError,
        pendingPairingCount: isHostAdmin && isPaired ? pendingPairingCount : 0,
        requestPairing,
        cancelPairingRequest,
        refreshPairing,
      }}
    >
      {children}
    </DeviceContext.Provider>
  );
};

export const useDevice = (): DeviceContextType => {
  const context = useContext(DeviceContext);
  if (!context) {
    throw new Error('useDevice must be used within a DeviceProvider');
  }
  return context;
};
