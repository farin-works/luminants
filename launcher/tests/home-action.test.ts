import { describe, expect, it } from 'vitest';
import { getHomeAction } from '../src/home-action';

const state = (status: string, account: { username: string } | null = null) => ({ status, account });

describe('главная кнопка лаунчера', () => {
  it('предлагает установку, если Minecraft отсутствует', () => {
    expect(getHomeAction(state('NOT_INSTALLED'), false, null)).toEqual({ kind: 'install', command: 'start_installation' });
  });
  it('запрашивает авторизацию после проверки файлов', () => {
    expect(getHomeAction(state('READY'), false, null)).toEqual({ kind: 'authorize', command: 'login_microsoft' });
    expect(getHomeAction(state('AUTH_REQUIRED'), false, null).kind).toBe('authorize');
  });
  it('разрешает запуск только при готовой игре и аккаунте', () => {
    expect(getHomeAction(state('READY', { username: 'Игрок' }), false, null))
      .toEqual({ kind: 'play', command: 'launch_minecraft' });
    expect(getHomeAction(state('NOT_INSTALLED', { username: 'Игрок' }), false, null).kind).toBe('install');
  });
  it('разрешает поставить загрузку на паузу, но блокирует вторую установку и повторный запуск', () => {
    expect(getHomeAction(state('DOWNLOADING'), false, null))
      .toEqual({ kind: 'pause', command: 'pause_download' });
    expect(getHomeAction(state('INSTALLING'), false, null).kind).toBe('pause');
    expect(getHomeAction(state('REPAIRING'), false, null).kind).toBe('pause');
    expect(getHomeAction(state('PAUSING'), false, null).command).toBeNull();
    expect(getHomeAction(state('INSTALLING'), false, 'pause_download').command).toBeNull();
    expect(getHomeAction(state('RUNNING', { username: 'Игрок' }), false, null).command).toBeNull();
    expect(getHomeAction(state('READY', { username: 'Игрок' }), false, 'login_microsoft').command).toBeNull();
  });
  it('после перезапуска восстанавливает паузу из Rust, а после удаления данных предлагает установку', () => {
    expect(getHomeAction(state('PAUSED'), false, null))
      .toEqual({ kind: 'resume', command: 'start_installation' });
    expect(getHomeAction({ ...state('PAUSED'), resumeOperation: 'REPAIRING' }, false, null))
      .toEqual({ kind: 'resume', command: 'repair_installation' });
    expect(getHomeAction(state('NOT_INSTALLED'), false, null))
      .toEqual({ kind: 'install', command: 'start_installation' });
  });
  it('при запуске возобновления блокирует повторное нажатие даже при ещё старом статусе PAUSED', () => {
    expect(getHomeAction(state('PAUSED'), false, 'start_installation'))
      .toEqual({ kind: 'installing', command: null });
    expect(getHomeAction({ ...state('PAUSED'), resumeOperation: 'REPAIRING' }, false, 'repair_installation'))
      .toEqual({ kind: 'installing', command: null });
  });
  it('переходит к безопасному повтору проверки после ошибки манифеста', () => {
    expect(getHomeAction(state('MANIFEST_ERROR'), false, null))
      .toEqual({ kind: 'retry', command: 'initialize_launcher' });
  });
  it('не создаёт доступное действие до инициализации или в браузерном превью', () => {
    expect(getHomeAction(state('READY', { username: 'Игрок' }), true, null).command).toBeNull();
    expect(getHomeAction(state('PREVIEW'), false, null).command).toBeNull();
  });
});
