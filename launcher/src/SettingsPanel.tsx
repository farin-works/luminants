import { useEffect, useRef, useState, type ReactNode } from 'react';
import { FolderOpen, X } from 'lucide-react';
import { t } from './i18n';
import { settingsDraft, validateSettingsDraft, type LauncherSettings, type SettingsDraft, type useLauncher } from './launcher';

type Launcher = ReturnType<typeof useLauncher>;

// Native modal dialogs provide an inert background and browser focus trapping.
// Restore the invoking control when the dialog unmounts.
export function PanelDialog({ title, busy, onClose, children, footer, compact = false }: {
  title: string; busy: boolean; onClose: () => void; children: ReactNode; footer?: ReactNode; compact?: boolean;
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

  return <dialog ref={ref} className={`launcher-panel${compact ? ' launcher-panel--compact' : ''}`}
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

export function SettingsPanel({ settings, canEdit, launcher, onClose }: {
  settings: LauncherSettings | null; canEdit: boolean; launcher: Launcher; onClose: () => void;
}) {
  const [draft, setDraft] = useState(() => settingsDraft(settings));
  const [error, setError] = useState<string | null>(null);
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
    if (result.error) { setError(t.panel.invalid[result.error]); return; }
    setError(null);
    const response = await launcher.runUtility('save_settings', result.settings);
    if (response.ok) onClose();
    else setError(response.error);
  };

  return <PanelDialog title={t.controls.settings} busy={busy} onClose={onClose} footer={<>
    <button className="panel-button" type="button" onClick={onClose} disabled={busy}>{t.panel.cancel}</button>
    <button className="panel-button panel-button--primary" type="submit" form="game-settings" disabled={blocked || !draft}>
      {launcher.utilityPending === 'save_settings' ? t.panel.saving : t.panel.save}
    </button>
  </>}>
    {!draft ? <p className="panel-hint" role="status">{t.panel.settingsUnavailable}</p> : <form id="game-settings" onSubmit={event => { event.preventDefault(); void save(); }} noValidate>
      {!canEdit && <p className="panel-hint" role="status">{t.panel.unavailable}</p>}
      <fieldset disabled={blocked} className="settings-section">
        <legend>{t.panel.game}</legend>
        <label className="panel-field">
          <span>{t.panel.memory}</span>
          <input type="number" min="1024" max="65536" step="1" inputMode="numeric" value={draft.memoryMb} onChange={e => set('memoryMb', e.target.value)} />
          <small>{t.panel.memoryHint}</small>
        </label>
        <div className="panel-field">
          <span>{t.panel.resolution}</span>
          <div className="panel-resolution">
            <input type="number" aria-label={t.panel.width} min="320" max="7680" step="1" inputMode="numeric" value={draft.width} onChange={e => set('width', e.target.value)} />
            <span aria-hidden="true">×</span>
            <input type="number" aria-label={t.panel.height} min="240" max="4320" step="1" inputMode="numeric" value={draft.height} onChange={e => set('height', e.target.value)} />
          </div>
        </div>
        <label className="panel-check"><input type="checkbox" checked={draft.fullscreen} onChange={e => set('fullscreen', e.target.checked)} />{t.panel.fullscreen}</label>
        <label className="panel-check"><input type="checkbox" checked={draft.closeOnLaunch} onChange={e => set('closeOnLaunch', e.target.checked)} />{t.panel.closeOnLaunch}</label>
        <label className="panel-field"><span>{t.panel.gameArgs}</span>
          <input type="text" value={draft.gameArgs} onChange={e => set('gameArgs', e.target.value)} placeholder="--quickPlayMultiplayer play.example.org:25565" spellCheck={false} />
          <small>{t.panel.gameArgsHint}</small>
        </label>
      </fieldset>
      <fieldset disabled={blocked} className="settings-section">
        <legend>{t.panel.java}</legend>
        <label className="panel-field"><span>{t.panel.javaPath}</span>
          <input type="text" placeholder={t.panel.javaPlaceholder} value={draft.javaPath} onChange={e => set('javaPath', e.target.value)} spellCheck={false} />
        </label>
        <label className="panel-field"><span>{t.panel.jvm}</span>
          <textarea rows={2} placeholder="-XX:+UseG1GC" value={draft.jvmArgs} onChange={e => set('jvmArgs', e.target.value)} spellCheck={false} />
          <small>{t.panel.jvmHint}</small>
        </label>
      </fieldset>
      <fieldset disabled={blocked} className="settings-section settings-section--last">
        <legend>{t.panel.folder}</legend>
        <div className="panel-inline">
          <input aria-label={t.panel.folder} type="text" value={draft.installationDir} onChange={e => set('installationDir', e.target.value)} spellCheck={false} />
          <button className="panel-button" type="button" onClick={() => void browse()}>{t.panel.browse}</button>
        </div>
        <small className="panel-hint">{t.panel.moveHint}</small>
      </fieldset>
      <button className="panel-button panel-button--link" type="button" disabled={busy || !launcher.connected} onClick={() => void openFolder()}><FolderOpen size={16} />{t.panel.openFolder}</button>
    </form>}
    {busy && <p className="panel-hint" role="status">{launcher.utilityPending === 'save_settings' ? t.panel.saving : t.panel.loading}</p>}
    {error && <p className="panel-error" role="alert">{error}</p>}
  </PanelDialog>;
}
