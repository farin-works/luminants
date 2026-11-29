import { useEffect, useRef } from 'react';
import { BadgeCheck, LogIn, LogOut, UserRound, X } from 'lucide-react';
import { accountView } from './account-view';
import type { LauncherAccount } from './launcher';

type Props = {
  account: LauncherAccount | null;
  notice: string | null;
  busy: boolean;
  canAuthenticate: boolean;
  onClose: () => void;
  onLogin: () => void;
  onLogout: () => void;
};

export function AccountPanel({
  account, notice, busy, canAuthenticate, onClose, onLogin, onLogout,
}: Props) {
  const closeRef = useRef<HTMLButtonElement>(null);
  const profile = accountView(account, notice);

  useEffect(() => {
    closeRef.current?.focus();
    const onEscape = (event: KeyboardEvent) => {
      if (event.key === 'Escape') onClose();
    };
    window.addEventListener('keydown', onEscape);
    return () => window.removeEventListener('keydown', onEscape);
  }, [onClose]);

  return (
    <div className="account-overlay" onMouseDown={event => {
      if (event.target === event.currentTarget) onClose();
    }}>
      <section className="account-panel" role="dialog" aria-modal="true" aria-labelledby="account-heading">
        <header className="account-panel__header">
          <div className="account-panel__brand">LUMINANTS <span>/ MICROSOFT</span></div>
          <button type="button" className="account-panel__close" aria-label="Закрыть профиль"
            ref={closeRef} onClick={onClose}><X size={20} aria-hidden="true" /></button>
        </header>

        <div className="account-panel__identity">
          <div className="account-panel__avatar" aria-hidden="true">
            {profile.licensed ? profile.username?.charAt(0).toUpperCase() : <UserRound size={28} />}
          </div>
          <div className="account-panel__name">
            <span className="account-panel__eyebrow">MINECRAFT JAVA EDITION</span>
            <h2 id="account-heading">{profile.licensed ? profile.username : profile.registrationError ? 'Ошибка Microsoft' : profile.minecraftAccessDenied ? 'Доступ Minecraft Services' : 'Аккаунт Minecraft'}</h2>
            <span className={'account-panel__status ' + (profile.licensed ? 'account-panel__status--verified' : 'account-panel__status--unverified')}>
              {profile.licensed && <BadgeCheck size={15} aria-hidden="true" />}
              {profile.licensed ? 'Лицензия подтверждена' : profile.missingLicense ? 'Java Edition не приобретена' : profile.registrationError ? 'Ошибка настройки приложения' : profile.minecraftAccessDenied ? 'Лицензия ещё не проверялась' : 'Не авторизован'}
            </span>
          </div>
        </div>

        {profile.licensed ? (
          <div className="account-panel__details">
            <div className="account-panel__detail">
              <span>JAVA USERNAME</span>
              <strong>{profile.username}</strong>
            </div>
            <div className="account-panel__detail">
              <span>MINECRAFT UUID</span>
              <code>{profile.uuid}</code>
            </div>
            <div className="account-panel__detail">
              <span>XBOX XUID</span>
              <code>{profile.xuid ?? 'Xbox Live не предоставил XUID'}</code>
            </div>
          </div>
        ) : (
          <div className="account-panel__empty">
            <p>{profile.missingLicense
              ? 'Microsoft-аккаунт подтверждён, но право на Minecraft Java Edition отсутствует. Для запуска нужна действующая лицензия.'
              : profile.registrationError
                ? 'Microsoft отклонил регистрацию лаунчера. Владельцу приложения необходимо проверить тип Mobile and desktop applications, адрес возврата и разрешение public client flows в Microsoft Entra.'
              : profile.minecraftAccessDenied
                ? 'Microsoft и Xbox выполнили вход, но Minecraft Services отклонил запрос. Это не означает отсутствия Java Edition. Возможно, Client ID Luminants ещё не одобрен Mojang для Minecraft API.'
              : 'Войдите через Microsoft. После проверки лицензии здесь появятся ник, UUID и XUID вашего Java-профиля.'}</p>
            {notice && !profile.missingLicense && (
              <p className="account-panel__warning" role="alert">Проверка не завершена. Подробности: {notice}</p>
            )}
          </div>
        )}

        <footer className="account-panel__footer">
          {profile.licensed ? (
            <button type="button" className="account-panel__action account-panel__action--secondary"
              disabled={busy} onClick={onLogout}>
              <LogOut size={17} aria-hidden="true" /> Выйти из аккаунта
            </button>
          ) : (
            <button type="button" className="account-panel__action"
              disabled={busy || !canAuthenticate} onClick={onLogin}>
              <LogIn size={17} aria-hidden="true" /> {busy ? 'Проверяем аккаунт...' : 'ВОЙТИ ЧЕРЕЗ MICROSOFT'}
            </button>
          )}
          <span>Данные получены через официальный вход Microsoft и проверку Minecraft.</span>
        </footer>
      </section>
    </div>
  );
}
