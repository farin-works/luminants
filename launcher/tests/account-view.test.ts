import { describe, expect, it } from 'vitest';
import { accountView } from '../src/account-view';

describe('verified Java profile', () => {
  const valid = { username: 'Arkfarin', uuid: '0123456789abcdef0123456789abcdef', xuid: '2535400000000000' };
  it('shows only verified profile fields', () => {
    expect(accountView(valid, null)).toEqual({
      licensed: true, missingLicense: false,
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
    expect(view.username).toBeNull();
  });
  it('rejects invalid IPC profile fields', () => {
    expect(accountView({ ...valid, username: '<script>' }, null).licensed).toBe(false);
    expect(accountView({ ...valid, uuid: 'wrong' }, null).licensed).toBe(false);
  });
});
