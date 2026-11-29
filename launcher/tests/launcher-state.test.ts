import { describe, expect, it } from 'vitest';
import { isBusyState, isErrorState, isReadyState, normalizeState, progressPercent, stateKey } from '../src/launcher';

describe('launcher state mapping', () => {
  it('keeps an install-required build actionable', () => {
    expect(isBusyState('INSTALL_REQUIRED')).toBe(false);
    expect(isReadyState('INSTALL_REQUIRED')).toBe(false);
  });

  it('handles all progress states without enabling a second operation', () => {
    for (const state of ['INITIALIZING', 'FETCHING_MANIFEST', 'CHECKING_FILES', 'DOWNLOADING', 'VERIFYING', 'UPDATING', 'LAUNCHING', 'MIGRATING']) {
      expect(isBusyState(state), state).toBe(true);
    }
    for (const state of ['AUTH_REQUIRED', 'MANIFEST_ERROR', 'INSTALL_REQUIRED', 'READY', 'RUNNING', 'ERROR']) {
      expect(isBusyState(state), state).toBe(false);
    }
  });

  it('detects success and errors independently', () => {
    expect(isReadyState('READY')).toBe(true);
    expect(isReadyState('RUNNING')).toBe(true);
    expect(isErrorState('MANIFEST_ERROR')).toBe(true);
    expect(stateKey('CHECKING_FILES')).toBe('checking_files');
  });

  it('preserves the existing status and account when progress event arrives', () => {
    const previous = normalizeState({ status: 'DOWNLOADING', account: { username: 'Player' }, progress: null, resumeOperation: 'REPAIRING' });
    const update = normalizeState({ progress: { downloadedBytes: 240, totalBytes: 500 } }, previous);
    expect(update.status).toBe('DOWNLOADING');
    expect(update.account?.username).toBe('Player');
    expect(update.resumeOperation).toBe('REPAIRING');
    expect(update.progress?.downloadedBytes).toBe(240);
  });
  it('receives persisted pause operation from Rust without trusting arbitrary action strings', () => {
    expect(normalizeState({ status: 'PAUSED', resumeOperation: 'REPAIRING' }).resumeOperation).toBe('REPAIRING');
    expect(normalizeState({ status: 'PAUSED', resumeOperation: 'launch_minecraft' }).resumeOperation).toBeNull();
  });

  it('does not turn invalid IPC responses into a successful ready state', () => {
    const state = normalizeState({ status: 'MANIFEST_ERROR', error: 'Signature mismatch' });
    expect(normalizeState(null, state)).toEqual(state);
  });
  it('uses native percent in 0..100 units without scaling sub-one percentages', () => {
    expect(progressPercent(0.5, 5, 1000)).toBe(0.5);
    expect(progressPercent(1, 10, 1000)).toBe(1);
    expect(progressPercent(null, 50, 1000)).toBe(5);
    expect(progressPercent(null, 0, 0)).toBeNull();
    expect(progressPercent(120, null, null)).toBe(100);
  });
});
