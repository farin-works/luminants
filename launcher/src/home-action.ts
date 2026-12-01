import { launcherPhase, stateKey, type AccountView, type LauncherState } from './launcher';

export type HomeActionKind =
  | 'install' | 'play' | 'checking' | 'installing'
  | 'pause' | 'pausing' | 'resume'
  | 'launching' | 'running' | 'stopping' | 'retry' | 'repair'
  | 'authorize' | 'onboarding' | 'checkingAccount';

export type HomeCommand =
  | 'start_installation' | 'launch_minecraft'
  | 'initialize_launcher' | 'repair_installation' | 'pause_download' | 'stop_minecraft';

export type HomeAction = { kind: HomeActionKind; command: HomeCommand | null };

// Доступность запуска определяется состоянием файлов, проверенных Rust.
export function getHomeAction(
  state: Pick<LauncherState, 'status'> & Partial<Pick<LauncherState, 'resumeOperation' | 'progress'>>,
  initializing: boolean,
  pending: string | null,
  auth?: { account: AccountView | null; loading: boolean },
): HomeAction {
  const phase = launcherPhase(state.status);
  const status = stateKey(state.status);

  if (initializing || phase === 'initializing' || pending === 'initialize_launcher') {
    return { kind: 'checking', command: null };
  }
  if (pending === 'launch_minecraft' || status === 'launching') {
    return { kind: 'launching', command: null };
  }
  if (pending === 'stop_minecraft' || status === 'stopping') {
    return { kind: 'stopping', command: null };
  }
  if (pending === 'pause_download' || status === 'pausing') return { kind: 'pausing', command: null };
  if (pending === 'start_installation' || pending === 'repair_installation') {
    return { kind: 'checking', command: null };
  }
  if (phase === 'paused') return {
    kind: 'resume', command: state.resumeOperation === 'REPAIRING' ? 'repair_installation' : 'start_installation',
  };
  // Existing files are hashed before any network transfer. The processed
  // percentage includes cache hits, so never present it as a fresh download.
  if (['installing', 'repairing'].includes(status)
    && !(typeof state.progress?.networkBytes === 'number' && state.progress.networkBytes > 0)) {
    return { kind: 'checking', command: null };
  }
  if (['verifying', 'resolving'].includes(status)) return { kind: 'checking', command: null };
  if (['installing', 'repairing', 'downloading', 'updating', 'extracting'].includes(status)) {
    return { kind: 'pause', command: 'pause_download' };
  }
  if (pending || phase === 'busy') return { kind: 'installing', command: null };
  if (phase === 'running') return { kind: 'running', command: 'stop_minecraft' };

  if (phase === 'installRequired') return { kind: 'install', command: 'start_installation' };
  if (phase === 'ready') {
    if (auth?.loading) return { kind: 'checkingAccount', command: null };
    if (auth && (!auth.account || auth.account.status === 'UNAUTHENTICATED')) return { kind: 'authorize', command: null };
    if (auth?.account?.status === 'NEEDS_ONBOARDING') return { kind: 'onboarding', command: null };
    return { kind: 'play', command: 'launch_minecraft' };
  }

  if (phase === 'error') {
    if (status === 'manifest_error' || status === 'connection_error') {
      return { kind: 'retry', command: 'initialize_launcher' };
    }
    return { kind: 'repair', command: 'repair_installation' };
  }
  // В браузере только оформление: никакой установки без работающего Tauri.
  if (phase === 'preview') return { kind: 'install', command: null };
  return { kind: 'checking', command: null };
}
