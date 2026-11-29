import { useState } from 'react';
import { FolderOpen, FileText, Wrench } from 'lucide-react';
import { t } from './i18n';
import { launcherPhase, stateKey, type useLauncher } from './launcher';
import { PanelDialog } from './SettingsPanel';

type Launcher = ReturnType<typeof useLauncher>;

export function ResourcesPanel({ launcher, onClose }: { launcher: Launcher; onClose: () => void }) {
  const [error, setError] = useState<string | null>(null);
  const [repairFailed, setRepairFailed] = useState(false);
  const { state, connected, pending, utilityPending } = launcher;
  const phase = launcherPhase(state.status);
  const busy = pending !== null || utilityPending !== null;
  const canRepair = connected && !busy && (phase === 'ready' || (phase === 'error' && !['connection_error', 'manifest_error'].includes(stateKey(state.status))));
  const canOpen = connected && !busy && phase !== 'busy' && phase !== 'initializing';
  const open = async (command: 'open_installation_directory' | 'open_game_logs_directory') => {
    setError(null);
    setRepairFailed(false);
    const result = await launcher.runUtility(command);
    if (!result.ok) setError(result.error);
  };
  const repair = async () => {
    if (!canRepair) return;
    setError(null);
    setRepairFailed(false);
    if (await launcher.runAction('repair_installation')) onClose();
    else setRepairFailed(true);
  };

  return <PanelDialog title={t.panel.files} compact busy={busy} onClose={onClose}>
    <p className="panel-hint">{t.panel.filesHint}</p>
    <div className="resource-section">
      <h3>{t.panel.folder}</h3>
      {state.settings?.installationDir && <p className="resource-path">{state.settings.installationDir}</p>}
      <div className="resource-actions">
        <button type="button" className="panel-button" disabled={!canOpen} onClick={() => void open('open_installation_directory')}><FolderOpen size={18} />{t.panel.openFolder}</button>
        <button type="button" className="panel-button" disabled={!canOpen} onClick={() => void open('open_game_logs_directory')}><FileText size={18} />{t.panel.openLogs}</button>
      </div>
    </div>
    <div className="resource-section">
      <h3>{t.panel.mods}</h3>
      {state.installedMods.length ? <ul className="resource-mods">{state.installedMods.map((mod, index) => {
        const name = typeof mod === 'string' ? mod : mod.name || mod.id || t.panel.unknown;
        const version = typeof mod === 'object' ? mod.version : null;
        const installed = typeof mod === 'object' ? mod.installed : undefined;
        return <li key={`${name}-${index}`}><div><strong>{name}</strong>{version && <small>{version}</small>}</div>
          <span className={installed === true ? 'resource-installed' : ''}>{installed === true ? t.panel.installed : installed === false ? t.panel.notInstalled : t.panel.unknown}</span></li>;
      })}</ul> : <p className="panel-hint">{t.panel.noMods}</p>}
    </div>
    <div className="resource-section resource-section--last">
      <button type="button" className="panel-button panel-button--primary resource-repair" disabled={!canRepair} onClick={() => void repair()}><Wrench size={18} />{pending === 'repair_installation' ? t.panel.repairing : t.panel.repair}</button>
      <p className="panel-hint">{t.panel.repairHint}</p>
      {!canRepair && !busy && <p className="panel-hint" role="status">{t.panel.unavailable}</p>}
    </div>
    {utilityPending && <p className="panel-hint" role="status">{t.panel.loading}</p>}
    {(error || repairFailed) && <p className="panel-error" role="alert">{error || launcher.notice || t.panel.repairFailed}</p>}
  </PanelDialog>;
}
