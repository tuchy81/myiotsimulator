import { notifications } from '@mantine/notifications';

export function notifyError(e: unknown) {
  notifications.show({ color: 'red', title: '오류', message: e instanceof Error ? e.message : String(e) });
}

export function notifyOk(message: string) {
  notifications.show({ color: 'green', message });
}

export function isoToMs(s?: string | null) {
  return s ? new Date(s).getTime() : null;
}

export function fmtValue(v: unknown) {
  if (v === null || v === undefined) return '-';
  if (typeof v === 'number') return Number.isInteger(v) ? String(v) : v.toFixed(3);
  return String(v);
}
