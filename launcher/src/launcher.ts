import { invoke, isTauri } from '@tauri-apps/api/core';
import { listen, type UnlistenFn } from '@tauri-apps/api/event';
import { useCallback, useEffect, useRef, useState } from 'react';
import { t } from './i18n';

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
  launchPrefix?: string;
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
  launchPrefix: string;
  jvmArgs: string[];
  gameArgs: string[];
};

export type SettingsDraft = Omit<GameSettings, 'memoryMb' | 'width' | 'height' | 'javaPath' | 'jvmArgs' | 'gameArgs'> & {
  memoryMb: string; width: string; height: string; javaPath: string; jvmArgs: string;
};

export function settingsDraft(settings: LauncherSettings | null): SettingsDraft | null {
  if (!settings || typeof settings.installationDir !== 'string' || !settings.installationDir.trim()
    || typeof settings.memoryMb !== 'number' || typeof settings.width !== 'number' || typeof settings.height !== 'number'
    || typeof settings.closeOnLaunch !== 'boolean'
    || (settings.javaPath != null && typeof settings.javaPath !== 'string')
    || (settings.fullscreen !== undefined && typeof settings.fullscreen !== 'boolean')
    || (settings.launchPrefix !== undefined && typeof settings.launchPrefix !== 'string')
    || (settings.jvmArgs !== undefined && (!Array.isArray(settings.jvmArgs) || !settings.jvmArgs.every(arg => typeof arg === 'string')))
    || (settings.gameArgs !== undefined && (!Array.isArray(settings.gameArgs) || !settings.gameArgs.every(arg => typeof arg === 'string')))) return null;
  // Old settings stored Minecraft arguments separately. Show them in the single
  // launch-options field and clear the legacy array when saving the new format.
  const previousGameArgs = settings.gameArgs?.length ? settings.gameArgs.join(' ') : '';
  const launchPrefix = settings.launchPrefix ?? '';
  return {
    installationDir: settings.installationDir, javaPath: settings.javaPath ?? '',
    memoryMb: String(settings.memoryMb), width: String(settings.width), height: String(settings.height),
    closeOnLaunch: settings.closeOnLaunch, fullscreen: settings.fullscreen ?? false,
    launchPrefix: previousGameArgs ? `${launchPrefix.trim() || '%command%'} ${previousGameArgs}` : launchPrefix,
    jvmArgs: settings.jvmArgs?.join('\n') ?? '',
  };
}

function integerInRange(value: string, min: number, max: number) {
  return /^\d+$/.test(value.trim()) && Number(value) >= min && Number(value) <= max;
}

// Steam-style launch options are parsed without shell expansion.
// Restrict arguments that could override the launcher's managed identity and paths.
const protectedGameOptions = new Set([
  '--username', '--uuid', '--accesstoken', '--clientid', '--xuid',
  '--usertype', '--userproperties', '--profileproperties', '--version',
  '--versiontype', '--gamedir', '--assetsdir', '--assetindex',
  '--classpath', '--nativesdirectory', '--launchername', '--launcherversion',
  '--width', '--height', '--fullscreen',
]);

export function validLaunchPrefix(input: string): boolean {
  if (!input.trim()) return true;
  if (new TextEncoder().encode(input).length > 2048 || /[\0\r\n]/.test(input)) return false;
  const tokens: string[] = [];
  let token = '';
  let started = false;
  let quote = '';
  for (let i = 0; i < input.length; i++) {
    const char = input[i];
    if (char === quote && quote) { quote = ''; continue; }
    if (!quote && (char === '"' || char === "'")) { quote = char; started = true; continue; }
    if (char === '\\' && quote !== "'") {
      const next = input[i + 1];
      if (next && (next === '\\' || next === '"' || next === "'" || /\s/.test(next))) {
        token += next; started = true; i++; continue;
      }
    }
    if (!quote && /\s/.test(char)) {
      if (started) { tokens.push(token); token = ''; started = false; }
      continue;
    }
    token += char;
    started = true;
  }
  if (quote) return false;
  if (started) tokens.push(token);
  const markerIndex = tokens.indexOf('%command%');
  if (tokens.length > 32 || markerIndex < 0 || tokens.lastIndexOf('%command%') !== markerIndex) return false;
  let wrapper = false;
  for (const arg of tokens.slice(0, markerIndex)) {
    if (!arg) return false;
    const eq = arg.indexOf('=');
    if (!wrapper && eq >= 0) {
      if (!/^[A-Za-z_][A-Za-z0-9_]*$/.test(arg.slice(0, eq))) return false;
      if (['JAVA_TOOL_OPTIONS', '_JAVA_OPTIONS', 'JDK_JAVA_OPTIONS', 'CLASSPATH'].includes(arg.slice(0, eq).toUpperCase())) return false;
    } else {
      wrapper = true;
    }
  }
  return tokens.slice(markerIndex + 1).every(arg => arg.length > 0 && !protectedGameOptions.has(arg.split('=')[0].toLowerCase()));
}

export function validateSettingsDraft(draft: SettingsDraft): { settings: GameSettings; error: null } | { settings: null; error: 'directory' | 'memory' | 'resolution' | 'jvm' | 'launchPrefix' } {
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
  if (!validLaunchPrefix(draft.launchPrefix)) return { settings: null, error: 'launchPrefix' };
  return { error: null, settings: {
    installationDir: draft.installationDir, javaPath: draft.javaPath.trim() ? draft.javaPath : null,
    memoryMb, width: Number(draft.width), height: Number(draft.height),
    fullscreen: draft.fullscreen, closeOnLaunch: draft.closeOnLaunch, launchPrefix: draft.launchPrefix.trim(), jvmArgs, gameArgs: [],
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
  // Only bytes received from HTTP, unlike downloadedBytes which also counts
  // already verified on-disk artifacts.
  networkBytes?: number;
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

// Public account metadata only. Credentials and Ely.by tokens stay in the
// native process/keyring and are never part of launcher-state IPC.
export type AccountView = {
  status: 'UNAUTHENTICATED' | 'NEEDS_ONBOARDING' | 'AUTHENTICATED';
  nickname: string | null;
  uuid: string | null;
  countryCode: string | null;
  acceptedRulesVersion: string | null;
  acceptedPrivacyVersion: string | null;
};

export type AccountResult =
  | { ok: true; account: AccountView }
  | { ok: false; error: string; requiresTotp: boolean };

type AccountCommand = 'oauth_start' | 'get_account_state' | 'login_ely' | 'complete_onboarding' | 'update_country' | 'logout_ely';

type RecordLike = Record<string, unknown>;
type ActionName =
  | 'initialize_launcher'
  | 'start_installation'
  | 'repair_installation'
  | 'pause_download'
  | 'launch_minecraft'
  | 'stop_minecraft';

const object = (value: unknown): RecordLike | null =>
  value !== null && typeof value === 'object' && !Array.isArray(value) ? value as RecordLike : null;

const take = (record: RecordLike | null, ...keys: string[]): unknown => {
  for (const key of keys) if (record && record[key] !== undefined) return record[key];
  return undefined;
};

const optionalRecord = (value: unknown): RecordLike | null => object(value);

export function normalizeAccount(value: unknown): AccountView {
  const raw = object(value);
  const status = take(raw, 'status');
  if (status !== 'UNAUTHENTICATED' && status !== 'NEEDS_ONBOARDING' && status !== 'AUTHENTICATED') {
    throw new Error('Некорректный ответ сервиса аккаунтов.');
  }
  const optionalText = (...keys: string[]) => {
    const field = take(raw, ...keys);
    return typeof field === 'string' && field.trim() ? field : null;
  };
  return {
    status,
    nickname: optionalText('nickname'),
    uuid: optionalText('uuid'),
    countryCode: optionalText('countryCode', 'country_code'),
    acceptedRulesVersion: optionalText('acceptedRulesVersion', 'accepted_rules_version'),
    acceptedPrivacyVersion: optionalText('acceptedPrivacyVersion', 'accepted_privacy_version'),
  };
}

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
  launching: 'busy', stopping: 'busy', cancelling: 'busy', canceling: 'busy', pausing: 'busy',
  paused: 'paused',
  ready: 'ready', installed: 'ready', updated: 'ready',
  running: 'running', playing: 'running', launched: 'running',
  manifest_error: 'error', connection_error: 'error', install_error: 'error',
  download_error: 'error', launch_error: 'error',
  repair_required: 'error',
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

const authErrors: Record<string, string> = t.auth.errorMessages;
export const isAuthError = (message: string) => message in authErrors;
export const accountErrorText = (message: string) => authErrors[message] ?? message;

export function useLauncher() {
  const [state, setState] = useState<LauncherState>(previewState);
  const [account, setAccount] = useState<AccountView | null>(null);
  const [accountLoading, setAccountLoading] = useState(false);
  const [accountPending, setAccountPending] = useState<AccountCommand | null>(null);
  const [oauthStage, setOauthStage] = useState('OAUTH_INITIALIZING');
  const [accountError, setAccountError] = useState<string | null>(null);
  const [initializing, setInitializing] = useState(runningInTauri);
  const [connected, setConnected] = useState(false);
  const [pending, setPending] = useState<string | null>(null);
  const [utilityPending, setUtilityPending] = useState<UtilityCommand | null>(null);
  const [notice, setNotice] = useState<string | null>(null);
  const stateRef = useRef(state);
  const pendingRef = useRef(false);
  const accountPendingRef = useRef(false);
  const accountInitialCheckRef = useRef(false);

  const applyState = useCallback((payload: unknown) => {
    const next = normalizeState(payload, stateRef.current);
    stateRef.current = next;
    setState(next);
  }, []);

  const runAccountCommand = useCallback(async (command: AccountCommand, args?: RecordLike): Promise<AccountResult> => {
    if (!runningInTauri || accountPendingRef.current) {
      return { ok: false, error: 'Аккаунт сейчас недоступен или занят.', requiresTotp: false };
    }
    if (command !== 'logout_ely' && !isReadyState(stateRef.current.status)) {
      return { ok: false, error: 'Сначала дождитесь окончания проверки и установки игры.', requiresTotp: false };
    }
    accountPendingRef.current = true;
    setAccountPending(command);
    setAccountError(null);
    try {
      // Rust returns AccountView only; never copy the invoke argument into state or logs.
      const next = normalizeAccount(await invoke<unknown>(command, args));
      setAccount(next);
      return { ok: true, account: next };
    } catch (error) {
      const message = errorText(error);
      const requiresTotp = message.includes('TOTP_REQUIRED') || message.includes('Account protected with two factor auth.');
      // Remote invalidation may fail after the local secret was already removed.
      // Refresh local state so the interface never shows a stale signed-in user.
      if (command === 'logout_ely' && message === 'REMOTE_LOGOUT_FAILED') {
        try { setAccount(normalizeAccount(await invoke<unknown>('get_account_state'))); }
        catch { setAccount(null); }
      }
      const localized = accountErrorText(message);
      if (!requiresTotp) setAccountError(localized);
      return { ok: false, error: requiresTotp ? 'Требуется шестизначный код двухфакторной аутентификации Ely.by.' : localized, requiresTotp };
    } finally {
      accountPendingRef.current = false;
      setAccountPending(null);
    }
  }, []);

  useEffect(() => {
    if (!runningInTauri) return;
    let disposed = false;
    let unlisten: UnlistenFn | undefined;
    void listen<string>('oauth-stage', event => {
      if (!disposed && ['OAUTH_INITIALIZING', 'OAUTH_WAITING_BROWSER', 'OAUTH_EXCHANGING_CODE', 'VERIFYING_SESSION'].includes(event.payload)) setOauthStage(event.payload);
    }).then(stop => { if (disposed) stop(); else unlisten = stop; }).catch(() => {});
    return () => { disposed = true; unlisten?.(); };
  }, []);
  const loginOAuth = useCallback(() => {
    setOauthStage('OAUTH_INITIALIZING');
    return runAccountCommand('oauth_start');
  }, [runAccountCommand]);
  const cancelOAuth = useCallback(() => invoke<void>('oauth_cancel'), []);
  const reopenOAuth = useCallback(() => invoke<void>('oauth_reopen'), []);

  const refreshAccount = useCallback(() => runAccountCommand('get_account_state'), [runAccountCommand]);
  const loginEly = useCallback((username: string, password: string, totp?: string) =>
    runAccountCommand('login_ely', { username, password, totp: totp || null }), [runAccountCommand]);
  const completeOnboarding = useCallback((countryCode: string, acceptedRulesVersion: string, acceptedPrivacyVersion: string) =>
    runAccountCommand('complete_onboarding', { countryCode, acceptedRulesVersion, acceptedPrivacyVersion }), [runAccountCommand]);
  const updateCountry = useCallback((countryCode: string) =>
    runAccountCommand('update_country', { countryCode }), [runAccountCommand]);
  const logoutEly = useCallback(() => runAccountCommand('logout_ely'), [runAccountCommand]);

  // The native launcher owns integrity checks and installation. Only begin
  // Ely.by session validation once it reports an installed, verified game.
  // Record the attempt before invoking IPC to avoid overlapping checks when
  // several READY events arrive from initialization and operation progress.
  useEffect(() => {
    if (!runningInTauri || !connected || initializing || !isReadyState(state.status)
      || accountInitialCheckRef.current) return;
    accountInitialCheckRef.current = true;
    setAccountLoading(true);
    void refreshAccount().finally(() => setAccountLoading(false));
  }, [connected, initializing, state.status, refreshAccount]);

  // Focus is an opt-in retry for a failed initial/session refresh, not a
  // background account check during downloads or installation.
  useEffect(() => {
    if (!runningInTauri || !connected || !accountError || !isReadyState(state.status)) return;
    const onFocus = () => { if (!accountPendingRef.current) void refreshAccount(); };
    window.addEventListener('focus', onFocus);
    return () => window.removeEventListener('focus', onFocus);
  }, [connected, accountError, state.status, refreshAccount]);

  useEffect(() => {
    if (!runningInTauri || launcherPhase(state.status) !== 'ready' || !state.error || !isAuthError(state.error)) return;
    void refreshAccount();
  }, [state.status, state.error, refreshAccount]);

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
  }, [applyState]);

  // Reconcile transient states with the native owner of the operation.
  // A stale PAUSING IPC response can arrive after the worker published READY.
  // In PAUSED, Rust additionally checks whether resumable files still exist.
  useEffect(() => {
    const key = stateKey(state.status);
    const isPaused = launcherPhase(state.status) === 'paused';
    const isTransitioning = key === 'pausing' || key === 'stopping';
    if (!runningInTauri || !connected || (!isPaused && !isTransitioning)) return;
    let active = true;
    let inFlight = false;
    const refresh = () => {
      if (pendingRef.current || inFlight) return;
      inFlight = true;
      void invoke<unknown>('get_launcher_state')
        .then(payload => {
          const current = stateKey(stateRef.current.status);
          if (active && !pendingRef.current && (current === 'paused' || current === 'pausing' || current === 'stopping')) {
            applyState(payload);
          }
        })
        .catch(() => { /* Temporary IPC failures must not reset the operation. */ })
        .finally(() => { inFlight = false; });
    };
    const timer = window.setInterval(refresh, isTransitioning ? 1200 : 4000);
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
    try {
      const response = await invoke<unknown>(action);
      // A pause/stop response can contain an earlier transitional snapshot.
      const needsFreshState = action === 'pause_download' || action === 'stop_minecraft';
      if (needsFreshState || !object(response)) applyState(await invoke<unknown>('get_launcher_state'));
      else applyState(response);
      if (action === 'initialize_launcher') {
        setConnected(true);
      }
      return true;
    } catch (error) {
      setNotice(accountErrorText(errorText(error)));
      return false;
    } finally {
      pendingRef.current = false;
      setPending(null);
    }
  }, [applyState, connected]);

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
    state, initializing, connected, pending, utilityPending, notice, setNotice, runningInTauri,
    runAction, runUtility,
    account, accountLoading, accountPending, accountError,
    refreshAccount, loginEly, completeOnboarding, updateCountry, logoutEly,
    oauthStage, loginOAuth, cancelOAuth, reopenOAuth,
  };
}
