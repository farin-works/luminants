import { describe, expect, it } from 'vitest';
import { readFileSync } from 'node:fs';
import { createElement } from 'react';
import { renderToStaticMarkup } from 'react-dom/server';
import { AccountSettings, AuthWizard, countryFlag, tryOpenExternalUrl, validCountry } from '../src/AuthWizard';
import { accountErrorText, normalizeAccount } from '../src/launcher';
import { getHomeAction } from '../src/home-action';

const account = (status: 'UNAUTHENTICATED' | 'NEEDS_ONBOARDING' | 'AUTHENTICATED') => ({
  status,
  nickname: 'Player',
  uuid: 'a0000000000000000000000000000001',
  countryCode: 'KG',
  acceptedRulesVersion: status === 'AUTHENTICATED' ? '2026.11' : null,
  acceptedPrivacyVersion: status === 'AUTHENTICATED' ? '2026.11' : null,
} as const);

describe('Ely.by public account boundary and launch gate', () => {
  it('registers every OAuth IPC command called by the frontend in the native handler', () => {
    const native = readFileSync(new URL('../src-tauri/src/main.rs', import.meta.url), 'utf8');
    const handler = native.match(/tauri::generate_handler!\[([\s\S]*?)\]/)?.[1] ?? '';
    for (const command of ['oauth_start', 'oauth_cancel', 'oauth_reopen']) {
      expect(handler.split(',').map(name => name.trim())).toContain(command);
    }
  });

  it('removes secrets and unknown fields from native account responses', () => {
    const response = normalizeAccount({
      ...account('AUTHENTICATED'),
      accessToken: 'sensitive-token',
      password: 'sensitive-password',
      clientToken: 'another-secret',
    });
    expect(response).toEqual(account('AUTHENTICATED'));
    expect(JSON.stringify(response)).not.toContain('sensitive');
    expect(() => normalizeAccount({ status: 'READY', accessToken: 'secret' })).toThrow();
  });

  it('allows installation before login and requires an account to launch a ready game', () => {
    const unauthenticated = { account: normalizeAccount(account('UNAUTHENTICATED')), loading: false };
    expect(getHomeAction({ status: 'NOT_INSTALLED' }, false, null, unauthenticated))
      .toEqual({ kind: 'install', command: 'start_installation' });
    expect(getHomeAction({ status: 'REPAIR_REQUIRED' }, false, null, unauthenticated))
      .toEqual({ kind: 'repair', command: 'repair_installation' });
    expect(getHomeAction({ status: 'READY' }, false, null, { account: null, loading: true }))
      .toEqual({ kind: 'checkingAccount', command: null });
    expect(getHomeAction({ status: 'READY' }, false, null, unauthenticated))
      .toEqual({ kind: 'authorize', command: null });
    expect(getHomeAction({ status: 'READY' }, false, null, { account: normalizeAccount(account('NEEDS_ONBOARDING')), loading: false }))
      .toEqual({ kind: 'onboarding', command: null });
    expect(getHomeAction({ status: 'READY' }, false, null, { account: normalizeAccount(account('AUTHENTICATED')), loading: false }))
      .toEqual({ kind: 'play', command: 'launch_minecraft' });
  });

  it('formats country codes and translates native account errors', () => {
    expect(validCountry('kg')).toBe(true);
    expect(validCountry('A')).toBe(false);
    expect(validCountry('ZZ')).toBe(false);
    expect(countryFlag('KG')).toBe('🇰🇬');
    expect(accountErrorText('SESSION_EXPIRED')).toContain('Сессия');
    expect(accountErrorText('AUTHLIB_REPAIR_REQUIRED')).toContain('восстановление игры');
  });

  it('shows the official Ely.by and skin-management actions only in the signed-in account area', () => {
    const renderAccount = (status: 'UNAUTHENTICATED' | 'NEEDS_ONBOARDING' | 'AUTHENTICATED') =>
      renderToStaticMarkup(createElement(AccountSettings, {
        launcher: { state: { status: 'READY' }, account: account(status), accountLoading: false, accountPending: null } as unknown as Parameters<typeof AccountSettings>[0]['launcher'],
        onRequestLogin: () => {},
      }));
    const signedIn = renderAccount('AUTHENTICATED');
    expect(signedIn).toContain('Перейти на Ely.by');
    expect(signedIn).toContain('Управление скинами на Ely.by');
    expect(signedIn).toContain('Официальный сайт Ely.by');
    const signedOut = renderAccount('UNAUTHENTICATED');
    expect(signedOut).not.toContain('Управление скинами на Ely.by');
    expect(signedOut).not.toContain('Официальный сайт Ely.by');
  });

  it('shows Ely.by registration only before authentication, without documentation or technical links', () => {
    const renderWizard = (status: 'UNAUTHENTICATED' | 'NEEDS_ONBOARDING' | 'AUTHENTICATED') =>
      renderToStaticMarkup(createElement(AuthWizard, {
        launcher: {
          account: account(status), accountPending: null, accountError: null,
        } as unknown as Parameters<typeof AuthWizard>[0]['launcher'],
        onClose: () => {}, onAuthenticated: () => {},
      }));
    const login = renderWizard('UNAUTHENTICATED');
    expect(login).toContain('Войти через Ely.by');
    expect(login).toContain('Войти по почте и паролю');
    expect(login).not.toContain('type="password"');
    expect(login).not.toContain('auth-brand');
    expect(login).toContain('Зарегистрироваться на Ely.by');
    expect(login).toContain('href="https://ely.by/"');
    expect(login).toContain('target="_blank" rel="noopener noreferrer"');
    expect(login).not.toMatch(/Документация Ely\.by|Authlib-injector|LUMINANTS \/ ELY\.BY/);

    const onboarding = renderWizard('NEEDS_ONBOARDING');
    expect(onboarding).not.toContain('Зарегистрироваться на Ely.by');
    expect(onboarding).not.toContain('panel-footer');
    expect(onboarding).not.toMatch(/Документация Ely\.by|Authlib-injector|LUMINANTS \/ ELY\.BY/);
    expect(onboarding).not.toMatch(/<details\b|<summary\b/);
    expect(onboarding).toContain('Правила сообщества');
    expect(onboarding).toContain('Политика конфиденциальности');
    expect(onboarding.match(/href="https:\/\/example\.com\/"/g)).toHaveLength(2);
    expect(onboarding.match(/type="checkbox"[^>]*required=""/g)).toHaveLength(2);
    expect(onboarding).not.toContain('Окончательные документы проекта пока не опубликованы');
    expect(onboarding).toContain('auth-link--cyber');

    const authenticated = renderWizard('AUTHENTICATED');
    expect(authenticated).not.toContain('Зарегистрироваться на Ely.by');
    expect(authenticated).not.toContain('panel-footer');
  });

  it('reports native opener failures and succeeds on retry without changing the URL', async () => {
    const url = 'https://example.com/';
    const seen: string[] = [];
    expect(await tryOpenExternalUrl(url, async next => {
      seen.push(next);
      throw new Error('opener blocked by capabilities');
    })).toBe(false);
    expect(await tryOpenExternalUrl(url, async next => { seen.push(next); })).toBe(true);
    expect(seen).toEqual([url, url]);
  });
});
