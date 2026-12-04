# Luminants Launcher — verification and release acceptance

The current architecture uses **direct Ely.by OAuth 2.0 (Authorization Code + PKCE S256)** from Rust, with Yggdrasil as a password/TOTP fallback. The registered public desktop client ID is `Luminants`. Minecraft 26.2, Fabric Loader 0.20.1 and Java 25 are installed and integrity-checked separately from authorization. `Luminants Backend` is not contacted to register, authenticate, refresh or launch an account. Competitive features are outside the launcher's responsibility.

## Automated checks

Run these commands in `launcher/`:

```sh
pnpm install --frozen-lockfile
pnpm build
pnpm test
python3 -m unittest discover -s tests -v
python3 scripts/verify_remote_pins.py
cargo test --manifest-path src-tauri/Cargo.toml --locked
cargo fmt --manifest-path src-tauri/Cargo.toml --check
cargo clippy --manifest-path src-tauri/Cargo.toml --all-targets --locked -- -D warnings
pnpm tauri build --debug --no-bundle
```

The pinned `authlib-injector` is **v1.2.8, build 56**, fetched from the author's HTTPS artifact service **during installation or repair, regardless of Ely.by login state**, with SHA-256 `9c7f4343e6c82034958ffb48c14a2cb0c85928be7283103ce17da00c6d5a7b10`. The published manifest and a real downloaded archive independently matched this digest on 29 November 2026. A game install is not READY until both managed game files and `cache/authlib-injector-1.2.8.jar` pass verification. An existing installation without the JAR automatically repairs on startup; damaged or missing JARs detected at Play require Repair. Game launch performs an **offline-only** checksum verification of the cached JAR and must not download it. The jar is passed as `-javaagent:<verified-path>=ely.by`; no library in the installed Minecraft client is patched. This does not promise offline Minecraft launch: Mojang metadata and Ely.by session validation still involve network requests. Upstream references: [Ely.by launcher auth](https://docs.ely.by/ru/minecraft-auth.html), [Ely.by authlib-injector](https://docs.ely.by/ru/authlib-injector.html), [pinned agent release](https://github.com/yushijinhun/authlib-injector/releases/tag/v1.2.8).

## OAuth provider contract

Live discovery was checked on 4 December 2026 at `https://account.ely.by/.well-known/oauth-authorization-server`. It advertises S256, authorization code and refresh grants, and `none` for token/revocation client authentication. The registered application must be a desktop public client. The authorization URL is `https://account.ely.by/oauth2/v1`; token and revocation URLs are `/api/oauth2/v1/token` and `/api/oauth2/v1/revoke` on the same HTTPS origin. The profile endpoint is `/api/account/v1/info`. No email scope is requested. The current upstream refresh grant supports non-expiring access tokens used as refresh tokens when `offline_access` is granted; the launcher also handles explicit expiry and rotated refresh tokens. Credentials are stored only in OS keyring records. The listener accepts one validated callback, checks the issuer, state, path and host, and closes on completion or after a five-minute timeout.

References: [Ely.by OAuth documentation](https://docs.ely.by/en/oauth.html), [provider discovery](https://account.ely.by/.well-known/oauth-authorization-server), [upstream OAuth refresh implementation](https://github.com/elyby/accounts/blob/master/common/components/OAuth2/Grants/RefreshTokenGrant.php). Public metadata and mock tests do not prove that the specific registered client can complete a real login.

## Real-account acceptance checklist

An automated test using a mocked Ely.by response cannot prove that an account or Minecraft works. Complete these checks on **both Windows x64 and Linux x86_64** before releasing the launcher:

- [ ] OAuth: choose “Войти через Ely.by”, confirm the system browser opens the registered `Luminants` application, authorize it, and verify the loopback callback completes login and onboarding.
- [ ] OAuth: cancel, reopen the browser, retry after timeout, restart to restore the account, and revoke the session from Ely.by; verify the launcher rejects revoked credentials.
- [ ] OAuth: launch the managed Minecraft installation and confirm that an Ely.by online-mode server accepts the authenticated UUID.
- [ ] First login with an actual Ely.by account and a correct password. Confirm public nickname and UUID match the selected profile.
- [ ] Incorrect password: clear error, no authorization or secret persistence.
- [ ] Protected account prompts for TOTP and accepts a valid six-digit code; invalid code remains unverified.
- [ ] Relaunch the app and confirm keyring-backed session restoration, validation and persistent client token.
- [ ] Refresh an expired or rejected access token without retaining the password; network errors never appear as successful validation.
- [ ] Unavailable Ely.by, HTTP rate limits and malformed responses fail safely with an actionable error and bounded timeout.
- [ ] First onboarding: required community rules and privacy consents, country flag and saved preferences by Ely.by UUID.
- [ ] Relaunch/login again: welcome-back greeting and previous flag. Changing the nickname at Ely.by preserves local consent under the same UUID.
- [ ] Change flag from Account settings, restart, confirm it persisted. Incrementing a consent version requires renewed acceptance.
- [ ] Logout: invalidation on Ely.by and local session cleared; re-login required. With Ely.by offline, the launcher clears its local session and reports remote revocation failure.
- [ ] Fresh machine without Minecraft installs the managed build automatically even without an Ely.by login.
- [ ] Fresh install downloads the pinned authlib-injector before READY without Ely.by credentials. Restart; verify the JAR is reused and Play never downloads it.
- [ ] Delete or corrupt `cache/authlib-injector-1.2.8.jar` in a previously installed game. On startup automatic Repair must restore it. Repeat while the launcher remains open: Play must be blocked and Repair offered. With the artifact host unavailable, failed repair must never report READY.
- [ ] Existing damaged installation repairs automatically, quarantines unauthorized mod JARs and preserves resource packs and saves.
- [ ] Pause, resume and restart installation; interrupt downloads and retry with a corrupt or missing cached file.
- [ ] Verified installation but unauthenticated player shows `АВТОРИЗУЙТЕСЬ`; incomplete onboarding is required before play.
- [ ] Launch Minecraft 26.2 with Java 25 and Fabric using Ely.by `selectedProfile.name`, `selectedProfile.id`, and a **freshly validated** access token. Confirm the authlib-injector agent starts and an Ely.by online-mode server accepts the session.
- [ ] Attempt to override nickname, UUID, accessToken, classpath and javaagent through user launch/JVM options; reject unsafe options.
- [ ] Game stdout/stderr and UI must not reveal the access token, password or TOTP, including in diagnostics.
- [ ] Inspect Windows Credential Manager and Linux Secret Service for secrets; confirm no access token in JSON, localStorage, installation plan or text logs.
- [ ] Preserve the original `LoadingOverlay` entrance, waiting loop and exit on success, invalid password and TOTP.
- [ ] Verify native window behavior, file paths with spaces, app packaging and signed distribution on both operating systems.

## Important limits

A real Ely.by identity is not a Microsoft/Mojang license or entitlement check. Ely.by does not require the launcher to implement Microsoft OAuth. User preferences (country and consent versions) may be stored locally; passwords and access tokens belong in the operating system's secret store. On Linux, a functional Secret Service implementation must be present for persistent login; the launcher deliberately has no plaintext fallback. These requirements also apply to production Windows builds, where the Windows credential store is used.

**Consent content needs product approval before publication.** The repository currently has no separately approved community rules or privacy policy. The Russian onboarding descriptions are short draft texts embedded in `src/i18n/ru.ts` and versioned as `2026.11`; the final policy owner must approve or replace the text, then increment its version if substantive wording changes. The checkbox records only that exact displayed version locally for the Ely.by UUID.

For historical test data and previously used Microsoft OAuth code, see [earlier checkpoint](validation-2026-11-29.md) and [follow-up checkpoint](validation-2026-11-29-continuation.md); those reports are not evidence for the new Ely.by architecture. Old `cc.luminants.launcher.microsoft` credential-store records, if any, are never read or migrated. They can be removed by users through their operating-system credential manager without affecting installed Minecraft files.

**Release gate:** The launcher is not production-ready until the above real-account and actual-game tests pass on Windows and Linux. Source builds, unit tests, mocks, upstream metadata checks, and an authlib-injector checksum match alone are insufficient to claim end-to-end compatibility.
