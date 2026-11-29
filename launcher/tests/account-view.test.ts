import { describe, expect, it } from 'vitest';
import { accountView } from '../src/account-view';

describe('verified Java profile', () => {
  const valid = { username: 'Arkfarin', uuid: '0123456789abcdef0123456789abcdef', xuid: '2535400000000000' };
  it('shows only verified profile fields', () => {
    expect(accountView(valid, null)).toEqual({
      licensed: true, missingLicense: false, registrationError: false, minecraftAccessDenied: false,
      username: valid.username, uuid: valid.uuid, xuid: valid.xuid,
    });
  });
  it('does not fabricate a missing Xbox XUID', () => {
    expect(accountView({ ...valid, xuid: '' }, null).xuid).toBeNull();
    expect(accountView({ ...valid, xuid: 'not-an-id' }, null).xuid).toBeNull();
  });
  it('shows the missing Java license without treating the account as verified', () => {
    const view = accountView(null, 'This Microsoft account does not have Minecraft Java Edition ownership');
    expect(view.licensed).toBe(false);
    expect(view.missingLicense).toBe(true);
    expect(view.registrationError).toBe(false);
    expect(view.minecraftAccessDenied).toBe(false);
    expect(view.username).toBeNull();
  });
  it('identifies misconfigured native OAuth registration without claiming a missing license', () => {
    const view = accountView(null, 'AADSTS7000218: Microsoft requires a client secret for a confidential application');
    expect(view.licensed).toBe(false);
    expect(view.missingLicense).toBe(false);
    expect(view.registrationError).toBe(true);
    expect(view.minecraftAccessDenied).toBe(false);
    expect(accountView(null, 'Microsoft rejected the redirect URI').registrationError).toBe(true);
    expect(accountView(null, 'Microsoft sign-in timed out').registrationError).toBe(false);
  });
  it('distinguishes Minecraft Services app denial from missing Java ownership', () => {
    const notice = 'Minecraft Services rejected the Luminants Client ID (HTTP 403: Invalid app registration)';
    const view = accountView(null, notice);
    expect(view.minecraftAccessDenied).toBe(true);
    expect(view.licensed).toBe(false);
    expect(view.missingLicense).toBe(false);
    expect(view.registrationError).toBe(false);
    expect(accountView(null, 'Minecraft authentication rejected (HTTP 403) after Xbox XSTS').minecraftAccessDenied).toBe(true);
    expect(accountView(null, 'Minecraft Services reported ACCOUNT_SUSPENDED (HTTP 403)').minecraftAccessDenied).toBe(false);
  });
  it('rejects invalid IPC profile fields', () => {
    expect(accountView({ ...valid, username: '<script>' }, null).licensed).toBe(false);
    expect(accountView({ ...valid, uuid: 'wrong' }, null).licensed).toBe(false);
  });
});
