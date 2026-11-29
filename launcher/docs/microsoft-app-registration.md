# Microsoft desktop app registration

Luminants uses OAuth 2.0 Authorization Code with PKCE (S256) through the system browser. The Rust backend uses the Microsoft `consumers` authority, Xbox Live/XSTS and Minecraft Services. The desktop app is a **public client** and cannot keep a confidential client secret.

## Configure your own application

1. Sign in to the [Microsoft Entra admin center](https://entra.microsoft.com/) as the authorized application owner. Open **App registrations > New registration**. Choose a name and a supported account type that includes personal Microsoft accounts (personal accounts only is sufficient for the current launcher).
2. Copy the **Application (client) ID** from Overview. Do not use the object ID, tenant ID or another launcher's client ID.
3. Under **Authentication > Add a platform > Mobile and desktop applications**, add the custom redirect `http://localhost:4528/microsoft/callback`. Enable public client flows if the registration requires it. Do not register the callback as Web or SPA, enable implicit grants or create a client secret for this flow.
4. The launcher requests delegated `XboxLive.signin offline_access`; grant the required consent through the legitimate user flow and obtain any Xbox/Minecraft application approvals applicable to the registration. Do not substitute Microsoft Graph permissions for Xbox permissions. Entra registration alone does not prove Minecraft Services will authorize this application.
5. Configure the exact client ID and redirect below, then rebuild the native application. Port 4528 must be available on the test machine. The backend listens on IPv4 loopback (`127.0.0.1`) while the registered browser redirect uses `localhost`; verify the system browser can reach it.

Microsoft documentation: [desktop platform registration](https://learn.microsoft.com/en-us/entra/identity-platform/scenario-desktop-app-registration), [redirect URI restrictions](https://learn.microsoft.com/en-us/entra/identity-platform/reply-url), [authorization code and PKCE](https://learn.microsoft.com/en-us/entra/identity-platform/v2-oauth2-auth-code-flow).

## Local configuration

Copy `.env.example` to `.env` (do not overwrite an existing file without checking). Set only these public configuration fields, without quotes:

```dotenv
LUMINANTS_MICROSOFT_CLIENT_ID=YOUR-REGISTERED-APPLICATION-GUID
LUMINANTS_MICROSOFT_REDIRECT_URI=http://localhost:4528/microsoft/callback
```

The mock helpers export these two fields. For ordinary builds set them explicitly in the shell environment before invoking Tauri; the native code also accepts runtime overrides. On Linux keep `.env` owner-only (`chmod 600 .env`), on Windows restrict access to the current user. Do not source arbitrary `.env` files or use `VITE_` variables for credentials. If a confidential secret was previously created or shared for this desktop client, revoke it at the registration and remove it from local configuration; it is never required by PKCE.

## Session persistence

- Linux: a running, unlocked Secret Service provider on the user's D-Bus session (for example GNOME Keyring or a compatible KWallet configuration) is required. The keyring library uses encrypted Secret Service sessions. Minimal/headless environments may not have a usable provider.
- Windows: the native generic Credential Manager entry is used under the current OS user. A 2560-byte limit applies to the entire serialized record; oversized records are rejected.
- The vault record contains only the refresh token, public client ID and Minecraft UUID. The Minecraft access token stays in Rust process memory. Frontend state contains account profile metadata, never the tokens. No plaintext fallback or automatic credential-file migration exists.
- On initialization, saved credentials are refreshed and entitlement/profile checks repeated; the UUID and registration must match. On failure the launcher remains signed out and surfaces an account warning. Successful refresh replaces the stored token. Vault write failures prevent accepting a new session. Logout deletes the saved record first; if deletion fails, an error is returned rather than reporting a successful sign-out.
- Logout is local to this launcher. It does not revoke Microsoft's already-issued access tokens or sign out the system browser. Multiple simultaneous launcher processes are not guaranteed to coordinate credential writes.

## Diagnose failures without revealing credentials

The loopback callback now serves an isolated, styled Luminants verification page. It clears the OAuth authorization code from the browser address bar and keeps a local HTTP response open while Rust checks Xbox/XSTS, Minecraft Java ownership, and the Java profile. Only after successful validation and secure session storage does the page display the Java nickname, UUID and available XUID. A missing Java entitlement or profile produces an error page; no bearer/refresh tokens or authorization codes are embedded in the result. The desktop profile panel exposes the same verified identifiers and local sign-out. If the application cannot open the callback, check port 4528, browser localhost routing and the configured redirect path. For cancellation, retry using the launcher rather than manually copying callback URLs. An Xbox/XSTS error can require creating an Xbox profile or resolving family/region/age restrictions. A missing Java entitlement or profile is not a successful login. Never bypass these checks or switch to another app's identity.

### Minecraft Services returns HTTP 403 after successful Microsoft and Xbox sign-in

The flow calls `POST https://api.minecraftservices.com/authentication/login_with_xbox` **before** `GET /entitlements/mcstore`. A 403 here does **not** establish whether the player owns Java Edition. Earlier Luminants versions described every 403 as app rejection; the backend now distinguishes known responses without exposing arbitrary provider messages:

- `errorMessage` containing **Invalid app registration**: Minecraft Services refused the Luminants Microsoft Client ID. The application requires Mojang's **Java Edition game-service API AppID review**. Submit the **public Application (client) ID** via [Minecraft's AppID review form](https://aka.ms/mce-reviewappid) (also described at [Minecraft Help](https://help.minecraft.net/hc/en-us/articles/16254801392141)). Do not submit a client secret, private account data or authorization tokens. Approval is separate from Entra registration and is not guaranteed; it must be granted by the service operator.
- `details.reason` equal to **ACCOUNT_SUSPENDED**: Minecraft Services reports an account restriction; check the player's account through official Minecraft support. Do not present this as a missing license or AppID rejection.
- Other 403: display an unspecified Minecraft Services refusal and the stage reached. The server's arbitrary error body is not shown or logged, and Java ownership is still **unverified**.

Successful Microsoft OAuth, Xbox Live and XSTS steps show the user has passed those stages, not that Mojang's restricted Minecraft APIs will accept the launcher's application registration. Fixing the Entra redirect or trying another Microsoft account does not approve the Luminants AppID. Do not borrow another launcher's Client ID, generate offline profiles or bypass entitlement verification to work around 403.

### Microsoft returns an OAuth code, but the launcher still says registration is invalid

If the browser reaches `http://localhost:4528/microsoft/callback` with a `code` parameter, the localhost listener and the authorization-stage redirect worked. The error may be from the subsequent Microsoft token exchange, before Xbox or the Minecraft license checks. Previously the launcher combined `invalid_client`, `unauthorized_client` and `redirect_uri_mismatch` into one generic error. It now recognizes safe numeric AADSTS codes from the Microsoft JSON response without displaying raw `error_description`, trace IDs or credentials.

In the same **App registrations** entry whose Application (client) ID is configured in `.env`, open **Authentication** and verify that the exact URI `http://localhost:4528/microsoft/callback` appears under **Mobile and desktop applications**, not only under **Web** or **Single-page application**. Enable **Allow public client flows** if required, save the change and retry sign-in through the launcher. The application must accept personal Microsoft accounts. `AADSTS7000218` means Microsoft is expecting a confidential-client credential; for a desktop PKCE app, correct the platform/flow instead of supplying a client secret. `AADSTS50011` or `AADSTS70004` indicates a redirect mismatch; `AADSTS700016` points to an invalid/unavailable application ID. This must be changed in the Entra registration: modifying the local redirect without registering it cannot fix the service configuration.

The local `.env` must contain only the **public** `LUMINANTS_MICROSOFT_CLIENT_ID` and `LUMINANTS_MICROSOFT_REDIRECT_URI`. Remove obsolete `LUMINANTS_MICROSOFT_CLIENT_SECRET` and `LUMINANTS_XBOX_REDIRECT_URI` entries; the launcher neither uses nor requires them. **Revoke any previously exposed client secret in Entra**; deleting it locally does not revoke it. Never put a secret in a desktop binary or source control. After changing the public client ID, restart/rebuild the launcher with the updated environment. The result of the new login attempt must be checked separately; offline tests cannot certify Entra's registration.

Do not paste OAuth callback query strings, authorization codes, token responses or client secrets into issue reports. The [manual acceptance checklist](verification.md) defines the evidence required on each OS. Neither a successful offline test nor a registered application proves the real OAuth exchange works.
