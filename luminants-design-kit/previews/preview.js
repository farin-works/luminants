/* Fixture-only Luminants composition study. No network requests, no timer, no game API. */
(() => {
  'use strict';

  const modes = [
    { id: 'boxing', title: 'BOXING', subtitle: 'БОКС · ДО 100 ПОПАДАНИЙ', short: 'Boxing', desc: 'Точная дистанция, ритм и контроль. Каждый удар приближает к победе.', elo: 1534, wins: 24, tier: 'Дуэлянт', tierColor: 'var(--lm-tier-duelist)', format: 'BO1 · 100 попаданий' },
    { id: 'sumo', title: 'SUMO', subtitle: 'СУМО · ДО ТРЁХ ПОБЕД', short: 'Sumo', desc: 'Один неверный шаг — и арена остаётся за соперником. Держи линию.', elo: 1086, wins: 9, tier: 'Дебютант', tierColor: 'var(--lm-tier-debutant)', format: 'BO5 · До трёх побед' },
    { id: 'uhc', title: 'UHC', subtitle: 'ВЫЖИВАНИЕ · ОДНА ДУЭЛЬ', short: 'UHC', desc: 'Дефицит ресурсов, мгновенные решения и никакой естественной регенерации.', elo: 1360, wins: 16, tier: 'Претендент', tierColor: 'var(--lm-tier-contender)', format: 'BO1 · Без естественной регенерации' },
    { id: 'pot', title: 'NO DEBUFF', subtitle: 'ЗЕЛЬЯ · ДВЕ ПОБЕДЫ', short: 'Pot / NoDebuff', desc: 'Темп, ресурсы и серия точных решений в ближнем бою.', elo: 1248, wins: 11, tier: 'Аспирант', tierColor: 'var(--lm-tier-aspirant)', format: 'BO3 · До двух побед' },
    { id: 'end', title: 'END GAME', subtitle: 'КЛАССИКА · ПОЛНОЕ СНАРЯЖЕНИЕ', short: 'Vanilla End Game', desc: 'Используй всё, что позволяет классическое выживание, в решающей дуэли.', elo: 962, wins: 4, tier: 'Курсант I', tierColor: 'var(--lm-tier-cadet-i)', format: 'BO1 · Полное снаряжение' },
  ];
  const scenarios = new Set(['lobby', 'modes', 'queue', 'match', 'career', 'leaderboard', 'settings', 'reconnect', 'hud', 'result', 'longname', 'error', 'empty']);
  const el = id => document.getElementById(id);
  const fixtureName = 'ARK / DEMO';
  const longFixtureName = 'THE_LONGEST_POSSIBLE_FICTIONAL_PLAYER_NAME_2026';
  const modeOptions = el('mode-options');
  const selection = el('scenario');
  const matchDialog = el('match-dialog');
  const settingsDialog = el('settings-dialog');
  let selectedMode = modes[0];
  let queued = false;
  let currentScenario = 'lobby';
  let originFocus = null;

  function say(message) { el('announcement').textContent = message; }

  function returnFocus() {
    const target = originFocus;
    originFocus = null;
    if (target && target.isConnected && !target.closest('[hidden]')) target.focus({ preventScroll: true });
    else el('scenario').focus({ preventScroll: true });
  }

  function openDialog(dialog, trigger) {
    originFocus = trigger || document.activeElement;
    if (!dialog.open) dialog.showModal();
    const first = dialog.querySelector('button:not([disabled])');
    if (first) first.focus({ preventScroll: true });
  }

  function closeDialog(dialog) {
    if (dialog.open) dialog.close();
    returnFocus();
  }

  function renderModeOptions() {
    modeOptions.replaceChildren();
    for (const mode of modes) {
      const button = document.createElement('button');
      button.type = 'button';
      button.className = 'mode-option';
      button.dataset.mode = mode.id;
      button.setAttribute('aria-pressed', String(mode.id === selectedMode.id));
      const left = document.createElement('span');
      const title = document.createElement('strong');
      title.textContent = mode.short;
      const sub = document.createElement('small');
      sub.textContent = mode.format;
      left.append(title, sub);
      const rank = document.createElement('span');
      rank.className = 'mode-tier';
      rank.textContent = `${mode.elo} Elo`;
      button.append(left, rank);
      button.addEventListener('click', () => {
        setMode(mode);
        showScenario('lobby');
        el('mode-selector').focus({ preventScroll: true });
        say(`Выбран режим ${mode.short}. Рейтинг ${mode.elo} Elo, условные данные.`);
      });
      modeOptions.append(button);
    }
  }

  function setMode(mode) {
    selectedMode = mode;
    document.body.dataset.titleSize = mode.title.length >= 8 ? 'compact' : 'normal';
    const title = el('mode-title');
    if (!window.matchMedia('(prefers-reduced-motion: reduce)').matches && document.body.dataset.motion !== 'off') {
      title.classList.add('title-exit');
      // Input is never blocked; incoming mode contents replace in the same event turn.
      requestAnimationFrame(() => title.classList.remove('title-exit'));
    }
    title.textContent = mode.title;
    el('mode-subtitle').textContent = mode.subtitle;
    el('mode-description').textContent = mode.desc;
    el('profile-mode').textContent = mode.short;
    el('profile-elo').textContent = String(mode.elo);
    el('profile-wins').textContent = String(mode.wins);
    el('rank-name').textContent = mode.tier;
    el('rank-elo').textContent = `${mode.elo} Elo`;
    document.querySelector('.rank-bar').style.background = mode.tierColor;
    renderModeOptions();
  }

  function closePanels() {
    el('mode-panel').hidden = true;
    el('content-drawer').hidden = true;
    el('mode-selector').setAttribute('aria-expanded', 'false');
    el('hud-layout').hidden = true;
    el('result-layout').hidden = true;
    el('blocking-state').hidden = true;
    if (matchDialog.open) matchDialog.close();
    if (settingsDialog.open) settingsDialog.close();
  }

  function setDrawer(kicker, title, html) {
    el('drawer-kicker').textContent = kicker;
    el('drawer-title').textContent = title;
    // HTML is fixed source-controlled fictional fixture markup; user input is never interpolated.
    el('drawer-body').innerHTML = html;
    el('content-drawer').hidden = false;
  }

  const compactQueue = () => queued
    ? '<p class="drawer-footnote"><strong>Поиск идёт · 00:42</strong><br>Условная демонстрация очереди. Таймер фиксирован; данные не обновляются.</p>'
    : '';

  function renderDrawer(scenario) {
    if (scenario === 'career') {
      setDrawer('Карьера / вымышленные данные', 'История дуэлей', `
        <div class="metric-strip"><div><span>Матчи</span><strong>38</strong></div><div><span>Победы</span><strong>24</strong></div><div><span>Рейтинг</span><strong>${selectedMode.elo}</strong></div></div>
        <table class="drawer-table"><thead><tr><th>Режим</th><th>Результат</th><th>Elo</th></tr></thead>
        <tbody><tr><td>Boxing</td><td>Победа</td><td class="positive">+18</td></tr><tr><td>UHC</td><td>Поражение</td><td class="negative">−13</td></tr><tr><td>Sumo</td><td>Победа</td><td class="positive">+15</td></tr><tr><td>Pot / NoDebuff</td><td>Победа</td><td class="positive">+11</td></tr></tbody></table>
        <p class="drawer-footnote">Все строки — статический сценарий дизайна. Данные не поступают от backend, а результаты не проверены.</p>${compactQueue()}`);
    } else if (scenario === 'leaderboard') {
      setDrawer('Рейтинг / вымышленные данные', 'Таблица игроков', `
        <div class="metric-strip"><div><span>Режим</span><strong>${selectedMode.short}</strong></div><div><span>Тир примера</span><strong>${selectedMode.tier}</strong></div><div><span>Ваш Elo</span><strong>${selectedMode.elo}</strong></div></div>
        <table class="drawer-table"><thead><tr><th>Место</th><th>Игрок / демо</th><th>Elo</th></tr></thead><tbody>
        <tr><td>1</td><td>VECTOR / EXAMPLE</td><td>2190</td></tr><tr><td>2</td><td>EMBER / EXAMPLE</td><td>2146</td></tr><tr><td>3</td><td>SHIFT / EXAMPLE</td><td>2103</td></tr><tr><td>—</td><td>ARK / DEMO</td><td>${selectedMode.elo}</td></tr></tbody></table>
        <p class="drawer-footnote">Таблица не является настоящим рейтингом. Статус «Люминант» не назначается по одному Elo: нужен также топ-1000 режима.</p>${compactQueue()}`);
    } else if (scenario === 'empty') {
      setDrawer('Отсутствие данных / условный сценарий', 'Профиль игрока', `
        <div class="empty-state"><div><strong>Данных пока нет</strong><p>История матчей появится после подтверждения сервером. До этого не показываем выдуманный Elo или результат.</p></div></div>
        <p class="drawer-footnote">Демонстрация пустого состояния. «—» означает неизвестное значение, а не ноль.</p>`);
    }
  }

  function updateNav(scenario) {
    const active = scenario === 'career' ? 'career' : scenario === 'leaderboard' ? 'leaderboard' : 'play';
    document.querySelectorAll('[data-nav]').forEach(button => {
      const selected = button.dataset.nav === active;
      button.classList.toggle('is-current', selected);
      if (selected) button.setAttribute('aria-current', 'page');
      else button.removeAttribute('aria-current');
    });
  }

  function showScenario(scenario, trigger = null) {
    if (!scenarios.has(scenario)) scenario = 'lobby';
    if (trigger) originFocus = trigger;
    currentScenario = scenario;
    if (scenario === 'queue') queued = true;
    else if (!['career', 'leaderboard'].includes(scenario)) queued = false;
    closePanels();
    document.body.dataset.view = scenario;
    selection.value = scenario;
    updateNav(scenario);
    const isQueue = queued;
    el('queue-action-label').textContent = isQueue ? 'Отменить поиск' : 'Найти матч';
    el('queue-time').hidden = !isQueue;
    el('action-note').textContent = isQueue
      ? 'Поиск в демонстрации · 00:42 — фиксированное значение, не живая очередь.'
      : 'Одиночная очередь. Без группы и приглашённых игроков.';
    el('footer-status').textContent = `${scenario.toUpperCase()} / ВЫМЫШЛЕННЫЙ СЦЕНАРИЙ`;
    el('network-label').textContent = scenario === 'error' ? 'Недоступно / демо' : 'Сеть / демо';
    const nickname = scenario === 'longname' ? longFixtureName : fixtureName;
    el('profile-nickname').textContent = nickname;
    el('header-nickname').textContent = nickname;

    if (scenario === 'modes') {
      el('mode-panel').hidden = false;
      el('mode-selector').setAttribute('aria-expanded', 'true');
      el('mode-close').focus({ preventScroll: true });
    } else if (['career', 'leaderboard', 'empty'].includes(scenario)) {
      renderDrawer(scenario);
      el('drawer-close').focus({ preventScroll: true });
    } else if (scenario === 'match') {
      openDialog(matchDialog, trigger || document.activeElement);
    } else if (scenario === 'settings') {
      openDialog(settingsDialog, trigger || document.activeElement);
    } else if (scenario === 'hud') {
      el('hud-layout').hidden = false;
    } else if (scenario === 'result') {
      el('result-layout').hidden = false;
    } else if (scenario === 'reconnect' || scenario === 'error') {
      const error = scenario === 'error';
      el('blocking-kicker').textContent = error ? 'Ошибка авторизации / пример' : 'Minecraft TCP / демонстрация';
      el('blocking-title').textContent = error ? 'Нужен повторный вход' : 'Соединение прервано';
      el('blocking-description').textContent = error
        ? 'Протокол или сессия недействительны. Автоматический бесконечный повтор не запускается; вернитесь в меню и проверьте подключение.'
        : 'Потеряно игровое соединение с сервером. Статус дуэли определяет backend; локальный экран не объявляет победителя.';
      el('blocking-state').hidden = false;
    } else if (scenario === 'longname') {
      el('hero-eyebrow').textContent = 'Проверка длинных имён / демо';
    }
    if (scenario !== 'longname') el('hero-eyebrow').textContent = 'Рейтинговая дуэль / пример';

    // Deep-linkable local fixture. No navigation, storage or live data requests.
    try {
      const next = new URL(location.href);
      next.searchParams.set('scenario', scenario);
      history.replaceState(null, '', next);
    } catch (_) { /* file:// environments may restrict history writes. */ }
    say(`Сценарий: ${selection.selectedOptions[0].textContent}. Все данные фиктивны.`);
  }

  document.addEventListener('click', event => {
    const target = event.target.closest('[data-scenario]');
    if (!target) return;
    event.preventDefault();
    showScenario(target.dataset.scenario, target);
  });
  selection.addEventListener('change', () => showScenario(selection.value, selection));
  el('mode-selector').addEventListener('click', event => showScenario('modes', event.currentTarget));
  el('mode-close').addEventListener('click', () => { showScenario('lobby'); el('mode-selector').focus(); });
  el('drawer-close').addEventListener('click', () => { showScenario(queued ? 'queue' : 'lobby'); el('scenario').focus(); });
  el('queue-action').addEventListener('click', event => {
    showScenario(queued ? 'lobby' : 'queue', event.currentTarget);
    event.currentTarget.focus({ preventScroll: true });
  });
  el('skin-toggle').addEventListener('click', () => {
    const skin = document.body.dataset.skin === 'dark' ? 'light' : 'dark';
    document.body.dataset.skin = skin;
    say(`Условная ${skin === 'light' ? 'светлая' : 'тёмная'} блочная модель. Скины игроков не загружены.`);
  });
  el('settings-open').addEventListener('click', event => showScenario('settings', event.currentTarget));
  el('match-close').addEventListener('click', () => { closeDialog(matchDialog); showScenario('lobby'); });
  el('match-decline').addEventListener('click', () => { closeDialog(matchDialog); showScenario('lobby'); say('Фиктивное предложение отклонено. Никаких сетевых действий.'); });
  el('match-accept').addEventListener('click', () => { closeDialog(matchDialog); showScenario('hud'); say('Фиктивное предложение принято; показан только демонстрационный HUD.'); });
  el('settings-close').addEventListener('click', () => { closeDialog(settingsDialog); showScenario('lobby'); });
  el('settings-done').addEventListener('click', () => { closeDialog(settingsDialog); showScenario('lobby'); });
  settingsDialog.addEventListener('close', () => {
    if (currentScenario === 'settings') { showScenario('lobby'); returnFocus(); }
  });
  matchDialog.addEventListener('close', () => {
    if (currentScenario === 'match') { showScenario('lobby'); returnFocus(); }
  });
  el('ui-scale').addEventListener('input', event => {
    el('scale-label').textContent = `${event.target.value}%`;
    el('hud-layout').style.zoom = `${event.target.value}%`;
  });
  el('reduce-effects').addEventListener('change', event => {
    document.body.dataset.motion = event.target.checked ? 'off' : 'on';
  });
  document.addEventListener('keydown', event => {
    if (event.key !== 'Escape' || matchDialog.open || settingsDialog.open) return;
    if (!el('mode-panel').hidden || !el('content-drawer').hidden) {
      event.preventDefault();
      const fromMode = !el('mode-panel').hidden;
      showScenario(queued ? 'queue' : 'lobby');
      (fromMode ? el('mode-selector') : el('scenario')).focus({ preventScroll: true });
    }
  });
  window.addEventListener('popstate', () => {
    const target = new URLSearchParams(location.search).get('scenario');
    showScenario(target || 'lobby');
  });

  setMode(selectedMode);
  showScenario(new URLSearchParams(location.search).get('scenario') || 'lobby');
})();
