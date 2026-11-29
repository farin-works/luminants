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
  gameArgs?: string[];
};

// Exact settings payload accepted by Rust's save_settings command.
export type GameSettings = {
  installationDir: string;
  javaPath: string | null;
  memoryMb: number;
  width: number;
  height: number;
  closeOnLaunch: boolean;
  fullscreen: boolean;
  jvmArgs: string[];
  gameArgs: string[];
};

export type SettingsDraft = Omit<GameSettings, 'memoryMb' | 'width' | 'height' | 'javaPath' | 'jvmArgs' | 'gameArgs'> & {
  memoryMb: string; width: string; height: string; javaPath: string; jvmArgs: string; gameArgs: string;
};

export function settingsDraft(settings: LauncherSettings | null): SettingsDraft | null {
  if (!settings || typeof settings.installationDir !== 'string' || !settings.installationDir.trim()
    || typeof settings.memoryMb !== 'number' || typeof settings.width !== 'number' || typeof settings.height !== 'number'
    || typeof settings.closeOnLaunch !== 'boolean'
    || (settings.javaPath != null && typeof settings.javaPath !== 'string')
    || (settings.fullscreen !== undefined && typeof settings.fullscreen !== 'boolean')
    || (settings.jvmArgs !== undefined && (!Array.isArray(settings.jvmArgs) || !settings.jvmArgs.every(arg => typeof arg === 'string')))
    || (settings.gameArgs !== undefined && (!Array.isArray(settings.gameArgs) || !settings.gameArgs.every(arg => typeof arg === 'string')))) return null;
  return {
    installationDir: settings.installationDir, javaPath: settings.javaPath ?? '',
    memoryMb: String(settings.memoryMb), width: String(settings.width), height: String(settings.height),
    closeOnLaunch: settings.closeOnLaunch, fullscreen: settings.fullscreen ?? false,
    jvmArgs: settings.jvmArgs?.join('\n') ?? '', gameArgs: settings.gameArgs?.join(' ') ?? '',
  };
}

function integerInRange(value: string, min: number, max: number) {
  return /^\d+$/.test(value.trim()) && Number(value) >= min && Number(value) <= max;
}

export function validateSettingsDraft(draft: SettingsDraft): { settings: GameSettings; error: null } | { settings: null; error: 'directory' | 'memory' | 'resolution' | 'jvm' | 'gameArgs' } {
  if (!draft.installationDir.trim()) return { settings: null, error: 'directory' };
  if (!integerInRange(draft.memoryMb, 1024, 65536)) return { settings: null, error: 'memory' };
  if (!integerInRange(draft.width, 320, 7680) || !integerInRange(draft.height, 240, 4320)) return { settings: null, error: 'resolution' };
  const memoryMb = Number(draft.memoryMb);
  const jvmArgs = draft.jvmArgs.split(/\s+/).filter(Boolean);
  const validJvm = (arg: string) => {
    if (['-XX:+UseG1GC', '-XX:+UseStringDeduplication'].includes(arg)) return true;
    const minMemory = /^-Xms(\d+)M$/.exec(arg);
    if (minMemory) return integerInRange(minMemory[1], 256, memoryMb);
    const gc = /^-XX:(MaxGCPauseMillis|ParallelGCThreads|ConcGCThreads)=(\d+)$/.exec(arg);
    return !!gc && integerInRange(gc[2], gc[1] === 'MaxGCPauseMillis' ? 10 : 1, gc[1] === 'MaxGCPauseMillis' ? 500 : 64);
  };
  if (jvmArgs.length > 8 || !jvmArgs.every(validJvm)) return { settings: null, error: 'jvm' };
  const gameArgs = draft.gameArgs.split(/\s+/).filter(Boolean);
  if (gameArgs.length) {
    const [option, value] = gameArgs;
    const valid = gameArgs.length === 2 && (
      (option === '--quickPlayMultiplayer' && /^[A-Za-z0-9._:-]{1,253}$/.test(value) && !value.startsWith('-') && !value.includes('..')) ||
      (option === '--quickPlaySingleplayer' && /^[A-Za-z0-9_-]{1,64}$/.test(value)) ||
      (option === '--quickPlayRealms' && /^[0-9]{1,20}$/.test(value))
    );
    if (!valid) return { settings: null, error: 'gameArgs' };
  }
  return { error: null, settings: {
    installationDir: draft.installationDir, javaPath: draft.javaPath.trim() ? draft.javaPath : null,
    memoryMb, width: Number(draft.width), height: Number(draft.height),
    fullscreen: draft.fullscreen, closeOnLaunch: draft.closeOnLaunch, jvmArgs, gameArgs,
  } };
}

type UtilityCommand = 'save_settings' | 'choose_installation_dir' | 'open_installation_directory' | 'open_game_logs_directory';
export type UtilityResult = { ok: true; value: unknown } | { ok: false; error: string };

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
  error: string | null;
  installedMods: Array<string | InstalledMod>;
};

type RecordLike = Record<string, unknown>;
type ActionName =
  | 'initialize_launcher'
  | 'start_installation'
  | 'repair_installation'
  | 'pause_download'
  | 'launch_minecraft';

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
  const error = take(source, 'error');
  const installedMods = take(source, 'installedMods', 'installed_mods');
  return {
    status: typeof status === 'string' ? status : previous.status,
    progress: progress === undefined ? previous.progress : optionalRecord(progress),
    resumeOperation: resumeOperation === undefined ? previous.resumeOperation
      : resumeOperation === 'REPAIRING' || resumeOperation === 'INSTALLING' ? resumeOperation : null,
    settings: settings === undefined ? previous.settings : optionalRecord(settings),
    error: error === undefined ? previous.error : error === null ? null : String(error),
    installedMods: Array.isArray(installedMods)
      ? installedMods.filter((mod): mod is string | InstalledMod => typeof mod === 'string' || object(mod) !== null) as Array<string | InstalledMod>
      : previous.installedMods,
  };
}

export const stateKey = (status: string) => status.trim().replace(/([a-z])([A-Z])/g, '$1_$2').replace(/[\s-]+/g, '_').toLowerCase();

// INSTALL_REQUIRED describes an available next action, never a running task.
// Keep unknown statuses inert.
export type LauncherPhase = 'preview' | 'initializing' | 'installRequired' | 'busy' | 'paused' | 'ready' | 'running' | 'error' | 'unknown';
const statusPhaseMap: Record<string, LauncherPhase> = {
  preview: 'preview', uninitialized: 'initializing', initializing: 'initializing',
  fetching_manifest: 'initializing', checking_installation: 'initializing', checking_files: 'initializing',
  checking: 'initializing', loading: 'initializing',
  install_required: 'installRequired', not_installed: 'installRequired',
  uninstalled: 'installRequired', missing: 'installRequired',
  cancelled: 'installRequired', canceled: 'installRequired',
  preparing: 'busy', resolving: 'busy', downloading: 'busy', installing: 'busy', migrating: 'busy',
  verifying: 'busy', extracting: 'busy', repairing: 'busy', updating: 'busy',
  launching: 'busy', cancelling: 'busy', canceling: 'busy', pausing: 'busy',
  paused: 'paused',
  ready: 'ready', installed: 'ready', updated: 'ready',
  running: 'running', playing: 'running', launched: 'running',
  manifest_error: 'error', connection_error: 'error', install_error: 'error',
  download_error: 'error', launch_error: 'error',
  error: 'error', failed: 'error',
};

export const launcherPhase = (status: string): LauncherPhase => {
  const key = stateKey(status);
  if (key in statusPhaseMap) return statusPhaseMap[key];
  return key.endsWith('_error') || key.endsWith('_failed') ? 'error' : 'unknown';
};

export const canEditSettings = (status: string) => ['ready', 'installRequired', 'error'].includes(launcherPhase(status));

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
  const [utilityPending, setUtilityPending] = useState<UtilityCommand | null>(null);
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

  const runUtility = useCallback(async (command: UtilityCommand, settings?: GameSettings): Promise<UtilityResult> => {
    if (!runningInTauri || !connected || pendingRef.current) return { ok: false, error: 'Лаунчер занят или недоступен.' };
    if (command === 'save_settings' && (!settings || !canEditSettings(stateRef.current.status))) {
      return { ok: false, error: 'Изменение настроек сейчас недоступно.' };
    }
    pendingRef.current = true;
    setUtilityPending(command);
    try {
      const value = await invoke<unknown>(command, command === 'save_settings' ? { settings } : undefined);
      if (command === 'save_settings') {
        if (!settingsDraft(object(value))) throw new Error('Некорректный ответ при сохранении настроек');
        applyState({ settings: value });
        try {
          const fresh = await invoke<unknown>('get_launcher_state');
          if (typeof object(fresh)?.status !== 'string') throw new Error('Некорректное состояние лаунчера');
          applyState(fresh);
        } catch (error) {
          const message = 'Настройки сохранены, но не удалось обновить состояние: ' + errorText(error);
          applyState({ status: 'CONNECTION_ERROR', error: message });
          setNotice(message);
          return { ok: false, error: message };
        }
      }
      return { ok: true, value };
    } catch (error) {
      return { ok: false, error: errorText(error) };
    } finally {
      pendingRef.current = false;
      setUtilityPending(null);
    }
  }, [applyState, connected]);

  return {
    state, initializing, connected, pending, utilityPending, notice, setNotice, runningInTauri, verifiedBackground,
    runAction, runUtility,
  };
}
