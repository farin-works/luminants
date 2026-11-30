/**
 * Live negative-auth verification against the installed Go backend. Uses no
 * launcher secrets, joins no queue, and cannot create a Luminants session.
 *
 * node scripts/smoke_backend.mjs
 */
import assert from 'node:assert/strict';

const endpoint = process.env.LUMINANTS_SMOKE_WS ?? 'ws://127.0.0.1:8080/v1/realtime';
const socket = new WebSocket(endpoint);
let sequence = 0;
const pending = [];
const timeout = setTimeout(() => {
  socket.close();
  console.error('Backend WebSocket smoke: timed out');
  process.exitCode = 1;
}, 20000);
timeout.unref();

socket.addEventListener('message', event => {
  let response;
  try { response = JSON.parse(event.data); } catch { return; }
  if (response.type === 'auth.authenticated' || response.type === 'auth.resumed') {
    console.error('Backend accepted invalid proof');
    process.exitCode = 1;
    socket.close();
    return;
  }
  const index = pending.findIndex(item => item.type === response.type);
  if (index !== -1) pending.splice(index, 1)[0].resolve(response);
});

function waitFor(type) {
  return new Promise((resolve, reject) => {
    const item = {type, resolve};
    pending.push(item);
    setTimeout(() => {
      const index = pending.indexOf(item);
      if (index !== -1) {
        pending.splice(index, 1);
        reject(new Error('Timed out awaiting backend ' + type));
      }
    }, 12000).unref();
  });
}

function send(type, data) {
  socket.send(JSON.stringify({
    v: 1,
    type,
    requestId: 'local-smoke-' + (++sequence),
    data
  }));
}

try {
  await new Promise((resolve, reject) => {
    socket.addEventListener('open', resolve, {once: true});
    socket.addEventListener('error', () => reject(new Error('Backend WebSocket unavailable')), {once: true});
  });
  const challengeResponse = waitFor('auth.challenge');
  send('auth.challenge', {username: 'LuminantsSmokeQA'});
  const challenge = (await challengeResponse).data;
  assert.match(challenge.challenge_id, /^[0-9a-f]{40}$/);
  assert.equal(challenge.challenge_id, challenge.server_id);
  const invalidProof = waitFor('error');
  send('auth.verify', {challengeId: 'not-a-valid-challenge'});
  const rejection = (await invalidProof).data;
  assert.equal(rejection.code, 'REQUEST_FAILED');
  const invalidResume = waitFor('error');
  send('auth.resume', {token: 'invalid'});
  assert.equal((await invalidResume).data.code, 'REQUEST_FAILED');
  console.log('PASS: backend challenge issued, invalid identity and resume rejected, no queue request sent');
} catch (error) {
  console.error('FAIL: ' + error.message);
  process.exitCode = 1;
} finally {
  clearTimeout(timeout);
  socket.close();
}
