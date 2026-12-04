import { useEffect, useRef, useState, type FormEvent, type MouseEvent } from 'react';
import { ArrowLeft, Check, ExternalLink, Globe2, LogOut, UserRound, LoaderCircle } from 'lucide-react';
import { openUrl } from '@tauri-apps/plugin-opener';
import { PanelDialog } from './SettingsPanel';
import { isReadyState, runningInTauri, type useLauncher } from './launcher';
import { LoadingOverlay } from './motion/LuminantsMotion';
import { t } from './i18n';
import './auth.css';

type Launcher = ReturnType<typeof useLauncher>;

// Provisional technical consent markers shared with Rust, NOT approved policy
// revisions. Replace placeholder links and these markers only after the actual
// community rules and privacy policy have been approved for publication.
const RULES_VERSION = '2026.11';
const PRIVACY_VERSION = '2026.11';
const POLICY_PLACEHOLDER_URL = 'https://example.com/';

const countries: ReadonlyArray<[string, string]> = [
  ['KG', 'Кыргызстан'], ['KZ', 'Казахстан'], ['RU', 'Россия'], ['UZ', 'Узбекистан'],
  ['TJ', 'Таджикистан'], ['TM', 'Туркменистан'], ['AZ', 'Азербайджан'], ['AM', 'Армения'],
  ['GE', 'Грузия'], ['BY', 'Беларусь'], ['UA', 'Украина'], ['MD', 'Молдова'],
  ['TR', 'Турция'], ['CN', 'Китай'], ['JP', 'Япония'], ['KR', 'Южная Корея'],
  ['IN', 'Индия'], ['DE', 'Германия'], ['FR', 'Франция'], ['GB', 'Великобритания'],
  ['ES', 'Испания'], ['IT', 'Италия'], ['PL', 'Польша'], ['NL', 'Нидерланды'],
  ['SE', 'Швеция'], ['FI', 'Финляндия'], ['NO', 'Норвегия'], ['US', 'США'],
  ['CA', 'Канада'], ['BR', 'Бразилия'], ['AU', 'Австралия'], ['ID', 'Индонезия'],
  ['VN', 'Вьетнам'], ['TH', 'Таиланд'], ['AE', 'ОАЭ'], ['IL', 'Израиль'],
];

const knownCountries = new Set(countries.map(([code]) => code));
export const validCountry = (code: string) => /^[A-Z]{2}$/.test(code.trim().toUpperCase()) && code.trim().toUpperCase() !== 'ZZ';

export function countryFlag(countryCode: string | null): string {
  if (!countryCode || !validCountry(countryCode)) return '🌐';
  return String.fromCodePoint(...countryCode.toUpperCase().split('').map(char => 127397 + char.charCodeAt(0)));
}

export function CountryPicker({ value, onChange, disabled = false }: {
  value: string; onChange: (value: string) => void; disabled?: boolean;
}) {
  const isOther = !knownCountries.has(value);
  return <div className="auth-country-picker">
    <span aria-hidden="true" className="auth-country-flag">{countryFlag(value)}</span>
    <select aria-label={t.auth.country} value={isOther ? 'OTHER' : value} disabled={disabled}
      onChange={event => onChange(event.target.value === 'OTHER' ? '' : event.target.value)}>
      {countries.map(([code, name]) => <option value={code} key={code}>{countryFlag(code)} {name}</option>)}
      <option value="OTHER">🌐 {t.auth.otherCountry}</option>
    </select>
    {isOther && <input className="auth-country-custom" aria-label={t.auth.customCountry} inputMode="text" maxLength={2}
      value={value} onChange={event => onChange(event.target.value.toUpperCase().replace(/[^A-Z]/g, ''))}
      disabled={disabled} placeholder="ISO" spellCheck={false} />}
  </div>;
}

// `opener` is injectable to verify native opener failures without a Tauri runtime.
export async function tryOpenExternalUrl(url: string, opener: (url: string) => Promise<void> = openUrl): Promise<boolean> {
  try { await opener(url); return true; }
  catch { return false; }
}

function ExternalElyLink({ url, children, cyber = false }: { url: string; children: React.ReactNode; cyber?: boolean }) {
  const [error, setError] = useState(false);
  const open = (event: MouseEvent<HTMLAnchorElement>) => {
    if (!runningInTauri) return; // Use a regular browser tab for HTML previews.
    event.preventDefault();
    void tryOpenExternalUrl(url).then(ok => setError(!ok));
  };
  return <span className="auth-external">
    <a className={`auth-link${cyber ? ' auth-link--cyber' : ''}`} href={url} target="_blank" rel="noopener noreferrer"
      onClick={open}>{children}<ExternalLink size={13} aria-hidden="true" /></a>
    {error && <small role="alert">{t.errors.externalLink}</small>}
  </span>;
}

export function AuthWizard({ launcher, onClose, onAuthenticated }: {
  launcher: Launcher; onClose: () => void; onAuthenticated: (firstOnboarding: boolean) => void;
}) {
  const [passwordMode, setPasswordMode] = useState(false);
  const [username, setUsername] = useState('');
  const [password, setPassword] = useState('');
  const [totp, setTotp] = useState('');
  const [needsTotp, setNeedsTotp] = useState(false);
  const [countryCode, setCountryCode] = useState(launcher.account?.countryCode ?? 'KG');
  const [rulesAccepted, setRulesAccepted] = useState(false);
  const [privacyAccepted, setPrivacyAccepted] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const busy = launcher.accountPending !== null;
  const onboarding = launcher.account?.status === 'NEEDS_ONBOARDING';

  const oauthBusy = launcher.accountPending === 'oauth_start';
  const oauth = async () => {
    setError(null);
    const result = await launcher.loginOAuth();
    if (!result.ok) { setError(result.error); return; }
    if (result.account.status === 'AUTHENTICATED') { onAuthenticated(false); onClose(); }
  };
  const oauthControl = async (action: () => Promise<void>) => {
    try { await action(); } catch { setError(t.auth.oauthControlError); }
  };

  const login = async (event: FormEvent<HTMLFormElement>) => {
    event.preventDefault();
    if (!username.trim() || !password) { setError(t.auth.credentialsRequired); return; }
    if (needsTotp && !/^\d{6}$/.test(totp)) { setError(t.auth.codeRequired); return; }
    setError(null);
    const result = await launcher.loginEly(username.trim(), password, needsTotp ? totp : undefined);
    if (!result.ok) {
      if (result.requiresTotp) { setNeedsTotp(true); setTotp(''); setError(null); }
      else setError(result.error);
      return;
    }
    setPassword('');
    setTotp('');
    if (result.account.status === 'AUTHENTICATED') { onAuthenticated(false); onClose(); }
  };

  const onboard = async (event: FormEvent<HTMLFormElement>) => {
    event.preventDefault();
    if (!validCountry(countryCode)) { setError(t.auth.invalidCountry); return; }
    if (!rulesAccepted || !privacyAccepted) { setError(t.auth.acceptRequired); return; }
    setError(null);
    const result = await launcher.completeOnboarding(countryCode, RULES_VERSION, PRIVACY_VERSION);
    if (!result.ok) { setError(result.error); return; }
    if (result.account.status === 'AUTHENTICATED') { onAuthenticated(true); onClose(); }
  };

  const retry = async () => {
    setError(null);
    const response = await launcher.refreshAccount();
    if (!response.ok) setError(response.error);
  };

  return <PanelDialog title={onboarding ? `${t.auth.greetingNew}, ${launcher.account?.nickname ?? ''}!` : t.auth.signInTitle}
    compact busy={busy} onClose={onClose} footer={!onboarding && launcher.account?.status !== 'AUTHENTICATED' ? <div className="auth-footer-links">
      <ExternalElyLink url="https://ely.by/">{t.auth.register}</ExternalElyLink>
    </div> : undefined}>
    <section className="auth-wizard">
      {onboarding && <h3 className="auth-wizard__journey">{t.auth.onboardingTitle}</h3>}
      <p className="auth-wizard__intro">{onboarding ? t.auth.onboardingHint : t.auth.signInHint}</p>
      {launcher.accountError && launcher.accountError !== error && <p className="auth-error" role="alert">{launcher.accountError}</p>}
      {error && <p className="auth-error" role="alert">{error}</p>}
      {!launcher.account && <button className="auth-link" type="button" onClick={() => void retry()} disabled={busy}>
        {t.auth.retry}
      </button>}
      {onboarding ? <form className="auth-form" onSubmit={event => void onboard(event)}>
        <label className="auth-field"><span><Globe2 size={16} /> {t.auth.country}</span>
          <CountryPicker value={countryCode} onChange={setCountryCode} disabled={busy} />
        </label>
        <div className="auth-agreements">
          <div className="auth-agreement-item">
            <label className="auth-agreement"><input type="checkbox" checked={rulesAccepted} disabled={busy} required onChange={event => setRulesAccepted(event.target.checked)} />
              <span>{t.auth.agreementRules}</span></label>
            <ExternalElyLink url={POLICY_PLACEHOLDER_URL} cyber>{t.auth.rulesLink}</ExternalElyLink>
          </div>
          <div className="auth-agreement-item">
            <label className="auth-agreement"><input type="checkbox" checked={privacyAccepted} disabled={busy} required onChange={event => setPrivacyAccepted(event.target.checked)} />
              <span>{t.auth.agreementPrivacy}</span></label>
            <ExternalElyLink url={POLICY_PLACEHOLDER_URL} cyber>{t.auth.privacyLink}</ExternalElyLink>
          </div>
        </div>
        <button className="auth-submit" type="submit" disabled={busy || !rulesAccepted || !privacyAccepted || !validCountry(countryCode)}>
          <Check size={17} /> {t.auth.acceptAndContinue}
        </button>
        <button className="auth-link auth-switch-account" type="button" disabled={busy} onClick={() => void launcher.logoutEly()}>
          <ArrowLeft size={14} /> Сменить аккаунт
        </button>
      </form> : oauthBusy ? <div className="auth-form auth-oauth-wait" role="status" aria-live="polite">
        <LoaderCircle className="auth-oauth-spinner" size={32} aria-hidden="true" />
        <strong>{launcher.oauthStage === 'OAUTH_EXCHANGING_CODE' ? t.auth.oauthExchange : launcher.oauthStage === 'VERIFYING_SESSION' ? t.auth.oauthVerify : launcher.oauthStage === 'OAUTH_INITIALIZING' ? t.auth.oauthInit : t.auth.oauthWait}</strong>
        <button className="auth-submit auth-secondary" type="button" disabled={launcher.oauthStage !== 'OAUTH_WAITING_BROWSER'} onClick={() => void oauthControl(launcher.reopenOAuth)}>{t.auth.oauthReopen}</button>
        <button className="auth-link" type="button" onClick={() => void oauthControl(launcher.cancelOAuth)}>{t.auth.oauthCancel}</button>
      </div> : !passwordMode ? <div className="auth-form auth-methods">
        <button className="auth-submit" type="button" disabled={busy} onClick={() => void oauth()}>{t.auth.oauthSignIn}</button>
        <button className="auth-submit auth-secondary" type="button" disabled={busy} onClick={() => { setError(null); setPasswordMode(true); }}>{t.auth.passwordSignIn}</button>
      </div> : <form className="auth-form" onSubmit={event => void login(event)}>
        <label className="auth-field"><span>{t.auth.username}</span>
          <input type="text" value={username} onChange={event => setUsername(event.target.value)} autoComplete="username"
            disabled={busy || needsTotp} spellCheck={false} autoCapitalize="off" maxLength={254} autoFocus />
        </label>
        <label className="auth-field"><span>{t.auth.password}</span>
          <input type="password" value={password} onChange={event => setPassword(event.target.value)}
            disabled={busy || needsTotp} autoComplete="current-password" />
        </label>
        {needsTotp && <label className="auth-field"><span>{t.auth.totp}</span>
          <input type="text" value={totp} inputMode="numeric" maxLength={6} pattern="[0-9]{6}"
            onChange={event => setTotp(event.target.value.replace(/\D/g, ''))} disabled={busy} autoComplete="one-time-code" autoFocus />
          <small>{t.auth.totpHint}</small>
        </label>}
        <button className="auth-submit" type="submit" disabled={busy || !username.trim() || !password || (needsTotp && !/^\d{6}$/.test(totp))}>
          <UserRound size={17} /> {needsTotp ? t.auth.continue : t.auth.signIn}
        </button>
        <button className="auth-link auth-switch-account" type="button" disabled={busy} onClick={() => { setPasswordMode(false); setPassword(''); setTotp(''); setNeedsTotp(false); setError(null); }}><ArrowLeft size={14} /> {t.auth.backToMethods}</button>
        {needsTotp && <button className="auth-link auth-switch-account" type="button" disabled={busy} onClick={() => { setNeedsTotp(false); setTotp(''); setError(null); }}>
          <ArrowLeft size={14} /> Изменить данные для входа
        </button>}
      </form>}
    </section>
  </PanelDialog>;
}

export function AccountSettings({ launcher, onRequestLogin }: { launcher: Launcher; onRequestLogin: () => void }) {
  const account = launcher.account;
  const busy = launcher.accountPending !== null;
  const [country, setCountry] = useState(account?.countryCode ?? 'KG');
  const [editing, setEditing] = useState(false);
  const [error, setError] = useState<string | null>(null);
  useEffect(() => { if (account?.countryCode) setCountry(account.countryCode); }, [account?.countryCode]);

  const saveCountry = async () => {
    if (!validCountry(country)) { setError(t.auth.invalidCountry); return; }
    setError(null);
    const response = await launcher.updateCountry(country);
    if (response.ok) setEditing(false);
    else setError(response.error);
  };
  const logout = async () => {
    setError(null);
    const response = await launcher.logoutEly();
    if (!response.ok) setError(response.error);
    else setEditing(false);
  };

  return <section className="settings-account" aria-label={t.auth.account}>
    <div className="settings-account__heading"><UserRound size={17} /><span>{t.auth.account}</span>
      <span className="settings-account__provider">ELY.BY</span></div>
    {launcher.accountLoading ? <p className="panel-hint">{t.primary.checkingAccount}</p> : <>
      <div className="settings-account__identity">
        <div className="settings-account__avatar" aria-hidden="true">{account?.status === 'AUTHENTICATED' ? countryFlag(account.countryCode) : <UserRound size={22} />}</div>
        <div className="settings-account__user">
          <strong>{account?.nickname ?? t.auth.unauthenticated}</strong>
          <small>{account?.status === 'AUTHENTICATED' ? t.auth.authenticated : account?.status === 'NEEDS_ONBOARDING' ? t.auth.needsOnboarding : t.auth.unauthenticated}</small>
        </div>
      </div>
      {account?.uuid && <dl className="settings-account__metadata"><dt>{t.auth.uuid}</dt><dd title={account.uuid}>{account.uuid}</dd></dl>}
      {account && account.status !== 'UNAUTHENTICATED' ? <>
        {editing && account.status === 'AUTHENTICATED' && <div className="auth-field auth-account-country"><span>{t.auth.country}</span><CountryPicker value={country} onChange={setCountry} disabled={busy} /></div>}
        <div className="settings-account__actions">
          {account.status === 'AUTHENTICATED' && <button className="panel-button panel-button--quiet" type="button" disabled={busy}
            onClick={() => { if (editing) void saveCountry(); else setEditing(true); }}>{editing ? t.auth.saveFlag : t.auth.changeFlag}</button>}
          {account.status === 'NEEDS_ONBOARDING' && <button className="panel-button panel-button--quiet" type="button" disabled={busy || !isReadyState(launcher.state.status)} onClick={onRequestLogin}>{t.auth.continue}</button>}
          <button className="panel-button panel-button--link" type="button" disabled={busy} onClick={() => void logout()}><LogOut size={15} /> {t.auth.logout}</button>
        </div>
        <div className="settings-account__external" aria-label="Официальный сайт Ely.by">
          <ExternalElyLink url="https://ely.by/">{t.auth.openElyPage}</ExternalElyLink>
          <ExternalElyLink url="https://ely.by/skins?lang=ru">{t.auth.manageSkins}</ExternalElyLink>
        </div>
      </> : <button className="panel-button panel-button--quiet" type="button" disabled={busy || !isReadyState(launcher.state.status)} onClick={onRequestLogin}>{t.auth.signedOut}</button>}
      {(error || launcher.accountError) && <p className="auth-error" role="alert">{error ?? launcher.accountError}</p>}
    </>}
  </section>;
}

// A second native modal is placed above the login dialog while Rust talks to
// Ely.by. A regular fixed element cannot cover the browser's dialog top layer.
export function AuthLoadingOverlay({ isAuthenticating }: { isAuthenticating: boolean }) {
  const ref = useRef<HTMLDialogElement>(null);
  useEffect(() => {
    const dialog = ref.current;
    if (!dialog) return;
    // Keep the modal in the top layer until the overlay completes its exit.
    if (isAuthenticating) {
      if (!dialog.open) dialog.showModal();
      return;
    }

  }, [isAuthenticating]);
  return <dialog ref={ref} className="auth-loading-dialog" aria-label="Попытка авторизации"
    onCancel={event => event.preventDefault()}>
    <LoadingOverlay active={isAuthenticating} fullscreen onExitComplete={() => ref.current?.close()}
      title="ПОПЫТКА АВТОРИЗАЦИИ" description="ОЖИДАНИЕ ОТВЕТА ELY.BY" />
  </dialog>;
}
