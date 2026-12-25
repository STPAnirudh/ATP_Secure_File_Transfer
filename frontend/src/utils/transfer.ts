import { TransferRecipient } from '../types';

interface PartyFields {
  sender_device_id?: string;
  sender_name?: string;
  target_device_id?: string;
  target_name?: string;
  is_broadcast?: boolean;
  recipients?: TransferRecipient[];
  delivery_status?: string;
}

export function isBroadcastTransfer(item: PartyFields): boolean {
  if (typeof item.is_broadcast === 'boolean') return item.is_broadcast;
  return item.target_device_id === 'broadcast';
}

function withYou(name: string, deviceId: string | undefined, ownDeviceId: string): string {
  return deviceId && deviceId === ownDeviceId ? `${name} (You)` : name;
}

/** "From X" label, falling back gracefully for legacy records. */
export function senderLabel(item: PartyFields, ownDeviceId: string): string {
  const name = item.sender_name?.trim() || 'Unknown sender';
  return withYou(name, item.sender_device_id, ownDeviceId);
}

/** "To Y" label; broadcasts name the snapshot instead of a device. */
export function targetLabel(item: PartyFields, ownDeviceId: string): string {
  if (isBroadcastTransfer(item)) return 'Broadcast';
  const name = item.target_name?.trim() || 'Unknown recipient';
  return withYou(name, item.target_device_id, ownDeviceId);
}

export interface DeliverySummary {
  label: string;
  tone: 'delivered' | 'pending' | 'failed' | 'partial';
}

/**
 * Human delivery state for the caller. For the sender of a broadcast,
 * includes the delivered/total recipient count from the snapshot.
 */
export function deliverySummary(
  item: PartyFields,
  ownDeviceId: string
): DeliverySummary | null {
  const recipients = item.recipients ?? [];
  const isSender = !!item.sender_device_id && item.sender_device_id === ownDeviceId;

  if (isSender && recipients.length > 0) {
    const delivered = recipients.filter((r) => r.status === 'delivered').length;
    const failed = recipients.filter((r) => r.status === 'failed').length;
    if (delivered === recipients.length) {
      return {
        label: recipients.length > 1 ? `Delivered to all ${recipients.length}` : 'Delivered',
        tone: 'delivered',
      };
    }
    if (delivered > 0) {
      return { label: `Delivered to ${delivered} of ${recipients.length}`, tone: 'partial' };
    }
    if (failed === recipients.length) {
      return { label: 'Delivery failed', tone: 'failed' };
    }
    return {
      label:
        recipients.length > 1
          ? `Awaiting download (${recipients.length} recipients)`
          : 'Awaiting download',
      tone: 'pending',
    };
  }

  switch (item.delivery_status) {
    case 'delivered':
      return { label: 'Delivered', tone: 'delivered' };
    case 'pending':
      return { label: isSender ? 'Awaiting download' : 'Not downloaded yet', tone: 'pending' };
    case 'failed':
      return { label: 'Delivery failed', tone: 'failed' };
    case 'partial':
      return { label: 'Partially delivered', tone: 'partial' };
    default:
      return null;
  }
}

export function deliveryToneClasses(tone: DeliverySummary['tone']): string {
  switch (tone) {
    case 'delivered':
      return 'bg-emerald-500/10 text-emerald-400 border-emerald-500/20';
    case 'failed':
      return 'bg-rose-500/10 text-rose-400 border-rose-500/20';
    case 'partial':
      return 'bg-amber-500/10 text-amber-400 border-amber-500/20';
    case 'pending':
    default:
      return 'bg-zinc-500/10 text-zinc-400 border-zinc-500/20';
  }
}
