import { describe, expect, it } from 'vitest';
import { getHomeAction } from '../src/home-action';

const state = (status: string) => ({ status });

describe('главная кнопка лаунчера', () => {
  it('предлагает установку, если Minecraft отсутствует', () => {
    expect(getHomeAction(state('NOT_INSTALLED'), false, null)).toEqual({ kind: 'install', command: 'start_installation' });
  });
  it('разрешает запуск после проверки файлов', () => {
    expect(getHomeAction(state('READY'), false, null))
      .toEqual({ kind: 'play', command: 'launch_minecraft' });
    expect(getHomeAction(state('CHECKING_FILES'), false, null).command).toBeNull();
  });
  it('показывает проверку, пока сеть ничего не скачивает, и паузу при реальной догрузке', () => {
    expect(getHomeAction(state('DOWNLOADING'), false, null))
      .toEqual({ kind: 'pause', command: 'pause_download' });
    expect(getHomeAction(state('INSTALLING'), false, null)).toEqual({ kind: 'checking', command: null });
    expect(getHomeAction({ ...state('REPAIRING'), progress: {
      stage: 'Minecraft / Fabric', downloadedBytes: 104857600, totalBytes: 104857600,
      networkBytes: 0,
    } }, false, null)).toEqual({ kind: 'checking', command: null });
    expect(getHomeAction({ ...state('REPAIRING'), progress: {
      stage: 'Minecraft / Fabric', downloadedBytes: 104857600, networkBytes: 1024,
    } }, false, null)).toEqual({ kind: 'pause', command: 'pause_download' });
    expect(getHomeAction({ ...state('INSTALLING'), progress: {
      stage: 'Downloading Java 25', networkBytes: 1024,
    } }, false, null)).toEqual({ kind: 'pause', command: 'pause_download' });
  });
  it('блокирует вторую установку и повторный запуск', () => {
    expect(getHomeAction(state('PAUSING'), false, null).command).toBeNull();
    expect(getHomeAction(state('INSTALLING'), false, 'pause_download').command).toBeNull();
    expect(getHomeAction(state('RUNNING'), false, null)).toEqual({ kind: 'running', command: 'stop_minecraft' });
    expect(getHomeAction(state('RUNNING'), false, 'stop_minecraft')).toEqual({ kind: 'stopping', command: null });
    expect(getHomeAction(state('STOPPING'), false, null)).toEqual({ kind: 'stopping', command: null });
    expect(getHomeAction(state('READY'), false, 'launch_minecraft').command).toBeNull();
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
      .toEqual({ kind: 'checking', command: null });
    expect(getHomeAction({ ...state('PAUSED'), resumeOperation: 'REPAIRING' }, false, 'repair_installation'))
      .toEqual({ kind: 'checking', command: null });
  });
  it('переходит к безопасному повтору проверки после ошибки манифеста', () => {
    expect(getHomeAction(state('MANIFEST_ERROR'), false, null))
      .toEqual({ kind: 'retry', command: 'initialize_launcher' });
  });
  it('не создаёт доступное действие до инициализации или в браузерном превью', () => {
    expect(getHomeAction(state('READY'), true, null).command).toBeNull();
    expect(getHomeAction(state('PREVIEW'), false, null).command).toBeNull();
  });
});
