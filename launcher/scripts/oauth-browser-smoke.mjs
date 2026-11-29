#!/usr/bin/env node
// Synthetic local-only test of the actual Rust BrowserPage HTTP renderer.
// Run from any directory with Node 22+, Chrome and cached Rust dependencies:
// node scripts/oauth-browser-smoke.mjs
import { spawn, execFileSync } from 'node:child_process';
import { once } from 'node:events';
import { mkdtemp, mkdir, readFile, rm, writeFile, cp } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { dirname, join, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';
import { setTimeout as sleep } from 'node:timers/promises';
import assert from 'node:assert/strict';

const root = resolve(dirname(fileURLToPath(import.meta.url)), '..');
const temp = await mkdtemp(join(tmpdir(), 'luminants-oauth-browser-'));
const profile = join(temp, 'chrome');
const shots = join(root, '.qa/screenshots');
const fixtureDir = join(temp, 'src-tauri');
let chrome, fixture, socket;
const pending = new Map();
let nextId = 0;
const exceptions = [], requests = [];

function command(method, params = {}) {
  return new Promise((resolveValue, rejectValue) => {
    const id = ++nextId;
    const timeout = setTimeout(() => {
      pending.delete(id);
      rejectValue(new Error(method + ' timed out'));
    }, 10000);
    pending.set(id, {
      resolve(value) { clearTimeout(timeout); resolveValue(value); },
      reject(error) { clearTimeout(timeout); rejectValue(error); },
    });
    socket.send(JSON.stringify({ id, method, params }));
  });
}

async function evaluate(expression) {
  const result = await command('Runtime.evaluate', { expression, returnByValue: true });
  assert(!result.exceptionDetails, 'Browser evaluation failed: ' + result.exceptionDetails?.text);
  return result.result.value;
}

async function until(fn, label) {
  for (let i = 0; i < 100; i++) {
    const value = await fn();
    if (value) return value;
    await sleep(100);
  }
  throw new Error('Timed out: ' + label);
}

async function stop(child) {
  if (!child || child.exitCode !== null || child.signalCode !== null) return;
  const closed = once(child, 'exit');
  child.kill('SIGTERM');
  await Promise.race([closed, sleep(2000)]);
  if (child.exitCode === null && child.signalCode === null) child.kill('SIGKILL');
}

async function buildFixture() {
  // Compile the checked-in renderer verbatim; avoid a second HTML implementation
  // that could pass even when the real callback breaks. No Tauri or auth calls.
  const auth = await readFile(join(root, 'src-tauri/src/auth.rs'), 'utf8');
  const start = auth.indexOf('struct BrowserPage {');
  const end = auth.indexOf('\nfn callback_request(', start);
  assert(start >= 0 && end > start, 'BrowserPage boundaries changed; update fixture extraction');
  const nonce = auth.match(/fn random_verifier\(\) -> String \{[\s\S]*?\n\}/)?.[0];
  assert(nonce, 'random_verifier definition changed');
  await mkdir(join(fixtureDir, 'src'), { recursive: true });
  // Preserve relative include_str! paths of the production renderer.
  await cp(join(root, 'src/assets'), join(temp, 'src/assets'), { recursive: true });
  await writeFile(join(fixtureDir, 'Cargo.toml'), [
    '[package]', 'name = "oauth-browser-fixture"', 'version = "0.0.0"', 'edition = "2021"',
    '[dependencies]', 'serde_json = "1"', 'rand = "0.8"', 'base64 = "0.22"', '',
  ].join('\n'));
  const harness = [
    'use std::{io::{self, Read, Write}, net::{TcpListener, TcpStream}, time::Duration};',
    'use serde_json::json;',
    'use base64::{engine::general_purpose::URL_SAFE_NO_PAD, Engine};',
    'use rand::RngCore;',
    'struct Account { username: String, uuid: String, xuid: Option<String> }',
    '#[allow(dead_code)] struct Session { account: Account, token: String, refresh_token: Option<String> }',
    nonce,
    auth.slice(start, end),
    'fn main() {',
    '  let scenario = std::env::args().nth(1).unwrap();',
    '  let listener = TcpListener::bind(("127.0.0.1", 0)).unwrap();',
    '  println!("{}", listener.local_addr().unwrap().port());',
    '  io::stdout().flush().unwrap();',
    '  let (mut stream, _) = listener.accept().unwrap();',
    '  stream.set_read_timeout(Some(Duration::from_secs(10))).unwrap();',
    '  let mut request = Vec::new();',
    '  while !request.ends_with(b"\\r\\n\\r\\n") {',
    '    let mut byte = [0]; stream.read_exact(&mut byte).unwrap(); request.push(byte[0]);',
    '    assert!(request.len() < 16384);',
    '  }',
    '  let page = BrowserPage::start(stream);',
    '  let mut signal = String::new();',
    '  io::stdin().read_line(&mut signal).unwrap();',
    '  assert_eq!(signal.trim(), "finish");',
    '  let session = Session { account: Account {',
    '    username: if scenario == "escaped" { "</script><script>window.injected=true</script>&".into() } else { "JavaTester".into() },',
    '    uuid: "0123456789abcdef0123456789abcdef".into(),',
    '    xuid: if scenario == "missing-xuid" { None } else { Some("2535401234567890".into()) },',
    '  }, token: "SYNTHETIC_ACCESS_TOKEN".into(), refresh_token: Some("SYNTHETIC_REFRESH_TOKEN".into()) };',
    '  match scenario.as_str() {',
    '    "success" | "missing-xuid" | "escaped" => page.finish(Ok(&session)),',
    '    "no-license" => page.finish(Err("This Microsoft account does not have Minecraft Java Edition ownership")),',
    '    "no-profile" => page.finish(Err("Minecraft profile not found")),',
    '    "registration" => page.finish(Err("AADSTS7000218: Microsoft requires a client secret for this registration")),',
    '    "app-not-approved" => page.finish(Err("Minecraft Services rejected the Luminants Client ID (HTTP 403: Invalid app registration)")),',
    '    "suspended" => page.finish(Err("Minecraft Services reported ACCOUNT_SUSPENDED (HTTP 403)")),',
    '    "cancelled" => page.finish(Err("access_denied")),',
    '    "failure" => page.finish(Err("SYNTHETIC_PROVIDER_ERROR")),',
    '    _ => panic!("unknown scenario"),',
    '  }',
    '}',
  ].join('\n');
  await writeFile(join(fixtureDir, 'src/main.rs'), harness);
  execFileSync('cargo', ['build', '--offline', '--quiet'], {
    cwd: fixtureDir, stdio: 'inherit', timeout: 120000,
  });
  return join(fixtureDir, 'target/debug/oauth-browser-fixture' + (process.platform === 'win32' ? '.exe' : ''));
}

async function inspect(state, width, height, scenario, port) {
  const view = await evaluate("(() => { const q = id => document.getElementById(id); const box = q('result').getBoundingClientRect(); const p = q('profile'); const values = ['nickname','uuid','xuid'].map(id => q(id).textContent); return { state: q('result').dataset.result, title: q('title').textContent, badge: q('badge').textContent, description: q('description').textContent, profile: !p.hidden && getComputedStyle(p).display !== 'none', values, license: p.textContent.includes('Minecraft Java Edition · подтверждена'), left: box.left, right: box.right, top: box.top, bottom: box.bottom, scrollWidth: document.documentElement.scrollWidth, scrollHeight: document.documentElement.scrollHeight, url: location.href, logo: !!document.querySelector('.brand svg'), style: getComputedStyle(q('result')).backgroundImage, html: document.documentElement.outerHTML, injected: !!window.injected, ready: document.readyState }; })()");
  assert.equal(view.state, state);
  assert.equal(view.url, 'http://127.0.0.1:' + port + '/microsoft/callback', 'callback query was not removed');
  assert(view.logo, 'brand SVG missing');
  assert(view.style.includes('gradient'), 'CSS is not applied');
  assert(view.scrollWidth <= width + 1 && view.left >= 0 && view.right <= width + 1, 'horizontal overflow');
  assert(view.top >= 0 && view.bottom <= view.scrollHeight + 1, 'content clipped vertically');
  if (view.bottom > height + 1) {
    // Short displays may scroll, but must keep all content reachable.
    assert(view.scrollHeight > height, 'content extends beyond viewport without scroll');
  }
  assert(!view.injected && !/SYNTHETIC_(ACCESS_TOKEN|REFRESH_TOKEN|AUTH_CODE|STATE|PROVIDER_ERROR)/.test(view.html), 'synthetic sensitive input escaped into DOM');
  if (state === 'checking') {
    assert.equal(view.ready, 'loading', 'initial state did not render during streaming');
    assert.equal(view.profile, false);
    assert.match(view.badge, /ПРОВЕРКА/);
  } else if (state === 'success') {
    assert.equal(view.profile, true);
    assert.match(view.title, /Вход выполнен/);
    assert(view.license);
    assert.deepEqual(view.values, [
      scenario === 'escaped' ? '</script><script>window.injected=true</script>&' : 'JavaTester',
      '0123456789abcdef0123456789abcdef',
      scenario === 'missing-xuid' ? 'Не предоставлен Xbox Live' : '2535401234567890',
    ]);
  } else {
    assert.equal(view.profile, false);
    const titles = {
      'no-license': /Нет лицензии Java Edition/,
      'no-profile': /Профиль Java не найден/,
      'registration': /Не настроена регистрация Microsoft/,
      'app-not-approved': /Доступ Luminants к Minecraft Services отклонён/,
      'suspended': /Minecraft ограничил доступ аккаунта/,
      'cancelled': /Вход отменён/,
      'failure': /Не удалось завершить вход/,
    };
    assert.match(view.title, titles[scenario]);
    assert.deepEqual(view.values, ['', '', '']);
  }
  return view;
}

async function screenshot(name) {
  const { data } = await command('Page.captureScreenshot', { format: 'png', captureBeyondViewport: false });
  await writeFile(join(shots, 'oauth-' + name + '.png'), Buffer.from(data, 'base64'));
}

try {
  const binary = await buildFixture();
  await mkdir(shots, { recursive: true });
  chrome = spawn(process.env.CHROME_BINARY || '/opt/google/chrome/chrome', [
    '--headless=new', '--disable-gpu', '--disable-extensions', '--disable-dev-shm-usage', '--no-first-run',
    '--no-default-browser-check', '--remote-debugging-port=0', '--user-data-dir=' + profile,
    'about:blank',
  ], { stdio: 'ignore' });
  let startupError;
  chrome.on('error', error => { startupError = error; });
  const port = await until(async () => {
    if (startupError) throw startupError;
    if (chrome.exitCode !== null) throw new Error('Chrome exited during startup');
    try {
      const [value] = (await readFile(join(profile, 'DevToolsActivePort'), 'utf8')).split('\n');
      return /^\d+$/.test(value) ? Number(value) : null;
    } catch { return null; }
  }, 'Chrome DevTools port');
  const targets = await (await fetch('http://127.0.0.1:' + port + '/json')).json();
  socket = new WebSocket(targets.find(target => target.type === 'page').webSocketDebuggerUrl);
  await new Promise((resolveOpen, rejectOpen) => {
    socket.addEventListener('open', resolveOpen, { once: true });
    socket.addEventListener('error', rejectOpen, { once: true });
  });
  socket.addEventListener('message', event => {
    const packet = JSON.parse(event.data);
    if (packet.method === 'Runtime.exceptionThrown') exceptions.push(packet.params.exceptionDetails.text);
    if (packet.method === 'Network.requestWillBeSent') requests.push(packet.params.request.url);
    if (packet.method === 'Log.entryAdded' && packet.params.entry.source === 'security' && packet.params.entry.level === 'error') {
      exceptions.push(packet.params.entry.text);
    }
    if (!packet.id) return;
    const item = pending.get(packet.id);
    if (!item) return;
    pending.delete(packet.id);
    if (packet.error) item.reject(new Error(packet.error.message));
    else item.resolve(packet.result);
  });
  await command('Page.enable');
  await command('Runtime.enable');
  await command('Network.enable');
  await command('Log.enable');
  const scenarios = [
    ['success', 1280, 760], ['success', 390, 844], ['success', 320, 568],
    ['no-license', 1280, 760], ['no-license', 390, 844],
    ['missing-xuid', 390, 844], ['no-profile', 390, 844],
    ['cancelled', 390, 844], ['failure', 390, 844], ['registration', 390, 844],
    ['app-not-approved', 1280, 760], ['app-not-approved', 390, 844],
    ['suspended', 390, 844], ['escaped', 390, 844],
  ];
  for (const [scenario, width, height] of scenarios) {
    fixture = spawn(binary, [scenario], { stdio: ['pipe', 'pipe', 'inherit'] });
    let output = '';
    fixture.stdout.on('data', chunk => { output += chunk.toString(); });
    const fixturePort = await until(() => /^\d+\n/.test(output) && Number(output.trim()), 'fixture port');
    await command('Emulation.setDeviceMetricsOverride', { width, height, deviceScaleFactor: 1, mobile: false });
    const navigation = await command('Page.navigate', { url: 'http://127.0.0.1:' + fixturePort + '/microsoft/callback?code=SYNTHETIC_AUTH_CODE&state=SYNTHETIC_STATE' });
    assert(!navigation.errorText, navigation.errorText);
    await until(() => evaluate("document.getElementById('result')?.dataset.result === 'checking' && !location.search"), 'streamed checking UI');
    await inspect('checking', width, height, scenario, fixturePort);
    if (scenario === 'success' && width !== 320) await screenshot('checking-' + width + 'x' + height);
    fixture.stdin.end('finish\n');
    const state = ['success', 'missing-xuid', 'escaped'].includes(scenario) ? 'success' : 'error';
    await until(() => evaluate("document.getElementById('result')?.dataset.result === '" + state + "' && document.readyState === 'complete'"), 'final UI: ' + scenario);
    const view = await inspect(state, width, height, scenario, fixturePort);
    if (scenario !== 'escaped') await screenshot(scenario + '-' + width + 'x' + height);
    if (fixture.exitCode === null) await once(fixture, 'exit');
    assert.equal(fixture.exitCode, 0);
    fixture = null;
    console.log('PASS ' + scenario + ' ' + width + 'x' + height + ': streamed result, clean URL, visible state, no horizontal overflow; content ' + view.scrollHeight + 'px');
  }
  assert.deepEqual(exceptions, [], 'Browser runtime or CSP errors');
  // Chrome may inject bundled chrome-extension:// scripts even with a fresh
  // profile; those are browser-internal resources, not network requests made
  // by the OAuth result page. Reject all non-loopback HTTP(S) traffic.
  const externalNetwork = requests.filter(url => /^https?:\/\//.test(url) && !url.startsWith('http://127.0.0.1:'));
  assert.deepEqual(externalNetwork, [], 'Unexpected external HTTP(S) browser request');
  console.log('PASS all ' + scenarios.length + ' OAuth browser scenarios; screenshots in .qa/screenshots/oauth-*.png');
} catch (error) {
  console.error('FAIL OAuth browser smoke:', error.message);
  process.exitCode = 1;
} finally {
  if (socket) socket.close();
  await stop(fixture);
  await stop(chrome);
  await rm(temp, { recursive: true, force: true, maxRetries: 4, retryDelay: 100 });
}
