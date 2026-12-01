import { invoke } from '@tauri-apps/api/core';
import { useCallback, useEffect, useLayoutEffect, useMemo, useRef, useState } from 'react';
import { ArrowDownToLine, Check, ClipboardCopy, Copy, LoaderCircle, Wrench } from 'lucide-react';
import { emptyGameLog, formatGameLogEntry, formatGameLogTime, isNearLogBottom, parseGameLogEntries, parseRecentGameLog, type GameLogLevel, type GameLogStream } from './diagnostics';
import { t } from './i18n';
import { launcherPhase, stateKey, type useLauncher } from './launcher';
import { PanelDialog } from './SettingsPanel';

type Launcher = ReturnType<typeof useLauncher>;
const MAX_VISIBLE_LOG_ENTRIES = 1200;

type StreamFilter = 'all' | Exclude<GameLogStream, 'unknown'>;
type LevelFilter = 'all' | 'warnings' | 'errors';

function matchesLevel(level: GameLogLevel, filter: LevelFilter): boolean {
  return filter === 'all' || (filter === 'warnings' && ['warn', 'error', 'fatal'].includes(level))
    || (filter === 'errors' && ['error', 'fatal'].includes(level));
}

async function copyToClipboard(text: string): Promise<void> {
  try {
    if (navigator.clipboard?.writeText) {
      await navigator.clipboard.writeText(text);
      return;
    }
  } catch {
    // Some Linux WebKitGTK versions deny the async clipboard API.
  }
  const input = document.createElement('textarea');
  const focused = document.activeElement;
  input.value = text;
  input.readOnly = true;
  input.style.position = 'fixed';
  input.style.opacity = '0';
  document.body.appendChild(input);
  input.focus();
  input.select();
  let copied = false;
  try {
    copied = document.execCommand('copy');
  } finally {
    input.remove();
    if (focused instanceof HTMLElement) focused.focus();
  }
  if (!copied) throw new Error(t.panel.copyFailed);
}

export function DiagnosticsPanel({ launcher, onClose }: { launcher: Launcher; onClose: () => void }) {
  const [log, setLog] = useState(emptyGameLog);
  const [loaded, setLoaded] = useState(false);
  const [logError, setLogError] = useState<string | null>(null);
  const [copyError, setCopyError] = useState<string | null>(null);
  const [repairError, setRepairError] = useState<string | null>(null);
  const [selected, setSelected] = useState('');
  const [streamFilter, setStreamFilter] = useState<StreamFilter>('all');
  const [levelFilter, setLevelFilter] = useState<LevelFilter>('all');
  const [following, setFollowing] = useState(true);
  const [copied, setCopied] = useState<string | null>(null);
  const scrollRef = useRef<HTMLDivElement>(null);
  const textRef = useRef<HTMLDivElement>(null);
  const copyTimer = useRef<number | null>(null);
  const { state, connected, pending, utilityPending } = launcher;
  const phase = launcherPhase(state.status);
  const busy = pending !== null || utilityPending !== null;
  const entries = useMemo(() => parseGameLogEntries(log.text), [log.text]);
  const filtered = useMemo(() => entries.filter(entry =>
    (streamFilter === 'all' || entry.stream === streamFilter) && matchesLevel(entry.level, levelFilter)),
  [entries, streamFilter, levelFilter]);
  const visible = useMemo(() => filtered.slice(-MAX_VISIBLE_LOG_ENTRIES), [filtered]);
  const visibleText = useMemo(() => visible.map(formatGameLogEntry).join('\n'), [visible]);
  const omittedCount = filtered.length - visible.length;
  const canRepair = connected && !busy && (phase === 'ready' || (phase === 'error'
    && !['connection_error', 'manifest_error'].includes(stateKey(state.status))));

  useEffect(() => {
    if (!launcher.runningInTauri || !connected) return;
    let active = true;
    let reading = false;
    const refresh = () => {
      if (reading) return;
      reading = true;
      void invoke<unknown>('get_recent_game_log')
        .then(value => {
          if (!active) return;
          const next = parseRecentGameLog(value);
          setLog(previous => previous.text === next.text && previous.truncated === next.truncated ? previous : next);
          setLogError(null);
        })
        .catch(error => {
          if (active) setLogError(String(error) || t.panel.logsError);
        })
        .finally(() => {
          reading = false;
          if (active) setLoaded(true);
        });
    };
    refresh();
    const timer = window.setInterval(refresh, 750);
    return () => {
      active = false;
      window.clearInterval(timer);
    };
  }, [launcher.runningInTauri, connected]);

  useEffect(() => {
    const updateSelected = () => {
      const selection = window.getSelection();
      const pre = textRef.current;
      setSelected(selection && pre && pre.contains(selection.anchorNode) && pre.contains(selection.focusNode)
        ? selection.toString() : '');
    };
    document.addEventListener('selectionchange', updateSelected);
    return () => document.removeEventListener('selectionchange', updateSelected);
  }, []);

  useEffect(() => () => {
    if (copyTimer.current !== null) window.clearTimeout(copyTimer.current);
  }, []);

  useLayoutEffect(() => {
    if (following && scrollRef.current) scrollRef.current.scrollTop = scrollRef.current.scrollHeight;
  }, [visible, following]);

  const toBottom = useCallback(() => {
    setFollowing(true);
    if (scrollRef.current) scrollRef.current.scrollTop = scrollRef.current.scrollHeight;
  }, []);

  const copy = async (text: string, target: string) => {
    setCopyError(null);
    try {
      await copyToClipboard(text);
      setCopied(target);
      if (copyTimer.current !== null) window.clearTimeout(copyTimer.current);
      copyTimer.current = window.setTimeout(() => setCopied(null), 2000);
    } catch {
      setCopied(null);
      setCopyError(t.panel.copyFailed);
    }
  };

  const repair = async () => {
    if (!canRepair) return;
    setRepairError(null);
    if (await launcher.runAction('repair_installation')) onClose();
    else setRepairError(launcher.notice || t.panel.repairFailed);
  };

  const live = ['running', 'launching', 'stopping'].includes(stateKey(state.status));

  return <PanelDialog title={t.panel.diagnostics} diagnostic busy={busy} onClose={onClose}
    footer={<div className="diagnostics-footer">
      <div className="diagnostics-repair">
        <button type="button" className="panel-button panel-button--quiet diagnostics-repair__button"
          onClick={() => void repair()} disabled={!canRepair}>
          <Wrench size={16} aria-hidden="true" />
          {pending === 'repair_installation' ? t.panel.repairing : t.panel.repair}
        </button>
        <small>{t.panel.repairHint}</small>
      </div>
      {repairError && <p className="panel-error" role="alert">{repairError}</p>}
    </div>}>
    <div className="diagnostics-layout">
      <div className="diagnostics-toolbar">
        <div className="diagnostics-heading">
          <span className={`diagnostics-indicator${live ? ' diagnostics-indicator--live' : ''}`} aria-hidden="true" />
          <div>
            <strong>{t.panel.logs}</strong>
            <small>{live ? t.panel.logsLive : t.panel.logsLast}</small>
          </div>
        </div>
        <div className="diagnostics-controls">
          <select className="diagnostics-filter" aria-label={t.panel.logStream} title={t.panel.logStream}
            value={streamFilter} onChange={event => setStreamFilter(event.target.value as StreamFilter)}>
            <option value="all">{t.panel.streamAll}</option>
            <option value="stdout">stdout</option>
            <option value="stderr">stderr</option>
          </select>
          <select className="diagnostics-filter" aria-label={t.panel.logLevel} title={t.panel.logLevel}
            value={levelFilter} onChange={event => setLevelFilter(event.target.value as LevelFilter)}>
            <option value="all">{t.panel.levelAll}</option>
            <option value="warnings">{t.panel.levelWarnings}</option>
            <option value="errors">{t.panel.levelErrors}</option>
          </select>
          <button type="button" className="panel-button diagnostics-tool" title={t.panel.copySelected}
            disabled={!selected} onClick={() => void copy(selected, 'selection')}>
            {copied === 'selection' ? <Check size={16} aria-hidden="true" /> : <Copy size={16} aria-hidden="true" />}
            <span>{copied === 'selection' ? t.panel.copied : t.panel.copySelected}</span>
          </button>
          <button type="button" className="panel-button diagnostics-tool" title={t.panel.copyLogs}
            disabled={!visibleText} onClick={() => void copy(visibleText, 'all')}>
            {copied === 'all' ? <Check size={16} aria-hidden="true" /> : <ClipboardCopy size={16} aria-hidden="true" />}
            <span>{copied === 'all' ? t.panel.copied : t.panel.copyLogs}</span>
          </button>
        </div>
      </div>
      <div className="diagnostics-console">
        <div className="diagnostics-console__scroll" ref={scrollRef} role="region" tabIndex={0}
          aria-label={t.panel.logs} onScroll={event => {
            const element = event.currentTarget;
            setFollowing(isNearLogBottom(element.scrollTop, element.clientHeight, element.scrollHeight));
          }}>
          {visible.length ? <div className="diagnostics-console__lines" ref={textRef} role="log" aria-live="off">
            {visible.map((entry, index) => <div key={`${index}-${entry.timestamp ?? ''}-${entry.stream}`} className={`diagnostics-line diagnostics-line--${entry.level}`}>
              <time className="diagnostics-line__time" dateTime={entry.timestamp === null ? undefined : new Date(entry.timestamp).toISOString()}>{formatGameLogTime(entry.timestamp)}</time>
              <span className={`diagnostics-line__stream diagnostics-line__stream--${entry.stream}`}>{entry.stream === 'stdout' ? 'OUT' : entry.stream === 'stderr' ? 'ERR' : '—'}</span>
              <span className="diagnostics-line__level">{entry.level === 'unknown' ? '—' : entry.level.toUpperCase()}</span>
              <span className="diagnostics-line__message">{entry.logger && <span className="diagnostics-line__logger">[{entry.logger}] </span>}{entry.message}</span>
            </div>)}
          </div> : <div className="diagnostics-console__empty">
            {!loaded ? <><LoaderCircle size={18} className="primary-icon--busy" aria-hidden="true" />{t.panel.logsLoading}</>
              : log.text ? t.panel.logsFilteredEmpty : t.panel.logsEmpty}
          </div>}
        </div>
        {!following && visible.length > 0 && <button type="button" className="diagnostics-to-bottom" onClick={toBottom}>
          <ArrowDownToLine size={17} aria-hidden="true" />{t.panel.scrollBottom}
        </button>}
      </div>
      <div className="diagnostics-meta" aria-live="polite">
        <span>{omittedCount > 0 ? `${t.panel.logsVisibleLimit}: ${omittedCount}` : log.truncated ? t.panel.logsTruncated : t.panel.logsHint}</span>
        <span>{following && visible.length > 0 && t.panel.logsFollow}</span>
      </div>
      {logError && <p className="panel-error diagnostics-error" role="alert">{logError}</p>}
      {copyError && <p className="panel-error diagnostics-error" role="alert">{copyError}</p>}
    </div>
  </PanelDialog>;
}
