import { describe, expect, it } from 'vitest';
import { createElement } from 'react';
import { renderToStaticMarkup } from 'react-dom/server';
import { canEditSettings, settingsDraft, validateSettingsDraft } from '../src/launcher';
import { SettingsPanel } from '../src/SettingsPanel';

const current = {
  installationDir: '/games/luminants', javaPath: null, memoryMb: 4096, width: 1280, height: 720,
  fullscreen: false, closeOnLaunch: false, launchPrefix: '', jvmArgs: ['-XX:+UseG1GC'], gameArgs: [],
};
const draft = () => settingsDraft(current)!;

describe('launcher settings', () => {
  it('hides the entire account section for an absent or signed-out Ely.by session', () => {
    const render = (account: unknown) => renderToStaticMarkup(createElement(SettingsPanel, {
      settings: current,
      canEdit: true,
      launcher: { state: { status: 'READY' }, account, accountLoading: false, accountPending: null, utilityPending: null, connected: true } as unknown as Parameters<typeof SettingsPanel>[0]['launcher'],
      onClose: () => {},
      onRequestLogin: () => {},
    }));
    for (const missing of [null, { status: 'UNAUTHENTICATED' }]) {
      const html = render(missing);
      expect(html).not.toContain('settings-account');
      expect(html).not.toContain('Перейти на Ely.by');
      expect(html).toContain('game-settings');
    }
    expect(render({ status: 'AUTHENTICATED', nickname: 'Player', uuid: 'a', countryCode: 'KG' }))
      .toContain('settings-account');
    expect(render({ status: 'NEEDS_ONBOARDING', nickname: 'Player', uuid: 'a', countryCode: 'KG' }))
      .toContain('settings-account');
  });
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
  it('saves launch options before and after %command%', () => {
    expect(settingsDraft({ ...current, launchPrefix: undefined })?.launchPrefix).toBe('');
    for (const launchPrefix of ['prime-run %command%', '__NV_PRIME_RENDER_OFFLOAD=1 __GLX_VENDOR_LIBRARY_NAME=nvidia %command%', 'MANGOHUD=1 gamemoderun %command% --option 1', '%command% --quickPlayMultiplayer play.example.org:25565', 'KEY="value with spaces" "/opt/my wrapper/bin/run" %command% --label "two words"']) {
      const result = validateSettingsDraft({ ...draft(), launchPrefix });
      expect(result.error, launchPrefix).toBeNull();
      expect(settingsDraft(result.settings)?.launchPrefix).toBe(launchPrefix);
    }
    for (const launchPrefix of ['prime-run', 'prime-run %command% %command%', 'KEY=value', 'BAD-NAME=value %command%', 'KEY="unclosed %command%', 'JAVA_TOOL_OPTIONS=-javaagent:evil.jar %command%', '%command% --username Admin', '%command% --accessToken=x', '%command% --gameDir=/tmp/other', '%command% --fullscreen']) {
      expect(validateSettingsDraft({ ...draft(), launchPrefix }).error, launchPrefix).toBe('launchPrefix');
    }
  });
  it('migrates old gameArgs into the unified field, without duplicate arguments', () => {
    const legacy = { ...current, launchPrefix: 'prime-run %command%', gameArgs: ['--quickPlaySingleplayer', 'my_world'] };
    const edited = settingsDraft(legacy)!;
    expect(edited.launchPrefix).toBe('prime-run %command% --quickPlaySingleplayer my_world');
    const saved = validateSettingsDraft(edited);
    expect(saved.error).toBeNull();
    expect(saved.settings?.gameArgs).toEqual([]);
    expect(settingsDraft(saved.settings)?.launchPrefix).toBe(edited.launchPrefix);
    expect(settingsDraft({ ...legacy, launchPrefix: '' })?.launchPrefix).toBe('%command% --quickPlaySingleplayer my_world');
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
  it('does not allow changing installation settings during operations or paused checkpoints', () => {
    for (const status of ['INSTALLING', 'PAUSED', 'RUNNING', 'MIGRATING', 'LAUNCHING', 'INITIALIZING', 'PREVIEW']) expect(canEditSettings(status), status).toBe(false);
    for (const status of ['READY', 'NOT_INSTALLED', 'ERROR']) expect(canEditSettings(status), status).toBe(true);
  });
});
