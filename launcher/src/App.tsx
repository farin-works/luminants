import { useState, type MouseEvent } from 'react';
import { Menu, Minus, Settings, UserRound, X } from 'lucide-react';
import { getCurrentWindow } from '@tauri-apps/api/window';
import bg from './assets/bg.webp';
import logo from './assets/Luminants_logo.svg';
import { getHomeAction } from './home-action';
import { t } from './i18n';
import { launcherPhase, useLauncher } from './launcher';
import { progressView } from './progress-view';
import { SocialLinks } from './social-links';
import { AccountPanel } from './AccountPanel';

const statusLabels: Partial<Record<ReturnType<typeof getHomeAction>['kind'], string>> = {
  checking: t.status.checking,
  installing: t.status.installing,
  pause: t.status.pause,
  pausing: t.status.pausing,
  resume: t.status.resume,
  authorizing: t.status.authorizing,
  launching: t.status.launching,
  running: t.status.running,
  retry: t.status.retry,
  repair: t.status.repair,
};

export default function App() {
  const launcher = useLauncher();
  const [windowError, setWindowError] = useState<string | null>(null);
  const [profileOpen, setProfileOpen] = useState(false);
  const [dismissedError, setDismissedError] = useState<string | null>(null);
  const action = getHomeAction(launcher.state, launcher.initializing, launcher.pending);
  const canAct = launcher.runningInTauri
    && (launcher.connected || action.command === 'initialize_launcher')
    && action.command !== null
    && launcher.pending === null;
  const nativeError = launcher.state.error;
  const localError = nativeError && nativeError !== dismissedError
    ? action.kind === 'resume' ? t.status.interrupted : t.status.failed
    : null;
  const message = windowError ?? launcher.notice ?? localError;
  const errorDetails = message === localError ? nativeError : null;

  const metrics = progressView(launcher.state.progress);
  // The backend counts checked cache hits as processed bytes. Percentages
  // describe the current stage, never total network transfer progress.
  const isInstallationAction = ['pause', 'pausing', 'resume', 'installing'].includes(action.kind);
  const phase = launcherPhase(launcher.state.status);
  const showStatus = launcher.runningInTauri
    && (phase === 'busy' || phase === 'initializing' || phase === 'error'
      || phase === 'paused' || action.kind === 'authorizing' || action.kind === 'checking');
  const status = statusLabels[action.kind] ?? t.status.unavailable;
  const wallpaper = launcher.verifiedBackground ?? bg;

  const controlWindow = (command: 'minimize' | 'close') => {
    if (!launcher.runningInTauri) return;
    void getCurrentWindow()[command]().catch(() => setWindowError(t.errors.window));
  };

  const dragWindow = (event: MouseEvent<HTMLElement>) => {
    if (!launcher.runningInTauri || event.button !== 0 || event.detail > 1) return;
    if (event.target instanceof Element && event.target.closest('button')) return;
    void getCurrentWindow().startDragging().catch(() => setWindowError(t.errors.window));
  };

  const maximizeWindow = (event: MouseEvent<HTMLElement>) => {
    if (!launcher.runningInTauri || (event.target instanceof Element && event.target.closest('button'))) return;
    void getCurrentWindow().toggleMaximize().catch(() => setWindowError(t.errors.window));
  };

  return (
    <main className="launcher-screen" aria-label="Luminants">
      <div className="wallpaper" style={{ backgroundImage: 'linear-gradient(180deg, rgba(0, 0, 0, .18), transparent 23%, transparent 57%, rgba(0, 0, 0, .51)), url(' + JSON.stringify(wallpaper) + ')' }} />

      <header className="launcher-header" data-tauri-drag-region onMouseDown={dragWindow} onDoubleClick={maximizeWindow}>
        <div className="identity" data-tauri-drag-region>
          <div className="identity-logo"><img src={logo} alt={t.brand.logoAlt} draggable={false} /></div>
        </div>

        <nav className="window-actions" aria-label={t.controls.launcher}>
          <button type="button" className="account-trigger" onClick={() => setProfileOpen(true)}
            aria-haspopup="dialog" aria-expanded={profileOpen} aria-label={t.controls.account}>
            <UserRound size={16} aria-hidden="true" />
            <span>{launcher.state.account?.username ?? t.controls.account}</span>
          </button>
          <button type="button" className="window-button placeholder-button" title={t.controls.settings}
            aria-label={t.controls.settings} disabled>
            <Settings size={18} strokeWidth={3} aria-hidden="true" />
          </button>
          <button type="button" className="window-button" title={t.controls.minimize}
            aria-label={t.controls.minimize} onClick={() => controlWindow('minimize')}>
            <Minus size={21} strokeWidth={2.5} aria-hidden="true" />
          </button>
          <button type="button" className="window-button" title={t.controls.close}
            aria-label={t.controls.close} onClick={() => controlWindow('close')}>
            <X size={21} strokeWidth={3} aria-hidden="true" />
          </button>
        </nav>
      </header>

      <SocialLinks runningInTauri={launcher.runningInTauri} onError={setWindowError} />

      {showStatus && (
        <div className="operation-status">
          <span className="operation-dot" aria-hidden="true" />
          <span role="status" aria-live="polite">{status}{isInstallationAction && launcher.state.progress && ' · ' + metrics.stage}</span>
          {isInstallationAction && metrics.files && <span className="operation-metrics" aria-live="off">· {t.download.files}: {metrics.files}</span>}
          {action.kind === 'pause' && metrics.speed && (
            <span className="operation-metrics" aria-live="off">
              · {metrics.speed}{metrics.remaining && ' · ' + t.download.remaining + ' ' + metrics.remaining}
            </span>
          )}
        </div>
      )}

      <div className="launcher-actions">
        <button type="button" className="resource-button placeholder-button"
          title={t.controls.resources} aria-label={t.controls.resources} disabled>
          <Menu size={27} strokeWidth={2.4} aria-hidden="true" />
        </button>

        <button type="button" className={`primary-button ${isInstallationAction ? 'primary-button--progress' : ''}`}
          aria-busy={isInstallationAction && action.command === null}
          aria-label={t.primary[action.kind]
            + (isInstallationAction && launcher.state.progress ? ', ' + t.download.currentStage + ': ' + metrics.stage : '')
            + (isInstallationAction && metrics.percent !== null ? ', ' + t.download.percent + ': ' + Math.round(metrics.percent) + '%'
              + (metrics.percentBasis === 'files' ? ' ' + t.download.filesPercent : '') : '')
            + (isInstallationAction && metrics.amount ? ', ' + t.download.processed + ': ' + metrics.amount : '')}
          disabled={!canAct}
          onClick={() => { if (canAct && action.command) {
            setDismissedError(null);
            void launcher.runAction(action.command).then(() => {
              if (action.command === 'login_microsoft') setProfileOpen(true);
            });
          } }}>
          <span className="button-circles" aria-hidden="true" />
          <span className="primary-label">
            {t.primary[action.kind]}
            {isInstallationAction && metrics.percent !== null && (
              <span className="primary-percent">
                {Math.round(metrics.percent)}%
                {metrics.percentBasis === 'files' && ' ' + t.download.filesPercent}
              </span>
            )}
          </span>
          {isInstallationAction && metrics.amount && (
            <span className="primary-metrics" title={t.download.processed + ': ' + metrics.amount}>{metrics.amount}</span>
          )}
          {isInstallationAction && metrics.percent !== null && (
            <span className="button-progress" style={{ width: metrics.percent + '%' }} aria-hidden="true" />
          )}
        </button>
      </div>

      {profileOpen && (
        <AccountPanel
          account={launcher.state.account}
          notice={launcher.notice ?? launcher.state.accountWarning}
          busy={launcher.pending !== null}
          canAuthenticate={launcher.runningInTauri && launcher.connected && phase !== 'busy'}
          onClose={() => setProfileOpen(false)}
          onLogin={() => { setDismissedError(null); void launcher.runAction('login_microsoft'); }}
          onLogout={() => { void launcher.runAction('logout_microsoft'); }}
        />
      )}

      {message && (
        <div className="launcher-notification" role="alert">
          <span className="launcher-notification__message">
            {message}
            {errorDetails && <small className="launcher-notification__details">{errorDetails}</small>}
          </span>
          <button type="button" aria-label={t.controls.dismiss}
            onClick={() => { setWindowError(null); launcher.setNotice(null); setDismissedError(nativeError); }}>
            <X size={17} aria-hidden="true" />
          </button>
        </div>
      )}
    </main>
  );
}
