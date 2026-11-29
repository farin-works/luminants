import { launcherPhase, stateKey, type LauncherState } from './launcher';

export type HomeActionKind =
  | 'install' | 'authorize' | 'play' | 'checking' | 'installing'
  | 'pause' | 'pausing' | 'resume'
  | 'authorizing' | 'launching' | 'running' | 'retry' | 'repair';

export type HomeCommand =
  | 'start_installation' | 'login_microsoft' | 'launch_minecraft'
  | 'initialize_launcher' | 'repair_installation' | 'pause_download';

export type HomeAction = { kind: HomeActionKind; command: HomeCommand | null };

// Получаем действие из фактического состояния Rust. Наличие аккаунта
// никогда не заменяет проверку файлов, выполненную лаунчером.
export function getHomeAction(
  state: Pick<LauncherState, 'status' | 'account'> & Pick<LauncherState, 'resumeOperation'>,
  initializing: boolean,
  pending: string | null,
): HomeAction {
  const phase = launcherPhase(state.status);
  const status = stateKey(state.status);

  if (initializing || phase === 'initializing' || pending === 'initialize_launcher') {
    return { kind: 'checking', command: null };
  }
  if (pending === 'login_microsoft') return { kind: 'authorizing', command: null };
  if (pending === 'launch_minecraft' || status === 'launching') {
    return { kind: 'launching', command: null };
  }
  if (pending === 'pause_download' || status === 'pausing') return { kind: 'pausing', command: null };
  if (pending === 'start_installation' || pending === 'repair_installation') {
    return { kind: 'installing', command: null };
  }
  if (phase === 'paused') return {
    kind: 'resume', command: state.resumeOperation === 'REPAIRING' ? 'repair_installation' : 'start_installation',
  };
  if (['installing', 'repairing', 'downloading', 'updating', 'verifying', 'extracting', 'resolving'].includes(status)) {
    return { kind: 'pause', command: 'pause_download' };
  }
  if (pending || phase === 'busy') return { kind: 'installing', command: null };
  if (phase === 'running') return { kind: 'running', command: null };

  if (phase === 'installRequired') return { kind: 'install', command: 'start_installation' };
  if (phase === 'authRequired' || (phase === 'ready' && !state.account)) {
    return { kind: 'authorize', command: 'login_microsoft' };
  }
  if (phase === 'ready') return { kind: 'play', command: 'launch_minecraft' };

  if (phase === 'error') {
    if (status === 'manifest_error' || status === 'connection_error') {
      return { kind: 'retry', command: 'initialize_launcher' };
    }
    if (status === 'auth_error') return { kind: 'authorize', command: 'login_microsoft' };
    return { kind: 'repair', command: 'repair_installation' };
  }
  // В браузере только оформление: никакой установки без работающего Tauri.
  if (phase === 'preview') return { kind: 'install', command: null };
  return { kind: 'checking', command: null };
}
