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

The loopback callback now serves an isolated, styled Luminants verification page. It clears the OAuth authorization code from the browser address bar and keeps a local HTTP response open while Rust checks Xbox/XSTS, Minecraft Java ownership, and the Java profile. Only after successful validation and secure session storage does the page display the Java nickname, UUID and available XUID. A missing Java entitlement or profile produces an error page; no bearer/refresh tokens or authorization codes are embedded in the result. The desktop profile panel exposes the same verified identifiers and local sign-out. If the application cannot open the callback, check port 4528, browser localhost routing and the configured redirect path. For cancellation, retry using the launcher rather than manually copying callback URLs. An Xbox/XSTS error can require creating an Xbox profile or resolving family/region/age restrictions. A Minecraft Services HTTP 403 may mean the application has not been approved; a missing Java entitlement or profile is not a successful login. Never bypass these checks or switch to another app's identity.

Do not paste OAuth callback query strings, authorization codes, token responses or client secrets into issue reports. The [manual acceptance checklist](verification.md) defines the evidence required on each OS. Neither a successful offline test nor a registered application proves the real OAuth exchange works.
