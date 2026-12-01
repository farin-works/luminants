export type RecentGameLog = { text: string; truncated: boolean };

export type GameLogStream = 'stdout' | 'stderr' | 'unknown';
export type GameLogLevel = 'trace' | 'debug' | 'info' | 'warn' | 'error' | 'fatal' | 'unknown';
export type GameLogEntry = {
  stream: GameLogStream;
  level: GameLogLevel;
  timestamp: number | null;
  message: string;
  logger?: string;
};

type SourceLine = { stream: GameLogStream; timestamp: number | null; message: string };

function usableTimestamp(value: number): boolean {
  return Number.isSafeInteger(value) && value > 0 && Number.isFinite(new Date(value).getTime());
}

function sourceLine(line: string): SourceLine {
  const source = /^(stdout|stderr): (?:\[at=(\d{12,16})\] )?(.*)$/.exec(line);
  if (!source) return { stream: 'unknown', timestamp: null, message: line };
  const timestamp = source[2] ? Number(source[2]) : null;
  return {
    stream: source[1] as GameLogStream,
    timestamp: timestamp !== null && usableTimestamp(timestamp) ? timestamp : null,
    message: source[3],
  };
}

function normalizeLevel(level: string | undefined): GameLogLevel {
  switch (level?.toLowerCase()) {
    case 'trace': case 'debug': case 'info': case 'warn': case 'error': case 'fatal': return level.toLowerCase() as GameLogLevel;
    case 'warning': return 'warn';
    default: return 'unknown';
  }
}

function levelFromText(line: string): GameLogLevel {
  if (/^\s*(?:Exception in thread|Caused by:|[\w.]+(?:Exception|Error):)/.test(line)) return 'error';
  // Authlib-injector uses [INFO]; vanilla/Fabric often use [Server thread/WARN].
  const match = /(?:^|[\s[/])(?:TRACE|DEBUG|INFO|WARN(?:ING)?|ERROR|FATAL)(?=[\s\]/:])/i.exec(line.slice(0, 180));
  return normalizeLevel(match?.[0].trim().replace(/^[/\[]/, ''));
}

function log4jAttribute(header: string, name: string): string | undefined {
  return new RegExp(`\\b${name}="([^"]*)"`).exec(header)?.[1];
}

function log4jMessage(xml: string): string {
  // Read CDATA as plain text. Never pass game-generated XML to the DOM parser
  // or dangerouslySetInnerHTML, including malformed/unfinished events.
  const sections = Array.from(xml.matchAll(/<!\[CDATA\[([\s\S]*?)\]\]>/g), match => match[1]);
  if (sections.length) return sections.join('\n').trimEnd();
  return xml.replace(/<\/?log4j:[^>]*>/g, '')
    .replace(/&lt;/g, '<').replace(/&gt;/g, '>').replace(/&amp;/g, '&')
    .replace(/&quot;/g, '"').replace(/&apos;/g, "'").trim();
}

/** Collapses one multiline Log4j XML Event into one readable diagnostic entry. */
export function parseGameLogEntries(text: string): GameLogEntry[] {
  const entries: GameLogEntry[] = [];
  let event: { stream: GameLogStream; timestamp: number | null; level: GameLogLevel; logger?: string; lines: string[] } | null = null;
  const completeEvent = () => {
    if (!event) return;
    const message = log4jMessage(event.lines.join('\n'));
    if (message) entries.push({ stream: event.stream, timestamp: event.timestamp, level: event.level, message, ...(event.logger ? { logger: event.logger } : {}) });
    event = null;
  };

  for (const line of text.split('\n')) {
    if (!line) continue;
    const record = sourceLine(line.replace(/\r$/, ''));
    const opening = /^\s*<log4j:Event\b/.test(record.message);
    if (event && (opening || record.stream !== event.stream)) completeEvent();
    if (opening) {
      const reportedTimestamp = log4jAttribute(record.message, 'timestamp');
      const reportedMs = reportedTimestamp ? Number(reportedTimestamp) : NaN;
      event = {
        stream: record.stream,
        timestamp: usableTimestamp(reportedMs) ? reportedMs : record.timestamp,
        level: normalizeLevel(log4jAttribute(record.message, 'level')),
        logger: log4jAttribute(record.message, 'logger'),
        lines: [],
      };
      const headerEnd = record.message.indexOf('>');
      if (headerEnd !== -1 && record.message.slice(headerEnd + 1).trim()) {
        event.lines.push(record.message.slice(headerEnd + 1));
      }
    } else if (event) {
      // All XML lines carry their own source in the on-disk log; keep it on
      // the grouped event, but omit repeated source labels in the viewer.
      if (!/^\s*<\/log4j:Event>/.test(record.message)) event.lines.push(record.message);
    } else {
      if (record.message.trim()) entries.push({
        ...record,
        level: levelFromText(record.message),
      });
    }
    if (event && /<\/log4j:Event>/.test(record.message)) completeEvent();
  }
  completeEvent(); // retain output from a partially flushed XML event
  return entries;
}

export function formatGameLogTime(timestamp: number | null): string {
  return timestamp === null ? '--:--:--' : new Date(timestamp).toLocaleTimeString('ru-RU', {
    hour: '2-digit', minute: '2-digit', second: '2-digit', hourCycle: 'h23', fractionalSecondDigits: 3,
  });
}

export function formatGameLogEntry(entry: GameLogEntry): string {
  return `${formatGameLogTime(entry.timestamp)} ${entry.stream === 'stdout' ? 'OUT' : entry.stream === 'stderr' ? 'ERR' : '---'} ${entry.level.toUpperCase()} ${entry.logger ? `[${entry.logger}] ` : ''}${entry.message}`;
}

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
