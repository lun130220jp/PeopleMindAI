import dayjs from 'dayjs';

export function formatDateTime(v: string | null | undefined): string {
  return v ? dayjs(v).format('YYYY-MM-DD HH:mm') : '—';
}

export function formatPercent(ratio: number | null | undefined): string {
  return ratio === null || ratio === undefined ? 'N/A' : `${(ratio * 100).toFixed(2)}%`;
}

const STATUS_COLORS: Record<string, string> = {
  READY: 'green',
  SUCCEEDED: 'green',
  APPROVED: 'green',
  PUBLISHED: 'green',
  DELIVERED: 'green',
  PENDING: 'gold',
  PENDING_APPROVAL: 'gold',
  WAITING_APPROVAL: 'gold',
  WAITING_USER_CONFIRMATION: 'gold',
  QUEUED: 'blue',
  RUNNING: 'blue',
  RESUMING: 'blue',
  PROCESSING: 'blue',
  GENERATING: 'blue',
  VALIDATING: 'blue',
  UPLOADED: 'blue',
  IN_FLIGHT: 'blue',
  FAILED: 'red',
  REJECTED: 'red',
  DEAD_LETTER: 'red',
  OCR_REQUIRED: 'orange',
  EXPIRED: 'default',
  CANCELLED: 'default',
  DRAFT: 'default',
  SUPERSEDED: 'default',
};

export function statusColor(status: string): string {
  return STATUS_COLORS[status] ?? 'default';
}
