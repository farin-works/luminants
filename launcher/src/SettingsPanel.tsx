import { useEffect, useRef, useState, type ReactNode } from 'react';
import { ChevronDown, FolderOpen, X } from 'lucide-react';
import { t } from './i18n';
import { AccountSettings } from './AuthWizard';
import { settingsDraft, validateSettingsDraft, type LauncherSettings, type SettingsDraft, type useLauncher } from './launcher';

type Launcher = ReturnType<typeof useLauncher>;

// Native modal dialogs provide an inert background and browser focus trapping.
// Restore the invoking control when the dialog unmounts.
export function PanelDialog({ title, busy, onClose, children, footer, compact = false, side = false, diagnostic = false }: {
  title: string; busy: boolean; onClose: () => void; children: ReactNode; footer?: ReactNode; compact?: boolean; side?: boolean; diagnostic?: boolean;
}) {
  const ref = useRef<HTMLDialogElement>(null);
  useEffect(() => {
    const dialog = ref.current;
    if (!dialog) return;
    const previous = document.activeElement;
    dialog.showModal();
    return () => {
      if (dialog.open) dialog.close();
      if (previous instanceof HTMLElement && previous.isConnected) previous.focus();
    };
  }, []);

  return <dialog ref={ref} className={`launcher-panel${compact ? ' launcher-panel--compact' : ''}${side ? ' launcher-panel--settings' : ''}${diagnostic ? ' launcher-panel--diagnostics' : ''}`}
    aria-labelledby="panel-title" aria-busy={busy}
    onCancel={event => { event.preventDefault(); if (!busy) onClose(); }}
    onClick={event => { if (event.target === event.currentTarget && !busy) {
      const bounds = event.currentTarget.getBoundingClientRect();
      if (event.clientX < bounds.left || event.clientX > bounds.right || event.clientY < bounds.top || event.clientY > bounds.bottom) onClose();
    } }}>
    <header className="panel-header">
      <h2 id="panel-title">{title}</h2>
      <button type="button" className="panel-close" aria-label={t.panel.close} disabled={busy} onClick={onClose}><X size={20} /></button>
    </header>
    <div className="panel-body">{children}</div>
    {footer && <footer className="panel-footer">{footer}</footer>}
  </dialog>;
}

export function SettingsPanel({ settings, canEdit, launcher, onClose, onRequestLogin }: {
  settings: LauncherSettings | null; canEdit: boolean; launcher: Launcher; onClose: () => void; onRequestLogin: () => void;
}) {
  const [draft, setDraft] = useState(() => settingsDraft(settings));
  const [error, setError] = useState<string | null>(null);
  const advancedRef = useRef<HTMLDetailsElement>(null);
  const busy = launcher.utilityPending !== null;
  const blocked = !canEdit || busy;
  const set = <K extends keyof SettingsDraft>(key: K, value: SettingsDraft[K]) => {
    setDraft(previous => previous && { ...previous, [key]: value });
    setError(null);
  };
  const browse = async () => {
    setError(null);
    const result = await launcher.runUtility('choose_installation_dir');
    if (!result.ok) setError(result.error);
    else if (typeof result.value === 'string' && result.value.trim()) set('installationDir', result.value);
    else if (result.value !== null) setError(t.panel.settingsUnavailable);
  };
  const openFolder = async () => {
    setError(null);
    const result = await launcher.runUtility('open_installation_directory');
    if (!result.ok) setError(result.error);
  };
  const save = async () => {
    if (!draft || blocked) return;
    const result = validateSettingsDraft(draft);
    if (result.error) {
      if (result.error === 'jvm' || result.error === 'launchPrefix') {
        if (advancedRef.current) advancedRef.current.open = true;
      }
      setError(t.panel.invalid[result.error]);
      return;
    }
    setError(null);
    const response = await launcher.runUtility('save_settings', result.settings);
    if (response.ok) onClose();
    else setError(response.error);
  };

  return <PanelDialog title={t.controls.settings} busy={busy} onClose={onClose} side footer={<>
    <div className="panel-footer__message" aria-live="polite">
      {error && <p className="panel-error" role="alert">{error}</p>}
      {!error && busy && <p className="panel-hint" role="status">{launcher.utilityPending === 'save_settings' ? t.panel.saving : t.panel.loading}</p>}
    </div>
    <div className="panel-footer__actions">
      <button className="panel-button panel-button--quiet" type="button" onClick={onClose} disabled={busy}>{t.panel.cancel}</button>
      <button className="panel-button panel-button--primary" type="submit" form="game-settings" disabled={blocked || !draft}>
        {launcher.utilityPending === 'save_settings' ? t.panel.saving : t.panel.save}
      </button>
    </div>
  </>}>
    {launcher.account && launcher.account.status !== 'UNAUTHENTICATED' && (
      <AccountSettings launcher={launcher} onRequestLogin={onRequestLogin} />
    )}
    {!draft ? <p className="panel-hint" role="status">{t.panel.settingsUnavailable}</p> : <form id="game-settings" onSubmit={event => { event.preventDefault(); void save(); }} noValidate>
      {!canEdit && <p className="panel-hint" role="status">{t.panel.unavailable}</p>}
      <fieldset disabled={blocked} className="settings-section">
        <legend>{t.panel.game}</legend>
        <label className="settings-field settings-field--split">
          <span className="settings-field__copy"><span>{t.panel.memory}</span><small>{t.panel.memoryHint}</small></span>
          <span className="settings-memory">
            <input type="number" min="1024" max="65536" step="1" inputMode="numeric" value={draft.memoryMb} onChange={e => set('memoryMb', e.target.value)} />
            <span className="settings-unit" aria-hidden="true">МБ</span>
          </span>
        </label>
        <div className="settings-field settings-field--split">
          <span className="settings-field__copy" id="resolution-label">{t.panel.resolution}</span>
          <div className="panel-resolution" role="group" aria-labelledby="resolution-label">
            <input type="number" aria-label={t.panel.width} min="320" max="7680" step="1" inputMode="numeric" value={draft.width} onChange={e => set('width', e.target.value)} />
            <span aria-hidden="true">×</span>
            <input type="number" aria-label={t.panel.height} min="240" max="4320" step="1" inputMode="numeric" value={draft.height} onChange={e => set('height', e.target.value)} />
          </div>
        </div>
        <div className="settings-options">
          <label className="settings-option"><span>{t.panel.fullscreen}</span><input type="checkbox" checked={draft.fullscreen} onChange={e => set('fullscreen', e.target.checked)} /></label>
          <label className="settings-option"><span>{t.panel.closeOnLaunch}</span><input type="checkbox" checked={draft.closeOnLaunch} onChange={e => set('closeOnLaunch', e.target.checked)} /></label>
        </div>
      </fieldset>
      <fieldset disabled={blocked} className="settings-section settings-section--last">
        <legend>{t.panel.folder}</legend>
        <div className="panel-field">
          <div className="panel-inline">
            <input aria-label={t.panel.folder} type="text" value={draft.installationDir} onChange={e => set('installationDir', e.target.value)} spellCheck={false} />
            <button className="panel-button panel-button--browse" type="button" onClick={() => void browse()}>{t.panel.browse}</button>
          </div>
          <small>{t.panel.moveHint}</small>
        </div>
      </fieldset>
      <button className="panel-button panel-button--link settings-open-folder" type="button" disabled={busy || !launcher.connected} onClick={() => void openFolder()}><FolderOpen size={16} aria-hidden="true" />{t.panel.openFolder}</button>
      <details className="settings-advanced" ref={advancedRef}>
        <summary><span>{t.panel.advanced}</span><ChevronDown size={18} aria-hidden="true" /></summary>
        <fieldset disabled={blocked} className="settings-advanced__body">
          <label className="panel-field"><span>{t.panel.launchPrefix}</span>
            <input type="text" value={draft.launchPrefix} onChange={e => set('launchPrefix', e.target.value)} placeholder="KEY=value your-command %command% --options" spellCheck={false} autoCapitalize="off" autoComplete="off" />
            <small>{t.panel.launchPrefixHint}</small>
          </label>
          <div className="settings-advanced__divider" aria-hidden="true" />
          <p className="settings-advanced__heading">{t.panel.java}</p>
          <label className="panel-field"><span>{t.panel.javaPath}</span>
            <input type="text" placeholder={t.panel.javaPlaceholder} value={draft.javaPath} onChange={e => set('javaPath', e.target.value)} spellCheck={false} />
          </label>
          <label className="panel-field"><span>{t.panel.jvm}</span>
            <textarea rows={2} placeholder="-XX:+UseG1GC" value={draft.jvmArgs} onChange={e => set('jvmArgs', e.target.value)} spellCheck={false} />
            <small>{t.panel.jvmHint}</small>
          </label>
        </fieldset>
      </details>
    </form>}
  </PanelDialog>;
}
