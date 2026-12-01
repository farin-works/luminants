import { describe, expect, it } from 'vitest';
import { emptyGameLog, formatGameLogEntry, isNearLogBottom, parseGameLogEntries, parseRecentGameLog } from '../src/diagnostics';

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

  it('groups multiline Log4j XML without repeated stdout tags and uses event timestamp and level', () => {
    const lines = [
      'stdout: [at=1796000000000]   <log4j:Event logger="FabricLoader" timestamp="1796055633787" level="INFO" thread="main">',
      'stdout: [at=1796000000001]     <log4j:Message><![CDATA[Loading Minecraft',
      'stdout: [at=1796000000002] 26.2 with Fabric]]></log4j:Message>',
      'stdout: [at=1796000000003]   </log4j:Event>',
      'stderr: [at=1796000000004] [authlib-injector] [WARN] Connection pending',
    ];
    const entries = parseGameLogEntries(`${lines.join('\n')}\n`);
    expect(entries).toEqual([
      { stream: 'stdout', timestamp: 1796055633787, level: 'info', logger: 'FabricLoader', message: 'Loading Minecraft\n26.2 with Fabric' },
      { stream: 'stderr', timestamp: 1796000000004, level: 'warn', message: '[authlib-injector] [WARN] Connection pending' },
    ]);
    expect(formatGameLogEntry(entries[0])).toContain('OUT INFO [FabricLoader] Loading Minecraft');
    expect(formatGameLogEntry(entries[0])).not.toContain('stdout:');
  });

  it('preserves stdout vs stderr, log4j stack traces and legacy output', () => {
    expect(parseGameLogEntries([
      'stdout: [at=1796000000000] [12:00:00] [main/DEBUG]: starting',
      'stderr: [at=1796000001000] <log4j:Event timestamp="1796000000999" level="ERROR">',
      'stderr: [at=1796000001001] <log4j:Message><![CDATA[Startup failed]]></log4j:Message>',
      'stderr: [at=1796000001002] <log4j:Throwable><![CDATA[java.lang.Error: failed',
      'stderr: [at=1796000001003]   at Test.java:2]]></log4j:Throwable>',
      'stderr: [at=1796000001003] </log4j:Event>',
      'stdout: old launcher record',
    ].join('\n'))).toEqual([
      { stream: 'stdout', timestamp: 1796000000000, level: 'debug', message: '[12:00:00] [main/DEBUG]: starting' },
      { stream: 'stderr', timestamp: 1796000000999, level: 'error', message: 'Startup failed\njava.lang.Error: failed\n  at Test.java:2' },
      { stream: 'stdout', timestamp: null, level: 'unknown', message: 'old launcher record' },
    ]);
  });

  it('treats untrusted log text as text and does not invent timestamps for old logs', () => {
    expect(parseGameLogEntries('stdout: <img src=x onerror=alert(1)>\n')).toEqual([
      { stream: 'stdout', timestamp: null, level: 'unknown', message: '<img src=x onerror=alert(1)>' },
    ]);
    expect(parseGameLogEntries('stdout: [at=1796000000000] <log4j:Event level="ERROR" timestamp="9007199254740991"><log4j:Message><![CDATA[broken]]></log4j:Message></log4j:Event>'))
      .toEqual([{ stream: 'stdout', timestamp: 1796000000000, level: 'error', message: 'broken' }]);
  });
});
