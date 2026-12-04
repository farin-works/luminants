/**
 * Read-only resource smoke test for a running Minecraft lobby's loopback URL.
 * Native commands are deliberately unavailable over HTTP: exercise those
 * through the real MCEF UI, not through Node fetch or an emulated cefQuery.
 *
 * node scripts/smoke_live_lobby.mjs http://127.0.0.1:<port>
 */
import assert from 'node:assert/strict';

const base = process.argv[2] ?? '';
if (!/^http:\/\/127\.0\.0\.1:\d{2,5}$/.test(base)) {
  console.error('Expected a running Minecraft UI asset origin (http://127.0.0.1:<port>)');
  process.exitCode = 2;
} else {
  const page = await fetch(base + '/', {signal: AbortSignal.timeout(6000)});
  assert.equal(page.status, 200, 'Bundled HTML must be available');
  assert.match(page.headers.get('content-security-policy') ?? '', /default-src 'self'/);
  const cookie = page.headers.get('set-cookie')?.split(';')[0] ?? '';
  assert.match(cookie, /^lm_ui=[A-Za-z0-9_-]+$/, 'Per-screen protected skin cookie');
  const html = await page.text();
  assert.match(html, /assets\/index-[^"]+\.js/);

  const skinWithoutCookie = await fetch(base + '/api/skin', {signal: AbortSignal.timeout(6000)});
  assert.equal(skinWithoutCookie.status, 403, 'Private skin requires the screen cookie');

  for (const endpoint of ['/api/state', '/api/perf']) {
    const response = await fetch(base + endpoint, {
      headers: {Cookie: cookie}, signal: AbortSignal.timeout(6000)
    });
    assert.equal(response.status, 404, endpoint + ' must not expose private state');
  }
  const obsoleteAction = await fetch(base + '/api/action', {
    method: 'POST', headers: {Cookie: cookie, 'Content-Type': 'application/json'},
    body: JSON.stringify({type:'exit'}), signal: AbortSignal.timeout(6000)
  });
  assert.equal(obsoleteAction.status, 405, 'HTTP action bridge must be removed');

  console.log('PASS: packaged HTML and CSP, protected skin, no HTTP commands/state/performance');
  console.log('Next: test native commands, settings, skin rendering and shutdown inside actual MCEF.');
}
