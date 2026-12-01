#!/usr/bin/env node
// Headless Chrome visual smoke test of the new launcher home screen.
// Runs in browser preview: no Tauri IPC, no Minecraft downloads.
import { spawn } from 'node:child_process';
import { mkdtemp, mkdir, readFile, rm, writeFile } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { join, resolve } from 'node:path';
import { setTimeout as sleep } from 'node:timers/promises';

const chromePath = process.env.CHROME_BINARY || '/opt/google/chrome/chrome';
const url = process.env.LUMINANTS_UI_URL || 'http://127.0.0.1:1421/';
const images = resolve('.qa/screenshots');
const profile = await mkdtemp(join(tmpdir(), 'luminants-ui-'));
const chrome = spawn(chromePath, [
  '--headless=new', '--disable-gpu', '--disable-dev-shm-usage',
  '--no-first-run', '--no-default-browser-check',
  '--remote-debugging-port=0', '--user-data-dir=' + profile, 'about:blank',
], { stdio: 'ignore' });

let socket;
let idCounter = 1;
const pending = new Map();
const exceptions = [];

async function waitForPort() {
  for (let i = 0; i < 75; i++) {
    if (chrome.exitCode !== null) throw new Error('Chrome exited during startup');
    try {
      const [port] = (await readFile(join(profile, 'DevToolsActivePort'), 'utf8')).split('\n');
      if (/^\d+$/.test(port)) return Number(port);
    } catch { /* browser starting */ }
    await sleep(100);
  }
  throw new Error('Chrome DevTools endpoint was not created');
}

function command(method, params = {}) {
  return new Promise((resolveValue, rejectValue) => {
    const id = idCounter++;
    const watchdog = setTimeout(() => {
      pending.delete(id);
      rejectValue(new Error(method + ' timed out'));
    }, 10000);
    pending.set(id, {
      resolve(value) { clearTimeout(watchdog); resolveValue(value); },
      reject(error) { clearTimeout(watchdog); rejectValue(error); },
    });
    socket.send(JSON.stringify({ id, method, params }));
  });
}

async function evaluate(expression) {
  const response = await command('Runtime.evaluate', { expression, returnByValue: true });
  if (response.exceptionDetails) throw new Error('Browser JS evaluation failed: ' + response.exceptionDetails.text);
  return response.result?.value;
}

async function waitForUi() {
  for (let i = 0; i < 60; i++) {
    if (await evaluate("!!(document.querySelector('.launcher-screen') && document.querySelector('.primary-button'))")) return;
    await sleep(100);
  }
  throw new Error('New home screen did not mount' + (exceptions.length ? ': ' + exceptions.join('; ') : ''));
}

async function inspect(width, height) {
  const result = await evaluate("(() => { const c = document.querySelector('.primary-button').getBoundingClientRect(); const m = document.querySelector('.diagnostics-button').getBoundingClientRect(); const l = document.querySelector('.identity-logo').getBoundingClientRect(); const bg = getComputedStyle(document.querySelector('.wallpaper')).backgroundImage; return { docW: document.documentElement.scrollWidth, docH: document.documentElement.scrollHeight, ctaX: c.x, ctaY: c.y, ctaW: c.width, ctaH: c.height, menuX: m.x, logoX: l.x, background: bg.includes('bg-'), text: document.querySelector('.primary-button').textContent.trim(), broken: [...document.querySelectorAll('img')].filter(x => !x.complete || !x.naturalWidth).length }; })()");
  if (result.docW > width + 1 || result.docH > height + 1 || result.broken || !result.background ||
      result.ctaX + result.ctaW > width || result.ctaY + result.ctaH > height || result.menuX >= result.ctaX ||
      result.logoX >= result.menuX || result.text !== 'УСТАНОВИТЬ') {
    throw new Error('Layout mismatch: ' + JSON.stringify(result));
  }
  const { data } = await command('Page.captureScreenshot', { format: 'png', captureBeyondViewport: false });
  await writeFile(join(images, 'home-' + width + 'x' + height + '.png'), Buffer.from(data, 'base64'));
  console.log('PASS home ' + width + 'x' + height + ', no overflow, images loaded, action visible');
}

async function inspectSocials() {
  const actual = await evaluate(`(() => {
    const elements = [...document.querySelectorAll('.social-links .social-link')];
    const links = elements.map(anchor => {
      const r = anchor.getBoundingClientRect();
      const icon = anchor.querySelector('img');
      return { name: anchor.getAttribute('aria-label'), url: anchor.href,
        target: anchor.target, rel: anchor.rel, loaded: icon?.complete && icon.naturalWidth > 0,
        top: r.top, bottom: r.bottom, right: r.right };
    });
    const close = document.querySelector('.window-actions button:last-child').getBoundingClientRect();
    const install = document.querySelector('.primary-button').getBoundingClientRect();
    return { links, gapTop: close.bottom, gapBottom: install.top, installRight: install.right };
  })()`);
  const destinations = [
    ['Telegram', 'https://t.me/arkfarin'],
    ['GitHub', 'https://github.com/arkfarin'],
    ['YouTube', 'https://www.youtube.com/@MrBeast'],
    ['Discord', 'https://discord.gg/mABggDeew'],
  ];
  if (actual.links.length !== destinations.length) throw new Error('Wrong social link count: ' + JSON.stringify(actual));
  for (const [index, [name, url]] of destinations.entries()) {
    const link = actual.links[index];
    if (link.name !== name || link.url !== url || link.target !== '_blank' ||
        !link.rel.includes('noopener') || !link.rel.includes('noreferrer') || !link.loaded ||
        Math.abs(link.right - actual.installRight) > 16 ||
        (index && link.top <= actual.links[index - 1].bottom)) {
      throw new Error('Invalid social button: ' + JSON.stringify(link));
    }
  }
  const first = actual.links[0];
  const last = actual.links.at(-1);
  const center = (first.top + last.bottom) / 2;
  if (first.top < actual.gapTop + 12 || last.bottom > actual.gapBottom - 12 ||
      Math.abs(center - (actual.gapTop + actual.gapBottom) / 2) > 24) {
    throw new Error('Social buttons overlap header or installation CTA: ' + JSON.stringify(actual));
  }
}

try {
  const port = await waitForPort();
  const pages = await (await fetch('http://127.0.0.1:' + port + '/json')).json();
  const page = pages.find(item => item.type === 'page');
  if (!page) throw new Error('Chrome page target not found');
  socket = new WebSocket(page.webSocketDebuggerUrl);
  await new Promise((resolveOpen, reject) => {
    socket.addEventListener('open', resolveOpen, { once: true });
    socket.addEventListener('error', reject, { once: true });
  });
  socket.addEventListener('message', event => {
    const packet = JSON.parse(event.data);
    if (packet.method === 'Runtime.exceptionThrown') exceptions.push(packet.params?.exceptionDetails?.exception?.description || packet.params?.exceptionDetails?.text || 'JS exception');
    if (!packet.id) return;
    const item = pending.get(packet.id);
    if (!item) return;
    pending.delete(packet.id);
    if (packet.error) item.reject(new Error(JSON.stringify(packet.error)));
    else item.resolve(packet.result);
  });
  await command('Page.enable');
  await command('Runtime.enable');
  await mkdir(images, { recursive: true });
  for (const [width, height] of [[1280, 760], [1200, 760], [900, 620]]) {
    await command('Emulation.setDeviceMetricsOverride', { width, height, deviceScaleFactor: 1, mobile: false });
    await command('Page.navigate', { url });
    await waitForUi();
    await inspect(width, height);
    await inspectSocials();
  }
  // Synthetic in-browser IPC checks; no game, Java or mod downloads.
  await command('Page.addScriptToEvaluateOnNewDocument', { source: "(() => {\n  window.isTauri = true;\n  let state = { status: 'NOT_INSTALLED', error: null, progress: null, settings: { installationDir: '/tmp/luminants-game', javaPath: null, memoryMb: 4096, width: 1280, height: 720, closeOnLaunch: false, fullscreen: false, jvmArgs: [], gameArgs: [] }, installedMods: [{ id: 'fabric-api', version: '0.1', installed: true }] };\n  let erased = false;\n  const callbacks = new Map(), listeners = new Map();\n  let counter = 0;\n  window.__fixtureCalls = [];\n  window.__fixtureLinks = [];\n  window.__setFixture = (status, progress = null) => {\n    erased = false;\n    state = { ...state, status, progress };\n    listeners.get('launcher-state')?.({ payload: state });\n  };\n  window.__closeRequest = () => listeners.get('launcher-close-requested')?.({ payload: null });\n  window.__deleteAllFiles = () => { erased = true; };\n  window.__TAURI_EVENT_PLUGIN_INTERNALS__ = { unregisterListener() {} };\n  window.__TAURI_INTERNALS__ = {\n    metadata: { currentWindow: { label: 'main' } },\n    transformCallback(callback) { const id = ++counter; callbacks.set(id, callback); return id; },\n    async invoke(command, args = {}) {\n      window.__fixtureCalls.push(command);\n      if (command === 'plugin:event|listen') { listeners.set(args.event, callbacks.get(args.handler)); return ++counter; }\n      if (command === 'plugin:event|unlisten') return null;\n      if (command === 'plugin:opener|open_url') { window.__fixtureLinks.push(args.url); return null; }\n      if (command === 'confirm_launcher_close' || command === 'dismiss_launcher_close') return null;\n      if (command === 'save_settings') { state = { ...state, settings: args.settings }; listeners.get('launcher-state')?.({ payload: state }); return state.settings; }\n      if (command === 'choose_installation_dir') return '/tmp/luminants-chosen';\n      if (command === 'open_installation_directory' || command === 'open_game_logs_directory') return null;\n      if (command === 'get_account_state') return { status: 'AUTHENTICATED', nickname: 'Fixture', uuid: '00000000-0000-0000-0000-000000000001', countryCode: 'KG', acceptedRulesVersion: '1', acceptedPrivacyVersion: '1' };\n      if (command === 'get_recent_game_log') return { text: 'stdout: smoke log\\n', truncated: false };\n      if (command === 'initialize_launcher') return state;\n      if (command === 'get_launcher_state') {\n        if (erased && state.status === 'PAUSED') state = { ...state, status: 'NOT_INSTALLED', progress: null };\n        return state;\n      }\n      if (command === 'start_installation') { state = { ...state, status: 'INSTALLING' }; return state; }\n      if (command === 'pause_download') { state = { ...state, status: 'PAUSING' }; return state; }\n      if (command === 'launch_minecraft') { state = { ...state, status: 'RUNNING' }; return state; }\n      if (command === 'stop_minecraft') { state = { ...state, status: 'READY' }; return state; }\n      throw new Error('Unexpected fixture command: ' + command);\n    },\n  };\n})()" });
  await command('Emulation.setDeviceMetricsOverride', { width: 1280, height: 760, deviceScaleFactor: 1, mobile: false });
  await command('Page.navigate', { url });
  await waitForUi();
  await sleep(120);
  await evaluate("document.querySelectorAll('.social-link').forEach(anchor => anchor.click())");
  await sleep(70);
  const opened = await evaluate('window.__fixtureLinks');
  if (JSON.stringify(opened) !== JSON.stringify([
    'https://t.me/arkfarin', 'https://github.com/arkfarin',
    'https://www.youtube.com/@MrBeast', 'https://discord.gg/mABggDeew',
  ])) throw new Error('Tauri opener links mismatch: ' + JSON.stringify(opened));
  console.log('PASS 4 external social links routed through Tauri opener');
  await evaluate("window.__setFixture('REPAIRING', { stage: 'Minecraft / Fabric', downloadedBytes: 52428800, totalBytes: 104857600, percent: 50, completedFiles: 5, totalFiles: 10, networkBytes: 0 })");
  await sleep(100);
  const checking = await evaluate("({ text: document.querySelector('.primary-button')?.textContent, disabled: document.querySelector('.primary-button')?.disabled, status: document.querySelector('.operation-status')?.textContent })");
  if (!checking.text.includes('ПРОВЕРКА') || checking.text.includes('50%') || !checking.disabled ||
      !checking.status.includes('загружаем только недостающее') || !checking.status.includes('5 / 10')) {
    throw new Error('Cached verification looks like a redownload: ' + JSON.stringify(checking));
  }
  console.log('PASS local file verification is visibly separate from downloading');
  await evaluate("window.__setFixture('REPAIRING', { stage: 'Minecraft / Fabric', downloadedBytes: 52428800, totalBytes: 104857600, percent: 50, completedFiles: 5, totalFiles: 10, networkBytes: 1024 })");
  await sleep(100);
  let button = await evaluate("({ text: document.querySelector('.primary-button')?.textContent, disabled: document.querySelector('.primary-button')?.disabled })");
  if (!button.text.includes('ПАУЗА') || !button.text.includes('50%') || !button.text.includes('50 МБ / 100 МБ') || button.disabled) {
    throw new Error('Wrong download button: ' + JSON.stringify(button));
  }
  await evaluate("document.querySelector('.primary-button').click()");
  await sleep(100);
  button = await evaluate("({ text: document.querySelector('.primary-button')?.textContent, disabled: document.querySelector('.primary-button')?.disabled, called: window.__fixtureCalls.includes('pause_download') })");
  if (!button.called || !button.text.includes('ПРИОСТАНОВКА') || !button.disabled) {
    throw new Error('PAUSING did not flow through IPC: ' + JSON.stringify(button));
  }
  await evaluate("window.__setFixture('PAUSED', { stage: 'Minecraft / Fabric', downloadedBytes: 52428800, totalBytes: 104857600, percent: 50 })");
  await sleep(110);
  button = await evaluate("({ text: document.querySelector('.primary-button')?.textContent, disabled: document.querySelector('.primary-button')?.disabled })");
  if (!button.text.includes('ПРОДОЛЖИТЬ') || button.disabled) throw new Error('Wrong paused UI: ' + JSON.stringify(button));
  const { data: pausedImage } = await command('Page.captureScreenshot', { format: 'png', captureBeyondViewport: false });
  await writeFile(join(images, 'home-paused-1280x760.png'), Buffer.from(pausedImage, 'base64'));
  await evaluate("window.__deleteAllFiles(); window.dispatchEvent(new Event('focus'))");
  await sleep(160);
  button = await evaluate("({ text: document.querySelector('.primary-button')?.textContent, disabled: document.querySelector('.primary-button')?.disabled })");
  if (!button.text.includes('УСТАНОВИТЬ') || button.disabled) throw new Error('Files deleted but resume still shown: ' + JSON.stringify(button));
  console.log('PASS synthetic pause + resume + deletion reconciliation');
  await evaluate("window.__setFixture('READY')");
  await sleep(100);
  button = await evaluate("({ text: document.querySelector('.primary-button')?.textContent.trim(), disabled: document.querySelector('.primary-button')?.disabled, controls: document.querySelectorAll('.window-actions button').length })");
  if (button.text !== 'ИГРАТЬ' || button.disabled || button.controls !== 3) throw new Error('Wrong ready UI: ' + JSON.stringify(button));

  await evaluate("document.querySelector('.window-actions button[aria-label=\"Настройки\"]').click()");
  await sleep(90);
  let panel = await evaluate(`(() => {
    const dialog = document.querySelector('dialog.launcher-panel');
    const rect = dialog?.getBoundingClientRect();
    return { open: dialog?.open, title: dialog?.querySelector('h2')?.textContent,
      memory: dialog?.querySelector('input[type=number]')?.value,
      advanced: !!dialog?.querySelector('details.settings-advanced'),
      fits: !!rect && rect.top >= 0 && rect.bottom <= innerHeight + 1 };
  })()`);
  if (!panel.open || panel.title !== 'Настройки' || panel.memory !== '4096' || !panel.advanced || !panel.fits) {
    throw new Error('Settings dialog mismatch: ' + JSON.stringify(panel));
  }
  const { data: settingsImage } = await command('Page.captureScreenshot', { format: 'png', captureBeyondViewport: false });
  await writeFile(join(images, 'settings-1280x760.png'), Buffer.from(settingsImage, 'base64'));
  await evaluate(`(() => {
    const input = document.querySelector('dialog.launcher-panel input[type=number]');
    const set = Object.getOwnPropertyDescriptor(HTMLInputElement.prototype, 'value').set;
    set.call(input, '6144'); input.dispatchEvent(new Event('input', { bubbles: true }));
    document.querySelector('dialog.launcher-panel .panel-footer button[type=submit]').click();
  })()`);
  await sleep(110);
  const saved = await evaluate("({ saved: window.__fixtureCalls.includes('save_settings'), memory: window.__TAURI_INTERNALS__ ? document.querySelector('dialog.launcher-panel input[type=number]')?.value : null })");
  if (!saved.saved) throw new Error('Settings save IPC was not invoked: ' + JSON.stringify(saved));
  console.log('PASS settings dialog and native save-settings IPC');

  await evaluate("document.querySelector('.diagnostics-button').click()");
  await sleep(90);
  panel = await evaluate(`(() => {
    const dialog = document.querySelector('dialog.launcher-panel');
    const rect = dialog?.getBoundingClientRect();
    return { open: dialog?.open, title: dialog?.querySelector('h2')?.textContent,
      console: !!dialog?.querySelector('.diagnostics-console'),
      copyButton: !!dialog?.querySelector('.diagnostics-controls button'),
      fits: !!rect && rect.top >= 0 && rect.bottom <= innerHeight + 1 };
  })()`);
  if (!panel.open || panel.title !== 'Диагностика' || !panel.console || !panel.copyButton || !panel.fits) {
    throw new Error('Resources dialog mismatch: ' + JSON.stringify(panel));
  }
  const { data: resourcesImage } = await command('Page.captureScreenshot', { format: 'png', captureBeyondViewport: false });
  await writeFile(join(images, 'diagnostics-1280x760.png'), Buffer.from(resourcesImage, 'base64'));
  await evaluate("document.querySelector('dialog.launcher-panel .panel-close').click()");
  await sleep(80);
  console.log('PASS adjacent diagnostics console and copy controls');

  await evaluate("document.querySelector('.primary-button').click()");
  await sleep(100);
  button = await evaluate("({ text: document.querySelector('.primary-button')?.textContent.trim(), disabled: document.querySelector('.primary-button')?.disabled, called: window.__fixtureCalls.includes('launch_minecraft') })");
  if (button.text !== 'ЗАКРЫТЬ' || button.disabled || !button.called) throw new Error('Wrong running UI: ' + JSON.stringify(button));
  console.log('PASS READY directly launches through IPC');
  await evaluate('window.__closeRequest()');
  await sleep(90);
  const closeDialog = await evaluate("({ open: document.querySelector('.launcher-close-dialog')?.open, text: document.querySelector('.launcher-close-dialog')?.textContent, buttons: document.querySelectorAll('.launcher-close-dialog .panel-footer button').length })");
  if (!closeDialog.open || !closeDialog.text.includes('Minecraft ещё работает') || closeDialog.buttons !== 1) {
    throw new Error('Running Minecraft close dialog is missing: ' + JSON.stringify(closeDialog));
  }
  const { data: closeImage } = await command('Page.captureScreenshot', { format: 'png', captureBeyondViewport: false });
  await writeFile(join(images, 'close-game-1280x760.png'), Buffer.from(closeImage, 'base64'));
  await evaluate("document.querySelector('.launcher-close-dialog .panel-close').click()");
  await sleep(80);
  if (!await evaluate("window.__fixtureCalls.includes('dismiss_launcher_close') && !document.querySelector('.launcher-close-dialog')")) {
    throw new Error('Cancelling the close dialog did not release native prompt state');
  }
  await evaluate('window.__closeRequest()');
  await sleep(70);
  await evaluate("document.querySelector('.launcher-close-dialog__confirm').dispatchEvent(new PointerEvent('pointerdown', { bubbles: true, button: 0 }))");
  await sleep(100);
  await evaluate("document.querySelector('.launcher-close-dialog__confirm').dispatchEvent(new PointerEvent('pointerup', { bubbles: true, button: 0 }))");
  await sleep(320);
  if (await evaluate("window.__fixtureCalls.includes('confirm_launcher_close')")) throw new Error('Brief press closed Minecraft');
  await evaluate("document.querySelector('.launcher-close-dialog__confirm').dispatchEvent(new PointerEvent('pointerdown', { bubbles: true, button: 0 }))");
  await sleep(370);
  if (!await evaluate("window.__fixtureCalls.includes('confirm_launcher_close')")) throw new Error('300ms hold did not invoke native close');
  console.log('PASS native close prompt with a single 300ms hold-to-confirm button');
  if (exceptions.length) throw new Error('Browser JS exceptions: ' + exceptions.join('; '));
  console.log('PASS all home screen checks');
} catch (error) {
  console.error('FAIL UI smoke: ' + error.message);
  process.exitCode = 1;
} finally {
  if (socket) socket.close();
  chrome.kill('SIGTERM');
  await rm(profile, { recursive: true, force: true, maxRetries: 4, retryDelay: 100 });
}
