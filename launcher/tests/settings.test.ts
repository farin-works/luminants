import { describe, expect, it } from 'vitest';
import { canEditSettings, settingsDraft, validateSettingsDraft } from '../src/launcher';

const current = {
  installationDir: '/games/luminants', javaPath: null, memoryMb: 4096, width: 1280, height: 720,
  fullscreen: false, closeOnLaunch: false, jvmArgs: ['-XX:+UseG1GC'], gameArgs: [],
};
const draft = () => settingsDraft(current)!;

describe('launcher settings', () => {
  it('preserves the complete Rust payload and existing defaults', () => {
    expect(validateSettingsDraft(draft())).toEqual({ settings: current, error: null });
    expect(settingsDraft(null)).toBeNull();
    expect(settingsDraft({ memoryMb: 2048 })).toBeNull();
  });
  it('serializes changed controls and normalizes optional Java', () => {
    expect(validateSettingsDraft({ ...draft(), javaPath: '  ', memoryMb: '8192', fullscreen: true,
      closeOnLaunch: true, width: '1920', height: '1080', jvmArgs: '-Xms512M\n-XX:+UseG1GC' })).toEqual({
      error: null, settings: { ...current, memoryMb: 8192, fullscreen: true, closeOnLaunch: true,
        width: 1920, height: 1080, jvmArgs: ['-Xms512M', '-XX:+UseG1GC'] },
    });
  });
  it('rejects invalid memory, resolution, and empty directory', () => {
    for (const memoryMb of ['', '1023', '65537', '1024.5', '1e4']) expect(validateSettingsDraft({ ...draft(), memoryMb }).error).toBe('memory');
    expect(validateSettingsDraft({ ...draft(), width: '319' }).error).toBe('resolution');
    expect(validateSettingsDraft({ ...draft(), height: '4321' }).error).toBe('resolution');
    expect(validateSettingsDraft({ ...draft(), installationDir: ' ' }).error).toBe('directory');
  });
  it('enforces the Rust JVM performance flag constraints', () => {
    for (const jvmArgs of ['-Xmx8192M', '-Xms4097M', '-Xms255M', '-XX:ParallelGCThreads=65', '-XX:MaxGCPauseMillis=9', '-javaagent:unknown.jar', Array(9).fill('-XX:+UseG1GC').join(' ')]) {
      expect(validateSettingsDraft({ ...draft(), jvmArgs }).error).toBe('jvm');
    }
    expect(validateSettingsDraft({ ...draft(), jvmArgs: '-Xms4096M -XX:MaxGCPauseMillis=500 -XX:ConcGCThreads=1' }).error).toBeNull();
  });
  it('accepts only supported quick play options and preserves them on reload', () => {
    for (const gameArgs of ['--quickPlayMultiplayer play.example.org:25565', '--quickPlaySingleplayer my_world', '--quickPlayRealms 123']) {
      const result = validateSettingsDraft({ ...draft(), gameArgs });
      expect(result.error).toBeNull();
      expect(settingsDraft(result.settings)?.gameArgs).toBe(gameArgs);
    }
    for (const gameArgs of ['--username Admin', '--quickPlaySingleplayer ../world', '--quickPlayMultiplayer -invalid', '--quickPlayRealms xyz', '--quickPlayMultiplayer host --quickPlayRealms 1']) {
      expect(validateSettingsDraft({ ...draft(), gameArgs }).error).toBe('gameArgs');
    }
  });
  it('does not allow changing installation settings during operations or paused checkpoints', () => {
    for (const status of ['INSTALLING', 'PAUSED', 'RUNNING', 'MIGRATING', 'LAUNCHING', 'INITIALIZING', 'PREVIEW']) expect(canEditSettings(status), status).toBe(false);
    for (const status of ['READY', 'NOT_INSTALLED', 'ERROR']) expect(canEditSettings(status), status).toBe(true);
  });
});
