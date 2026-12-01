import { useEffect, useState, type MouseEvent } from 'react';
import { Download, LoaderCircle, LogIn, Minus, Pause, Play, RotateCcw, ScanSearch, Settings, ShieldCheck, Square, SquareTerminal, Wrench, X, type LucideIcon } from 'lucide-react';
import { getCurrentWindow } from '@tauri-apps/api/window';
import { listen } from '@tauri-apps/api/event';
import { invoke } from '@tauri-apps/api/core';
import bg from './assets/bg.webp';
import logo from './assets/Luminants_logo.svg';
import { getHomeAction, type HomeActionKind } from './home-action';
import { t } from './i18n';
import { accountErrorText, canEditSettings, isAuthError, launcherPhase, stateKey, useLauncher } from './launcher';
import { SettingsPanel } from './SettingsPanel';
import { AuthLoadingOverlay, AuthWizard, countryFlag } from './AuthWizard';
import { DiagnosticsPanel } from './DiagnosticsPanel';
import { progressView } from './progress-view';
import { SocialLinks } from './social-links';
import { CloseLauncherDialog } from './CloseLauncherDialog';

const statusLabels: Partial<Record<ReturnType<typeof getHomeAction>['kind'], string>> = {
  checking: t.status.checking,
  installing: t.status.installing,
  pause: t.status.pause,
  pausing: t.status.pausing,
  resume: t.status.resume,
  launching: t.status.launching,
  running: t.status.running,
  stopping: t.status.stopping,
  retry: t.status.retry,
  repair: t.status.repair,
  authorize: t.status.authorize,
  onboarding: t.status.onboarding,
  checkingAccount: t.status.checkingAccount,
};

const actionIcons: Record<HomeActionKind, LucideIcon> = {
  install: Download, play: Play, checking: ScanSearch, installing: LoaderCircle,
  pause: Pause, pausing: LoaderCircle, resume: Play,
  launching: LoaderCircle, running: Square, stopping: LoaderCircle,
  retry: RotateCcw, repair: Wrench,
  authorize: LogIn, onboarding: ShieldCheck, checkingAccount: LoaderCircle,
};

export default function App() {
  const launcher = useLauncher();
  const [panel, setPanel] = useState<'settings' | 'diagnostics' | 'auth' | null>(null);
  const [freshWelcome, setFreshWelcome] = useState(false);
  const [showGreeting, setShowGreeting] = useState(false);
  const [windowError, setWindowError] = useState<string | null>(null);
  const [closeRequested, setCloseRequested] = useState(false);
  const [dismissedError, setDismissedError] = useState<string | null>(null);
  const action = getHomeAction(launcher.state, launcher.initializing, launcher.pending, {
    account: launcher.account, loading: launcher.accountLoading || launcher.accountPending === 'get_account_state',
  });
  const PrimaryIcon = actionIcons[action.kind];
  const isAccountAction = action.kind === 'authorize' || action.kind === 'onboarding';
  const canAct = launcher.runningInTauri
    && (launcher.connected || action.command === 'initialize_launcher')
    && (action.command !== null || isAccountAction)
    && launcher.pending === null && launcher.utilityPending === null
    && launcher.accountPending === null && !launcher.accountLoading;
  const nativeError = launcher.state.error;
  const localError = nativeError && nativeError !== dismissedError
    ? isAuthError(nativeError) ? accountErrorText(nativeError) : action.kind === 'resume' ? t.status.interrupted : t.status.failed
    : null;
  const message = windowError ?? launcher.notice ?? localError;
  const errorDetails = message === localError && nativeError && !isAuthError(nativeError) ? nativeError : null;

  const metrics = progressView(launcher.state.progress);
  // The backend counts checked cache hits as processed bytes. Percentages
  // describe the current stage, never total network transfer progress.
  const isInstallationAction = ['pause', 'pausing', 'resume', 'installing'].includes(action.kind);
  const isCheckingLocalFiles = action.kind === 'checking'
    && ['installing', 'repairing', 'verifying', 'resolving'].includes(stateKey(launcher.state.status));
  const hasProgress = isInstallationAction || isCheckingLocalFiles;
  const phase = launcherPhase(launcher.state.status);
  const showStatus = launcher.runningInTauri
    && (phase === 'busy' || phase === 'initializing' || phase === 'error'
      || phase === 'paused' || phase === 'running' || action.kind === 'checking'
      || isAccountAction || action.kind === 'checkingAccount');
  const status = isCheckingLocalFiles ? t.status.checkingExisting
    : statusLabels[action.kind] ?? t.status.unavailable;
  const wallpaper = bg;

  useEffect(() => {
    if (launcher.accountLoading || launcher.account?.status !== 'AUTHENTICATED') {
      setShowGreeting(false);
      return;
    }
    setShowGreeting(true);
    const timer = window.setTimeout(() => setShowGreeting(false), 6000);
    return () => window.clearTimeout(timer);
  }, [launcher.accountLoading, launcher.account?.status, launcher.account?.uuid, freshWelcome]);

  // Native Rust also gates CloseRequested: closing via OS decorations / Alt+F4
  // must behave exactly like the in-app X, even if the JS listener is delayed.
  useEffect(() => {
    if (!launcher.runningInTauri) return;
    let mounted = true;
    const isGameActive = ['running', 'launching', 'stopping'].includes(stateKey(launcher.state.status))
      || ['launch_minecraft', 'stop_minecraft'].includes(launcher.pending ?? '');
    const closeListener = getCurrentWindow().onCloseRequested(event => {
      if (!isGameActive) return;
      event.preventDefault();
      if (mounted) setCloseRequested(true);
    });
    const nativeListener = listen('launcher-close-requested', () => {
      if (mounted) setCloseRequested(true);
    });
    return () => {
      mounted = false;
      void closeListener.then(unlisten => unlisten());
      void nativeListener.then(unlisten => unlisten());
    };
  }, [launcher.runningInTauri, launcher.state.status, launcher.pending]);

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

        {showGreeting && launcher.account?.status === 'AUTHENTICATED' && launcher.account.nickname && (
          <div className="launcher-account-greeting" role="status" aria-live="polite">
            <span aria-hidden="true">{countryFlag(launcher.account.countryCode)}</span>
            <span>{freshWelcome ? t.auth.greetingNew : t.auth.greetingReturn}, <strong>{launcher.account.nickname}</strong>!</span>
          </div>
        )}

        <nav className="window-actions" aria-label={t.controls.launcher}>
          <button type="button" className="window-button" title={t.controls.settings}
            aria-label={t.controls.settings} aria-haspopup="dialog" aria-expanded={panel === 'settings'}
            disabled={!launcher.connected || launcher.initializing} onClick={() => setPanel('settings')}>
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
          <span className="operation-status__text" role="status" aria-live="polite" key={action.kind}>{status}{hasProgress && launcher.state.progress && ' · ' + metrics.stage}</span>
          {hasProgress && metrics.files && <span className="operation-metrics" aria-live="off">· {t.download.files}: {metrics.files}</span>}
          {action.kind === 'pause' && metrics.speed && (
            <span className="operation-metrics" aria-live="off">
              · {metrics.speed}{metrics.remaining && ' · ' + t.download.remaining + ' ' + metrics.remaining}
            </span>
          )}
        </div>
      )}

      <div className="launcher-actions">
        <button type="button" className="diagnostics-button"
          title={t.controls.diagnostics} aria-label={t.controls.diagnostics} aria-haspopup="dialog" aria-expanded={panel === 'diagnostics'}
          disabled={!launcher.connected || launcher.initializing} onClick={() => setPanel('diagnostics')}>
          <SquareTerminal size={25} strokeWidth={2.2} aria-hidden="true" />
        </button>

        <button type="button" className={`primary-button primary-button--${action.kind} ${isInstallationAction ? 'primary-button--progress' : ''}`}
          aria-busy={action.kind === 'pausing' || action.kind === 'stopping' || action.kind === 'launching' || action.kind === 'checkingAccount' || (isInstallationAction && action.command === null)}
          aria-label={t.primary[action.kind]
            + (isInstallationAction && launcher.state.progress ? ', ' + t.download.currentStage + ': ' + metrics.stage : '')
            + (isInstallationAction && metrics.percent !== null ? ', ' + t.download.percent + ': ' + Math.round(metrics.percent) + '%'
              + (metrics.percentBasis === 'files' ? ' ' + t.download.filesPercent : '') : '')
            + (isInstallationAction && metrics.amount ? ', ' + t.download.processed + ': ' + metrics.amount : '')}
          disabled={!canAct}
          onClick={() => { if (!canAct) return; if (isAccountAction) { setPanel('auth'); return; } if (action.command) {
            setDismissedError(null);
            void launcher.runAction(action.command);
          } }}>
          <span className="button-circles" aria-hidden="true" />
          <span className="primary-label" key={action.kind}>
            <PrimaryIcon className={`primary-icon${['pausing', 'launching', 'stopping', 'checking', 'checkingAccount', 'installing'].includes(action.kind) ? ' primary-icon--busy' : ''}`} size={19} strokeWidth={2.5} aria-hidden="true" />
            <span>{t.primary[action.kind]}</span>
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

      {panel === 'settings' && <SettingsPanel settings={launcher.state.settings} launcher={launcher}
        canEdit={launcher.connected && !launcher.initializing && launcher.pending === null && canEditSettings(launcher.state.status)}
        onRequestLogin={() => setPanel('auth')} onClose={() => setPanel(null)} />}
      {panel === 'diagnostics' && <DiagnosticsPanel launcher={launcher} onClose={() => setPanel(null)} />}
      {panel === 'auth' && <AuthWizard launcher={launcher} onClose={() => setPanel(null)} onAuthenticated={firstOnboarding => {
        setFreshWelcome(firstOnboarding);
        setDismissedError(launcher.state.error);
        launcher.setNotice(null);
      }} />}
      <AuthLoadingOverlay isAuthenticating={launcher.accountPending === 'login_ely'} />
      {closeRequested && <CloseLauncherDialog onDismiss={() => {
        setCloseRequested(false);
        void invoke('dismiss_launcher_close').catch(() => setWindowError(t.errors.window));
      }}
        onConfirm={() => invoke<void>('confirm_launcher_close')} />}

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
