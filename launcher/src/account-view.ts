import type { LauncherAccount } from './launcher';

export type AccountView = {
  licensed: boolean;
  missingLicense: boolean;
  registrationError: boolean;
  minecraftAccessDenied: boolean;
  username: string | null;
  uuid: string | null;
  xuid: string | null;
};

export function accountView(account: LauncherAccount | null, notice: string | null): AccountView {
  // Rust only publishes an account after Java entitlement and profile checks.
  // Reject malformed or stale IPC data instead of inventing player details.
  const username = typeof account?.username === 'string' && /^[a-zA-Z0-9_]{3,16}$/.test(account.username)
    ? account.username : null;
  const uuid = typeof account?.uuid === 'string' && /^[0-9a-f]{32}$/i.test(account.uuid)
    ? account.uuid : null;
  const licensed = username !== null && uuid !== null;
  const xuid = licensed && typeof account?.xuid === 'string' && /^[0-9]{1,32}$/.test(account.xuid)
    ? account.xuid : null;
  return {
    licensed,
    missingLicense: !licensed && typeof notice === 'string'
      && notice.includes('does not have Minecraft Java Edition ownership'),
    registrationError: !licensed && typeof notice === 'string'
      && /AADSTS7000218|AADSTS700016|AADSTS50011|AADSTS70004|\binvalid_client\b|\bunauthorized_client\b|redirect URI/.test(notice),
    minecraftAccessDenied: !licensed && typeof notice === 'string'
      && /Invalid app registration|Minecraft authentication rejected \(HTTP 403\)/.test(notice),
    username,
    uuid,
    xuid,
  };
}
