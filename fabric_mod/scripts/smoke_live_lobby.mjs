/**
 * Live, non-destructive test of the local Java<->React bridge inside the
 * already-running Minecraft client. No Ely.by tokens, password or username
 * are requested or logged. Restores the initial selected mode and tab.
 *
 * node scripts/smoke_live_lobby.mjs http://127.0.0.1:<native-ui-port>
 */
import assert from 'node:assert/strict';

const base = process.argv[2] ?? '';
if (!/^http:\/\/127\.0\.0\.1:\d{2,5}$/.test(base)) {
  console.error('Expected the running Minecraft native UI origin (http://127.0.0.1:<port>)');
  process.exitCode = 2;
} else {
  const client = new AbortController();
  const cookieResponse = await fetch(base + '/', {signal: AbortSignal.timeout(6000)});
  assert.equal(cookieResponse.status, 200, 'Native UI must serve its bundled HTML');
  const cookie = cookieResponse.headers.get('set-cookie')?.split(';')[0];
  assert.match(cookie ?? '', /^lm_ui=[A-Za-z0-9_-]+$/, 'Missing per-screen session cookie');

  const headers = {Cookie: cookie, Origin: base};
  let actionToken;
  const state = async () => {
    const response = await fetch(base + '/api/state', {
      headers, signal: AbortSignal.timeout(6000), cache: 'no-store'
    });
    assert.equal(response.status, 200);
    actionToken = response.headers.get('X-Luminants-Action-Token');
    assert.match(actionToken ?? '', /^[A-Za-z0-9_-]{43}$/, 'Missing protected action CSRF token');
    return response.json();
  };
  const action = async (data, status = 200, missingOrigin = false) => {
    if (!actionToken) await state();
    const actionHeaders = {...headers, 'Content-Type': 'application/json', 'X-Luminants-Action-Token': actionToken};
    if (missingOrigin) delete actionHeaders.Origin;
    const response = await fetch(base + '/api/action', {
      method: 'POST',
      headers: actionHeaders,
      body: JSON.stringify(data), signal: AbortSignal.timeout(6000)
    });
    assert.equal(response.status, status, data.type + ' HTTP status');
    return response;
  };

  const before = await state();
  let error;
  try {
    assert.equal(before.phase, 'READY', 'Real Ely.by verification must finish before this test');
    assert.equal(before.connection, 'CONNECTED');
    assert.equal(before.authenticated, true);
    assert.equal(before.backendAvailable, true);
    assert.ok(before.profile?.nickname, 'Backend profile must be loaded');
    assert.equal(before.ratingsStatus, 'READY');
    assert.equal(before.modes?.items?.length, 5);
    assert.doesNotMatch(JSON.stringify(before), /access[_Tt]oken|session[Tt]oken|Bearer\s/i);

    const modes = ['vanilla_end_game', 'sumo', 'boxing', 'uhc', 'pot_nodebuff'];
    for (const mode of modes) {
      await action({type: 'setMode', mode});
      const next = await state();
      assert.equal(next.selectedMode, mode);
      assert.equal(next.currentRating?.modeId, mode);
      assert.equal(next.authenticated, true);
    }

    await action({type: 'setTab', tab: 'PROFILE'});
    assert.equal((await state()).selectedTab, 'PROFILE');
    await action({type: 'setTab', tab: 'LEADERBOARD'});
    assert.equal((await state()).selectedTab, 'LEADERBOARD');
    await action({type: 'setTab', tab: 'HISTORY'});
    assert.equal((await state()).selectedTab, 'HISTORY');
    // MCEF Chromium can omit Origin on same-origin POST. Its per-screen
    // HttpOnly cookie and action CSRF token must still allow navigation.
    await action({type: 'setTab', tab: 'SETTINGS'}, 200, true);
    assert.equal((await state()).selectedTab, 'SETTINGS');

    await action({type: 'queue.join', modeId: 'sumo'}, 400);
    await action({type: 'match.found', opponent: 'Fixture'}, 400);

    const skin = await fetch(base + '/api/skin', {
      headers, signal: AbortSignal.timeout(9000)
    });
    assert.equal(skin.status, 200, 'Verified Ely.by skin fetch');
    assert.equal(skin.headers.get('content-type'), 'image/png');
    const png = new Uint8Array(await skin.arrayBuffer());
    assert.deepEqual(Array.from(png.slice(0, 8)), [137, 80, 78, 71, 13, 10, 26, 10]);
    console.log('PASS: real Ely.by READY, backend snapshot, five modes, three tabs, live skin, queue/match actions rejected');
  } catch (failure) {
    error = failure;
  } finally {
    // Leave the player's locally persisted selections exactly as they were.
    if (before.selectedMode) {
      await action({type: 'setMode', mode: before.selectedMode}).catch(() => {});
    }
    if (before.selectedTab) {
      await action({type: 'setTab', tab: before.selectedTab}).catch(() => {});
    }
  }
  if (error) throw error;
}
