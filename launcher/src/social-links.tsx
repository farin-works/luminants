import { type MouseEvent } from 'react';
import { openUrl } from '@tauri-apps/plugin-opener';
import discord from './assets/social/discord.svg';
import github from './assets/social/github.svg';
import telegram from './assets/social/telegram.svg';
import youtube from './assets/social/youtube.svg';
import { t } from './i18n';

// Exact, trusted destinations. Opening links in Tauri requires matching
// permissions in src-tauri/capabilities/default.json.
export const socialLinks = [
  { name: 'Telegram', href: 'https://t.me/arkfarin', icon: telegram },
  { name: 'GitHub', href: 'https://github.com/arkfarin', icon: github },
  { name: 'YouTube', href: 'https://www.youtube.com/@MrBeast', icon: youtube },
  { name: 'Discord', href: 'https://discord.gg/mABggDeew', icon: discord },
] as const;

type SocialLinksProps = {
  runningInTauri: boolean;
  onError: (message: string) => void;
};

export function SocialLinks({ runningInTauri, onError }: SocialLinksProps) {
  const openExternal = (event: MouseEvent<HTMLAnchorElement>, url: string) => {
    if (!runningInTauri) return; // In browser previews, use a normal new tab.
    event.preventDefault();
    void openUrl(url).catch(() => onError(t.errors.externalLink));
  };

  return (
    <nav className="social-links" aria-label={t.controls.socials}>
      {socialLinks.map(({ name, href, icon }) => (
        <a
          key={name}
          className="social-link"
          data-social={name.toLowerCase()}
          href={href}
          target="_blank"
          rel="noopener noreferrer"
          title={name}
          aria-label={name}
          onClick={event => openExternal(event, href)}
        >
          <img src={icon} alt="" width="23" height="23" draggable={false} />
        </a>
      ))}
    </nav>
  );
}
