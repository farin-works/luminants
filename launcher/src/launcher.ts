import { invoke, isTauri } from '@tauri-apps/api/core';
import { listen, type UnlistenFn } from '@tauri-apps/api/event';
import { useCallback, useEffect, useRef, useState } from 'react';

export type LauncherSettings = Record<string, unknown> & {
  installationDir?: string;
  installDir?: string;
  javaPath?: string | null;
  memoryMb?: number;
  maxMemoryMb?: number;
  minMemoryMb?: number;
  width?: number;
  height?: number;
  closeOnLaunch?: boolean;
  fullscreen?: boolean;
  jvmArgs?: string[];
};

export type LauncherAccount = Record<string, unknown> & {
  username?: string;
  name?: string;
  gamertag?: string;
  displayName?: string;
  email?: string;
  uuid?: string;
  xuid?: string;
};

export type DownloadProgress = Record<string, unknown> & {
  stage?: string;
  message?: string;
  percent?: number;
  percentage?: number;
  downloadedBytes?: number;
  totalBytes?: number;
  bytesDownloaded?: number;
  bytesTotal?: number;
  completedFiles?: number;
  totalFiles?: number;
  filesDone?: number;
  filesTotal?: number;
  speedBytesPerSecond?: number;
  speedBps?: number;
  etaSeconds?: number;
};

export type InstalledMod = Record<string, unknown> & {
  name?: string;
  id?: string;
  version?: string;
  installed?: boolean;
};

export type LauncherState = {
  status: string;
  progress: DownloadProgress | null;
  resumeOperation?: 'INSTALLING' | 'REPAIRING' | null;
  settings: LauncherSettings | null;
  account: LauncherAccount | null;
  accountWarning: string | null;
  error: string | null;
  installedMods: Array<string | InstalledMod>;
};

type RecordLike = Record<string, unknown>;
type ActionName =
  | 'initialize_launcher'
  | 'start_installation'
  | 'repair_installation'
  | 'pause_download'
  | 'launch_minecraft'
  | 'login_microsoft'
  | 'logout_microsoft';

const object = (value: unknown): RecordLike | null =>
  value !== null && typeof value === 'object' && !Array.isArray(value) ? value as RecordLike : null;

const take = (record: RecordLike | null, ...keys: string[]): unknown => {
  for (const key of keys) if (record && record[key] !== undefined) return record[key];
  return undefined;
};

const optionalRecord = (value: unknown): RecordLike | null => object(value);

const previewState: LauncherState = {
  status: 'PREVIEW',
  progress: null,
  settings: null,
  account: null,
  accountWarning: null,
  error: null,
  installedMods: [],
};

export const runningInTauri = isTauri();

export function normalizeState(value: unknown, previous: LauncherState = previewState): LauncherState {
  const raw = object(value);
  if (!raw) return previous;
  const inner = object(raw.state);
  const source = inner && take(raw, 'status') === undefined ? inner : raw;
  const status = take(source, 'status');
  const progress = take(source, 'progress');
  const resumeOperation = take(source, 'resumeOperation', 'resume_operation');
  const settings = take(source, 'settings');
  const account = take(source, 'account');
  const accountWarning = take(source, 'accountWarning', 'account_warning');
  const error = take(source, 'error');
  const installedMods = take(source, 'installedMods', 'installed_mods');
  return {
    status: typeof status === 'string' ? status : previous.status,
    progress: progress === undefined ? previous.progress : optionalRecord(progress),
    resumeOperation: resumeOperation === undefined ? previous.resumeOperation
      : resumeOperation === 'REPAIRING' || resumeOperation === 'INSTALLING' ? resumeOperation : null,
    settings: settings === undefined ? previous.settings : optionalRecord(settings),
    account: account === undefined ? previous.account : optionalRecord(account),
    accountWarning: accountWarning === undefined ? previous.accountWarning : accountWarning === null ? null : String(accountWarning),
    error: error === undefined ? previous.error : error === null ? null : String(error),
    installedMods: Array.isArray(installedMods)
      ? installedMods.filter((mod): mod is string | InstalledMod => typeof mod === 'string' || object(mod) !== null) as Array<string | InstalledMod>
      : previous.installedMods,
  };
}

export const stateKey = (status: string) => status.trim().replace(/([a-z])([A-Z])/g, '$1_$2').replace(/[\s-]+/g, '_').toLowerCase();

// Explicit statuses matter: INSTALL_REQUIRED and AUTH_REQUIRED describe an
// available next action, never a running task. Keep unknown statuses inert.
export type LauncherPhase = 'preview' | 'initializing' | 'installRequired' | 'authRequired' | 'busy' | 'paused' | 'ready' | 'running' | 'error' | 'unknown';
const statusPhaseMap: Record<string, LauncherPhase> = {
  preview: 'preview', uninitialized: 'initializing', initializing: 'initializing',
  fetching_manifest: 'initializing', checking_installation: 'initializing', checking_files: 'initializing',
  checking: 'initializing', loading: 'initializing',
  install_required: 'installRequired', not_installed: 'installRequired',
  uninstalled: 'installRequired', missing: 'installRequired',
  cancelled: 'installRequired', canceled: 'installRequired',
  auth_required: 'authRequired', login_required: 'authRequired',
  unauthenticated: 'authRequired',
  preparing: 'busy', resolving: 'busy', downloading: 'busy', installing: 'busy', migrating: 'busy',
  verifying: 'busy', extracting: 'busy', repairing: 'busy', updating: 'busy',
  launching: 'busy', cancelling: 'busy', canceling: 'busy', pausing: 'busy',
  paused: 'paused',
  ready: 'ready', installed: 'ready', updated: 'ready',
  running: 'running', playing: 'running', launched: 'running',
  manifest_error: 'error', connection_error: 'error', install_error: 'error',
  download_error: 'error', launch_error: 'error', auth_error: 'error',
  error: 'error', failed: 'error',
};

export const launcherPhase = (status: string): LauncherPhase => {
  const key = stateKey(status);
  if (key in statusPhaseMap) return statusPhaseMap[key];
  return key.endsWith('_error') || key.endsWith('_failed') ? 'error' : 'unknown';
};

export const isBusyState = (status: string) => launcherPhase(status) === 'busy' || launcherPhase(status) === 'initializing';
export const isReadyState = (status: string) => ['ready', 'running'].includes(launcherPhase(status));
export const isErrorState = (status: string) => launcherPhase(status) === 'error';

export const formatBytes = (value: number | null | undefined): string => {
  if (value == null || !Number.isFinite(value) || value < 0) return '—';
  if (value < 1024) return `${Math.round(value)} Б`;
  const i = Math.min(4, Math.floor(Math.log(value) / Math.log(1024)));
  return `${(value / 1024 ** i).toLocaleString('ru-RU', { maximumFractionDigits: i >= 3 ? 2 : 1 })} ${['Б', 'КБ', 'МБ', 'ГБ', 'ТБ'][i]}`;
};

export const numberField = (record: RecordLike | null | undefined, ...keys: string[]): number | null => {
  const value = take(record ?? null, ...keys);
  return typeof value === 'number' && Number.isFinite(value) ? value : null;
};

// The Rust IPC `Progress.percent` field is *already* in 0..100 units. Treat
// 0.5 as half a percent, never 50% (which could cause a false completion UI).
export const progressPercent = (reported: number | null, downloaded: number | null, total: number | null): number | null => {
  if (reported !== null) return Math.max(0, Math.min(100, reported));
  return total !== null && total > 0 && downloaded !== null
    ? Math.max(0, Math.min(100, downloaded / total * 100)) : null;
};

export const textField = (record: RecordLike | null | undefined, ...keys: string[]): string | null => {
  const value = take(record ?? null, ...keys);
  return typeof value === 'string' && value.trim() ? value : null;
};

const errorText = (error: unknown): string => {
  if (typeof error === 'string') return error;
  if (error instanceof Error) return error.message;
  return 'Не удалось выполнить операцию. Проверьте соединение и повторите попытку.';
};

export function useLauncher() {
  const [state, setState] = useState<LauncherState>(previewState);
  const [initializing, setInitializing] = useState(runningInTauri);
  const [connected, setConnected] = useState(false);
  const [verifiedBackground, setVerifiedBackground] = useState<string | null>(null);
  const [pending, setPending] = useState<string | null>(null);
  const [notice, setNotice] = useState<string | null>(null);
  const stateRef = useRef(state);
  const pendingRef = useRef(false);
  const backgroundRequestRef = useRef(0);

  const applyState = useCallback((payload: unknown) => {
    const next = normalizeState(payload, stateRef.current);
    stateRef.current = next;
    if (launcherPhase(next.status) === 'error') {
      backgroundRequestRef.current += 1;
      setVerifiedBackground(null);
    }
    setState(next);
  }, []);

  const refreshVerifiedBackground = useCallback(async (active: () => boolean) => {
    const request = ++backgroundRequestRef.current;
    try {
      const uri = await invoke<string | null>('get_verified_background');
      if (typeof uri !== 'string' || !/^data:image\/(?:webp|png|jpeg);base64,[A-Za-z0-9+/=]+$/.test(uri)) return;
      const image = new Image();
      image.onload = () => {
        if (active() && request === backgroundRequestRef.current && launcherPhase(stateRef.current.status) !== 'error') {
          setVerifiedBackground(uri);
        }
      };
      image.src = uri;
    } catch {
      // Never display an unverified image on initialization failure.
    }
  }, []);

  useEffect(() => {
    if (!runningInTauri) return;
    let active = true;
    let subscriptions: UnlistenFn[] = [];

    const subscribe = async () => {
      try {
        const unsubs = await Promise.all([
          listen<unknown>('launcher-state', event => { if (active) applyState(event.payload); }),
          listen<unknown>('download-progress', event => {
            if (!active) return;
            const update = object(event.payload);
            if (update) applyState({ progress: object(update.progress) ?? update });
          }),
        ]);
        subscriptions = unsubs;
        if (!active) { subscriptions.forEach(stop => stop()); return; }
        const initialized = await invoke<unknown>('initialize_launcher');
        if (active) applyState(initialized);
        const current = await invoke<unknown>('get_launcher_state');
        if (active) applyState(current);
        if (active) setConnected(true);
        // A remote background is accepted only after the backend verifies its
        // manifest and bytes; it is never fetched directly from the webview.
        await refreshVerifiedBackground(() => active);
      } catch (error) {
        if (active) {
          const errorMessage = errorText(error);
          applyState({ status: 'CONNECTION_ERROR', error: errorMessage });
          setNotice(`Не удалось подключить лаунчер: ${errorMessage}`);
        }
      } finally {
        if (active) setInitializing(false);
      }
    };
    void subscribe();
    return () => { active = false; subscriptions.forEach(stop => stop()); };
  }, [applyState, refreshVerifiedBackground]);

  // A paused installation can outlive the process. Recheck the backend's
  // on-disk checkpoint while idle and on focus: if the player deletes the
  // cached/game files, the button must return to INSTALL instead of offering
  // an invalid resume. Rust performs the actual filesystem verification.
  useEffect(() => {
    if (!runningInTauri || !connected || launcherPhase(state.status) !== 'paused') return;
    let active = true;
    const refresh = () => {
      if (pendingRef.current) return;
      void invoke<unknown>('get_launcher_state')
        .then(payload => {
          if (active && !pendingRef.current && launcherPhase(stateRef.current.status) === 'paused') {
            applyState(payload);
          }
        })
        .catch(() => { /* Preserve the pause state during temporary IPC failures. */ });
    };
    const timer = window.setInterval(refresh, 4000);
    window.addEventListener('focus', refresh);
    return () => {
      active = false;
      window.clearInterval(timer);
      window.removeEventListener('focus', refresh);
    };
  }, [applyState, connected, state.status]);

  const runAction = useCallback(async (action: ActionName) => {
    if (!runningInTauri || (!connected && action !== 'initialize_launcher') || pendingRef.current) return false;
    pendingRef.current = true;
    setPending(action);
    setNotice(null);
    if (action === 'initialize_launcher') {
      backgroundRequestRef.current += 1;
      setVerifiedBackground(null);
    }
    try {
      const response = await invoke<unknown>(action);
      if (object(response)) applyState(response);
      else applyState(await invoke<unknown>('get_launcher_state'));
      if (action === 'initialize_launcher') {
        setConnected(true);
        await refreshVerifiedBackground(() => true);
      }
      return true;
    } catch (error) {
      setNotice(errorText(error));
      return false;
    } finally {
      pendingRef.current = false;
      setPending(null);
    }
  }, [applyState, connected, refreshVerifiedBackground]);

  return {
    state, initializing, connected, pending, notice, setNotice, runningInTauri, verifiedBackground,
    runAction,
  };
}
