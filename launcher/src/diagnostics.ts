export type RecentGameLog = { text: string; truncated: boolean };

export const emptyGameLog: RecentGameLog = { text: '', truncated: false };

export function parseRecentGameLog(value: unknown): RecentGameLog {
  if (!value || typeof value !== 'object') throw new Error('Некорректный ответ журнала игры.');
  const log = value as Record<string, unknown>;
  if (typeof log.text !== 'string' || typeof log.truncated !== 'boolean') {
    throw new Error('Некорректный ответ журнала игры.');
  }
  return { text: log.text, truncated: log.truncated };
}

export function isNearLogBottom(scrollTop: number, clientHeight: number, scrollHeight: number): boolean {
  return scrollHeight - scrollTop - clientHeight <= 32;
}
