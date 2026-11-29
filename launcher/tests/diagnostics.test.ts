import { describe, expect, it } from 'vitest';
import { emptyGameLog, isNearLogBottom, parseRecentGameLog } from '../src/diagnostics';

describe('game diagnostics', () => {
  it('starts with an empty log and handles read snapshots', () => {
    expect(emptyGameLog).toEqual({ text: '', truncated: false });
    expect(parseRecentGameLog({ text: 'stdout: ready\n', truncated: false }))
      .toEqual({ text: 'stdout: ready\n', truncated: false });
    expect(parseRecentGameLog({ text: 'stderr: failed', truncated: true }).truncated).toBe(true);
  });

  it('rejects invalid data rather than rendering unexpected objects', () => {
    for (const value of [null, undefined, {}, { text: 42, truncated: false },
      { text: 'ready', truncated: 'false' }]) {
      expect(() => parseRecentGameLog(value)).toThrow();
    }
  });

  it('follows new lines only while the viewer is near the bottom', () => {
    expect(isNearLogBottom(750, 250, 1000)).toBe(true);
    expect(isNearLogBottom(718, 250, 1000)).toBe(true);
    expect(isNearLogBottom(500, 250, 1000)).toBe(false);
  });
});
