//! Ely.by OAuth and Yggdrasil authentication. All secrets live in the operating system
//! credential store; the only disk state is per-player onboarding consent.
//!
//! Do not derive Debug or Serialize for GameSession, or expose it through IPC.

mod oauth;

use rand::RngCore;
use reqwest::{redirect::Policy, Client, StatusCode};
use serde::{Deserialize, Serialize};
use serde_json::json;
use std::{
    collections::BTreeMap,
    fs,
    io::{Read, Write},
    path::{Component, Path, PathBuf},
    time::Duration,
};
use tokio::sync::Mutex;

const AUTH_URL: &str = "https://authserver.ely.by";
const KEYRING_SERVICE: &str = "org.luminants.launcher.elyby";
const KEYRING_USER: &str = "minecraft-account";
const ONBOARDING_FILE: &str = "elyby-onboarding-v1.json";
const MAX_RESPONSE_BYTES: usize = 64 * 1024;
const MAX_CONSENT_BYTES: u64 = 64 * 1024;

pub const RULES_VERSION: &str = "2026.11";
pub const PRIVACY_VERSION: &str = "2026.11";

pub struct AuthService {
    client: Client,
    config_directory: PathBuf,
    // Serialize all credential-store and account operations, including
    // profile switches and token rotation, within this launcher process.
    gate: Mutex<()>,
    oauth: oauth::Flow,
}

#[derive(Clone, Serialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct AccountView {
    pub status: String,
    pub nickname: Option<String>,
    pub uuid: Option<String>,
    pub country_code: Option<String>,
    pub accepted_rules_version: Option<String>,
    pub accepted_privacy_version: Option<String>,
}

/// Internal to Rust game launch; never serialize or emit its access token.
pub struct GameSession {
    pub name: String,
    pub uuid: String,
    pub access_token: String,
}

#[derive(Clone, Serialize, Deserialize)]
struct Profile {
    id: String,
    name: String,
}

#[derive(Clone, Copy, Default, PartialEq, Eq, Serialize, Deserialize)]
enum AuthProvider {
    #[default]
    ElyByYggdrasil,
    ElyByOAuth,
}

#[derive(Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
struct Credentials {
    version: u8,
    #[serde(default)]
    provider: AuthProvider,
    #[serde(default)]
    refresh_token: Option<String>,
    #[serde(default)]
    expires_at: Option<u64>,
    client_token: String,
    #[serde(default)]
    access_token: Option<String>,
    #[serde(default)]
    profile: Option<Profile>,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct TokenResponse {
    access_token: String,
    client_token: String,
    selected_profile: Option<Profile>,
    available_profiles: Option<Vec<Profile>>,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct AuthError {
    error_message: Option<String>,
}

#[derive(Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
struct Consent {
    country_code: String,
    accepted_rules_version: String,
    accepted_privacy_version: String,
}

#[derive(Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
struct ConsentStore {
    schema_version: u8,
    accounts: BTreeMap<String, Consent>,
}

impl Default for ConsentStore {
    fn default() -> Self {
        Self {
            schema_version: 1,
            accounts: BTreeMap::new(),
        }
    }
}

impl Credentials {
    fn fresh() -> Self {
        let mut entropy = [0u8; 32];
        rand::rngs::OsRng.fill_bytes(&mut entropy);
        Self {
            version: 1,
            provider: AuthProvider::ElyByYggdrasil,
            refresh_token: None,
            expires_at: None,
            client_token: hex::encode(entropy),
            access_token: None,
            profile: None,
        }
    }

    fn valid(&self) -> bool {
        self.version == 1
            && self.client_token.len() == 64
            && self
                .client_token
                .bytes()
                .all(|byte| byte.is_ascii_hexdigit())
            && self.access_token.as_deref().is_none_or(valid_access_token)
            && match self.provider {
                AuthProvider::ElyByYggdrasil => {
                    self.refresh_token.is_none() && self.expires_at.is_none()
                }
                AuthProvider::ElyByOAuth => {
                    self.access_token.is_some()
                        && self
                            .refresh_token
                            .as_deref()
                            .is_some_and(valid_access_token)
                }
            }
            && match (&self.access_token, &self.profile) {
                (Some(_), Some(profile)) => valid_profile(profile),
                (None, None) => true,
                _ => false,
            }
    }

    fn clear_session(&mut self) {
        self.access_token = None;
        self.profile = None;
        self.provider = AuthProvider::ElyByYggdrasil;
        self.refresh_token = None;
        self.expires_at = None;
    }
}

impl AuthService {
    pub fn new(config_directory: PathBuf) -> Result<Self, String> {
        // keyring falls back to an in-memory mock on unsupported targets;
        // such a store must never be used for production credentials.
        #[cfg(not(any(target_os = "linux", target_os = "windows")))]
        return Err("KEYRING_UNSUPPORTED".into());
        safe_config_directory(&config_directory)?;
        fs::create_dir_all(&config_directory).map_err(|_| "ONBOARDING_IO_ERROR")?;
        safe_config_directory(&config_directory)?;
        let client = Client::builder()
            .connect_timeout(Duration::from_secs(5))
            .timeout(Duration::from_secs(12))
            .redirect(Policy::none())
            .user_agent("LuminantsLauncher/0.1 Elyby")
            .build()
            .map_err(|_| "AUTH_CLIENT_ERROR")?;
        Ok(Self {
            client,
            config_directory,
            gate: Mutex::new(()),
            oauth: oauth::Flow::default(),
        })
    }

    pub async fn account_state(&self) -> Result<AccountView, String> {
        let _lock = self.gate.lock().await;
        let credentials = match read_credentials().await? {
            Some(credentials) => credentials,
            None => {
                // Initialize the permanent random clientToken when the
                // launcher first loads account state. It persists across
                // failed logins, restarts and ordinary account logout.
                let credentials = Credentials::fresh();
                write_credentials(&credentials).await?;
                credentials
            }
        };
        if credentials.access_token.is_none() {
            return Ok(AccountView::unauthenticated());
        }
        match self.refresh_and_validate(credentials).await {
            Ok(verified) => self.view(&verified),
            Err(error) if error == "SESSION_EXPIRED" => Ok(AccountView::unauthenticated()),
            Err(error) => Err(error),
        }
    }

    pub async fn login(
        &self,
        username: &str,
        password: &str,
        totp: Option<&str>,
    ) -> Result<AccountView, String> {
        let _lock = self.gate.lock().await;
        if username.trim() != username
            || username.is_empty()
            || username.len() > 254
            || username.chars().any(char::is_control)
            || password.is_empty()
            || password.len() > 1024
            || password.chars().any(|c| c == '\0')
        {
            return Err("INVALID_LOGIN_INPUT".into());
        }
        if totp.is_some_and(|code| code.len() != 6 || !code.bytes().all(|b| b.is_ascii_digit())) {
            return Err("INVALID_TOTP".into());
        }
        let mut credentials = match read_credentials().await? {
            Some(credentials) => credentials,
            None => {
                let credentials = Credentials::fresh();
                write_credentials(&credentials).await?;
                credentials
            }
        };
        let combined = totp.map(|code| format!("{password}:{code}"));
        let password_for_request = combined.as_deref().unwrap_or(password);
        let (status, body) = self
            .post(
                "/auth/authenticate",
                json!({
                    "username": username,
                    "password": password_for_request,
                    "clientToken": credentials.client_token,
                    "requestUser": false
                }),
            )
            .await?;
        if status != StatusCode::OK {
            return Err(login_failure(status, &body, totp.is_some()).into());
        }
        let (access_token, profile) = parse_token_response(&body, &credentials.client_token)?;
        // Authenticate responses are untrusted until the session server has
        // explicitly accepted the returned access token.
        let (validation_status, _) = self
            .post("/auth/validate", json!({"accessToken": access_token}))
            .await?;
        if validation_status != StatusCode::OK {
            return Err(if invalid_token(validation_status) {
                "AUTH_FAILED"
            } else {
                service_error(validation_status)
            }
            .into());
        }
        credentials.clear_session();
        credentials.access_token = Some(access_token);
        credentials.profile = Some(profile);
        // A new token must be persisted before the caller sees AUTHENTICATED.
        write_credentials(&credentials).await?;
        self.view(&credentials)
    }

    pub async fn complete_onboarding(
        &self,
        country: &str,
        rules: &str,
        privacy: &str,
    ) -> Result<AccountView, String> {
        let _lock = self.gate.lock().await;
        if !valid_country(country) {
            return Err("INVALID_COUNTRY".into());
        }
        if rules != RULES_VERSION || privacy != PRIVACY_VERSION {
            return Err("OUTDATED_CONSENT".into());
        }
        let credentials = self.verified_account().await?;
        let profile = credentials.profile.as_ref().ok_or("UNAUTHENTICATED")?;
        let mut consents = self.read_consents()?;
        consents.accounts.insert(
            profile.id.clone(),
            Consent {
                country_code: country.into(),
                accepted_rules_version: rules.into(),
                accepted_privacy_version: privacy.into(),
            },
        );
        self.save_consents(&consents)?;
        self.view(&credentials)
    }

    pub async fn update_country(&self, country: &str) -> Result<AccountView, String> {
        let _lock = self.gate.lock().await;
        if !valid_country(country) {
            return Err("INVALID_COUNTRY".into());
        }
        let credentials = self.verified_account().await?;
        let profile = credentials.profile.as_ref().ok_or("UNAUTHENTICATED")?;
        let mut consents = self.read_consents()?;
        let consent = consents
            .accounts
            .get_mut(&profile.id)
            .filter(|consent| consent.is_current())
            .ok_or("ONBOARDING_REQUIRED")?;
        consent.country_code = country.into();
        self.save_consents(&consents)?;
        self.view(&credentials)
    }

    pub async fn logout(&self) -> Result<AccountView, String> {
        let _lock = self.gate.lock().await;
        let Some(mut credentials) = read_credentials().await? else {
            return Ok(AccountView::unauthenticated());
        };
        // Clear locally even if the server is down. This prevents an offline
        // logout from leaving an apparently active account in the launcher.
        let invalidate_result = if credentials.provider == AuthProvider::ElyByOAuth {
            self.oauth_revoke(&credentials)
                .await
                .map_err(|_| "REMOTE_LOGOUT_FAILED")
        } else if let Some(token) = credentials.access_token.as_deref() {
            match self
                .post(
                    "/auth/invalidate",
                    json!({"accessToken": token, "clientToken": credentials.client_token}),
                )
                .await
            {
                Ok((StatusCode::OK, _)) => Ok(()),
                _ => Err("REMOTE_LOGOUT_FAILED"),
            }
        } else {
            Ok(())
        };
        credentials.clear_session();
        write_credentials(&credentials).await?;
        invalidate_result.map_err(str::to_owned)?;
        Ok(AccountView::unauthenticated())
    }

    pub async fn game_session(&self) -> Result<GameSession, String> {
        let _lock = self.gate.lock().await;
        let credentials = self.verified_account().await?;
        let profile = credentials.profile.as_ref().ok_or("UNAUTHENTICATED")?;
        let consent = self.read_consents()?.accounts.remove(&profile.id);
        if !consent.is_some_and(|item| item.is_current()) {
            return Err("ONBOARDING_REQUIRED".into());
        }
        Ok(GameSession {
            name: profile.name.clone(),
            uuid: profile.id.clone(),
            access_token: credentials.access_token.ok_or("UNAUTHENTICATED")?,
        })
    }

    async fn verified_account(&self) -> Result<Credentials, String> {
        let credentials = read_credentials().await?.ok_or("UNAUTHENTICATED")?;
        self.refresh_and_validate(credentials).await
    }

    async fn refresh_and_validate(&self, credentials: Credentials) -> Result<Credentials, String> {
        if credentials.provider == AuthProvider::ElyByOAuth {
            return self.oauth_refresh(credentials).await;
        }
        refresh_and_validate_with(
            credentials,
            |route, body| self.post(route, body),
            |credentials| async move { write_credentials(&credentials).await },
        )
        .await
    }

    async fn post(
        &self,
        route: &'static str,
        body: serde_json::Value,
    ) -> Result<(StatusCode, Vec<u8>), String> {
        // Callers only use the four literal Yggdrasil endpoints.
        debug_assert!(matches!(
            route,
            "/auth/authenticate" | "/auth/refresh" | "/auth/validate" | "/auth/invalidate"
        ));
        let mut response = self
            .client
            .post(format!("{AUTH_URL}{route}"))
            .json(&body)
            .send()
            .await
            .map_err(|_| "NETWORK_ERROR")?;
        if response
            .content_length()
            .is_some_and(|len| len > MAX_RESPONSE_BYTES as u64)
        {
            return Err("INVALID_AUTH_RESPONSE".into());
        }
        let status = response.status();
        let mut bytes = Vec::new();
        while let Some(chunk) = response.chunk().await.map_err(|_| "NETWORK_ERROR")? {
            if bytes.len().saturating_add(chunk.len()) > MAX_RESPONSE_BYTES {
                return Err("INVALID_AUTH_RESPONSE".into());
            }
            bytes.extend_from_slice(&chunk);
        }
        Ok((status, bytes))
    }

    fn view(&self, credentials: &Credentials) -> Result<AccountView, String> {
        let profile = credentials.profile.as_ref().ok_or("UNAUTHENTICATED")?;
        if credentials.access_token.is_none() {
            return Err("UNAUTHENTICATED".into());
        }
        let consent = self.read_consents()?.accounts.remove(&profile.id);
        let is_current = consent.as_ref().is_some_and(Consent::is_current);
        Ok(AccountView {
            status: if is_current {
                "AUTHENTICATED"
            } else {
                "NEEDS_ONBOARDING"
            }
            .into(),
            nickname: Some(profile.name.clone()),
            uuid: Some(profile.id.clone()),
            country_code: consent.as_ref().map(|item| item.country_code.clone()),
            accepted_rules_version: consent
                .as_ref()
                .map(|item| item.accepted_rules_version.clone()),
            accepted_privacy_version: consent.map(|item| item.accepted_privacy_version),
        })
    }

    fn read_consents(&self) -> Result<ConsentStore, String> {
        let path = self.config_directory.join(ONBOARDING_FILE);
        safe_config_directory(&self.config_directory)?;
        let metadata = match fs::symlink_metadata(&path) {
            Ok(metadata) => metadata,
            Err(error) if error.kind() == std::io::ErrorKind::NotFound => {
                return Ok(ConsentStore::default());
            }
            Err(_) => return Err("ONBOARDING_IO_ERROR".into()),
        };
        if unsafe_link(&metadata) || !metadata.is_file() || metadata.len() > MAX_CONSENT_BYTES {
            return Err("ONBOARDING_IO_ERROR".into());
        }
        let mut bytes = Vec::new();
        fs::File::open(&path)
            .and_then(|file| file.take(MAX_CONSENT_BYTES + 1).read_to_end(&mut bytes))
            .map_err(|_| "ONBOARDING_IO_ERROR")?;
        if bytes.len() as u64 > MAX_CONSENT_BYTES {
            return Err("ONBOARDING_IO_ERROR".into());
        }
        let store: ConsentStore =
            serde_json::from_slice(&bytes).map_err(|_| "ONBOARDING_CORRUPT")?;
        if store.schema_version != 1
            || store.accounts.len() > 256
            || store.accounts.iter().any(|(uuid, consent)| {
                !valid_uuid(uuid)
                    || !valid_country(&consent.country_code)
                    || consent.accepted_rules_version.len() > 64
                    || consent.accepted_privacy_version.len() > 64
            })
        {
            return Err("ONBOARDING_CORRUPT".into());
        }
        Ok(store)
    }

    fn save_consents(&self, store: &ConsentStore) -> Result<(), String> {
        safe_config_directory(&self.config_directory)?;
        let destination = self.config_directory.join(ONBOARDING_FILE);
        if let Ok(metadata) = fs::symlink_metadata(&destination) {
            if unsafe_link(&metadata) || !metadata.is_file() {
                return Err("ONBOARDING_IO_ERROR".into());
            }
        }
        let encoded = serde_json::to_vec(store).map_err(|_| "ONBOARDING_IO_ERROR")?;
        if encoded.len() as u64 > MAX_CONSENT_BYTES {
            return Err("ONBOARDING_IO_ERROR".into());
        }
        let mut temporary = tempfile::NamedTempFile::new_in(&self.config_directory)
            .map_err(|_| "ONBOARDING_IO_ERROR")?;
        temporary
            .write_all(&encoded)
            .map_err(|_| "ONBOARDING_IO_ERROR")?;
        temporary
            .as_file()
            .sync_all()
            .map_err(|_| "ONBOARDING_IO_ERROR")?;
        temporary
            .persist(&destination)
            .map_err(|_| "ONBOARDING_IO_ERROR")?;
        Ok(())
    }
}

/// Always refresh even when the existing token validates successfully: Ely.by
/// returns the current profile name only with authenticate/refresh, and refresh
/// can rotate the token proactively. The two validations prevent success on an
/// unverified token. Injected IO also makes network/status branches testable
/// without sending credentials to a real server or touching the OS keyring.
async fn refresh_and_validate_with<Post, PostFuture, Save, SaveFuture>(
    mut credentials: Credentials,
    mut post: Post,
    mut save: Save,
) -> Result<Credentials, String>
where
    Post: FnMut(&'static str, serde_json::Value) -> PostFuture,
    PostFuture: std::future::Future<Output = Result<(StatusCode, Vec<u8>), String>>,
    Save: FnMut(Credentials) -> SaveFuture,
    SaveFuture: std::future::Future<Output = Result<(), String>>,
{
    let original_token = credentials
        .access_token
        .as_deref()
        .ok_or("UNAUTHENTICATED")?;
    let (status, _) = post("/auth/validate", json!({"accessToken": original_token})).await?;
    if status != StatusCode::OK && !invalid_token(status) {
        // Never call refresh as a substitute for a failed network check.
        return Err(service_error(status).into());
    }

    // A valid token must still refresh to pick up the latest nickname and a
    // rotated accessToken. An invalid one gets exactly one recovery attempt.
    let (status, body) = post(
        "/auth/refresh",
        json!({
            "accessToken": original_token,
            "clientToken": credentials.client_token,
            "requestUser": false
        }),
    )
    .await?;
    if status != StatusCode::OK {
        if invalid_token(status) {
            credentials.clear_session();
            save(credentials).await?;
            return Err("SESSION_EXPIRED".into());
        }
        // Keep the last token for a retry on 429, 5xx or a network failure,
        // but do not return an authenticated account or game session.
        return Err(service_error(status).into());
    }

    credentials = match refreshed_credentials(&credentials, &body) {
        Ok(next) => next,
        Err(error) if error == "PROFILE_MISMATCH" => {
            credentials.clear_session();
            save(credentials).await?;
            return Err(error);
        }
        Err(error) => return Err(error),
    };
    // Persist the rotated token before a second validation: the old token may
    // already have been revoked. A transient failure here must remain
    // retryable, while never producing a successful account state or launch.
    save(credentials.clone()).await?;
    let new_token = credentials
        .access_token
        .as_deref()
        .ok_or("UNAUTHENTICATED")?;
    let (status, _) = post("/auth/validate", json!({"accessToken": new_token})).await?;
    if status != StatusCode::OK {
        if invalid_token(status) {
            credentials.clear_session();
            save(credentials).await?;
            return Err("SESSION_EXPIRED".into());
        }
        return Err(service_error(status).into());
    }
    Ok(credentials)
}

impl Consent {
    fn is_current(&self) -> bool {
        valid_country(&self.country_code)
            && self.accepted_rules_version == RULES_VERSION
            && self.accepted_privacy_version == PRIVACY_VERSION
    }
}

impl AccountView {
    fn unauthenticated() -> Self {
        Self {
            status: "UNAUTHENTICATED".into(),
            nickname: None,
            uuid: None,
            country_code: None,
            accepted_rules_version: None,
            accepted_privacy_version: None,
        }
    }
}

fn valid_uuid(uuid: &str) -> bool {
    uuid.len() == 32 && uuid.bytes().all(|b| b.is_ascii_hexdigit())
}

fn valid_profile(profile: &Profile) -> bool {
    valid_uuid(&profile.id)
        && !profile.name.is_empty()
        && profile.name.len() <= 32
        && !profile.name.chars().any(char::is_control)
}

fn valid_access_token(token: &str) -> bool {
    !token.is_empty() && token.len() <= 16 * 1024 && token.bytes().all(|b| b.is_ascii_graphic())
}

fn valid_country(country: &str) -> bool {
    country.len() == 2 && country != "ZZ" && country.bytes().all(|b| b.is_ascii_uppercase())
}

fn parse_token_response(
    body: &[u8],
    expected_client_token: &str,
) -> Result<(String, Profile), String> {
    let parsed: TokenResponse =
        serde_json::from_slice(body).map_err(|_| "INVALID_AUTH_RESPONSE")?;
    if parsed.client_token != expected_client_token || !valid_access_token(&parsed.access_token) {
        return Err("INVALID_AUTH_RESPONSE".into());
    }
    let profile = match parsed.selected_profile {
        Some(profile) => profile,
        None => {
            let mut profiles = parsed
                .available_profiles
                .as_ref()
                .ok_or("NO_GAME_PROFILE")?
                .iter();
            let only = profiles.next().ok_or("NO_GAME_PROFILE")?;
            if profiles.next().is_some() {
                return Err("NO_GAME_PROFILE".into());
            }
            only.clone()
        }
    };
    if !valid_profile(&profile) {
        return Err("INVALID_AUTH_RESPONSE".into());
    }
    if parsed
        .available_profiles
        .as_ref()
        .is_some_and(|profiles| !profiles.iter().any(|available| available.id == profile.id))
    {
        return Err("INVALID_AUTH_RESPONSE".into());
    }
    Ok((parsed.access_token, profile))
}

fn refreshed_credentials(previous: &Credentials, body: &[u8]) -> Result<Credentials, String> {
    let (token, profile) = parse_token_response(body, &previous.client_token)?;
    if previous.profile.as_ref().map(|p| &p.id) != Some(&profile.id) {
        return Err("PROFILE_MISMATCH".into());
    }
    Ok(Credentials {
        version: 1,
        provider: AuthProvider::ElyByYggdrasil,
        refresh_token: None,
        expires_at: None,
        client_token: previous.client_token.clone(),
        access_token: Some(token),
        profile: Some(profile),
    })
}

fn invalid_token(status: StatusCode) -> bool {
    matches!(
        status,
        StatusCode::BAD_REQUEST | StatusCode::UNAUTHORIZED | StatusCode::FORBIDDEN
    )
}

fn login_failure(status: StatusCode, body: &[u8], supplied_totp: bool) -> &'static str {
    let message = serde_json::from_slice::<AuthError>(body)
        .ok()
        .and_then(|error| error.error_message);
    if status == StatusCode::UNAUTHORIZED
        && message.as_deref() == Some("Account protected with two factor auth.")
    {
        return "TOTP_REQUIRED";
    }
    if matches!(
        status,
        StatusCode::BAD_REQUEST | StatusCode::UNAUTHORIZED | StatusCode::FORBIDDEN
    ) {
        return if supplied_totp {
            "INVALID_TOTP"
        } else {
            "AUTH_FAILED"
        };
    }
    service_error(status)
}

fn service_error(status: StatusCode) -> &'static str {
    if status == StatusCode::TOO_MANY_REQUESTS {
        "RATE_LIMITED"
    } else {
        "AUTH_SERVICE_UNAVAILABLE"
    }
}

// Windows Credential Manager limits an individual secret to 2560 bytes. Store
// binary UTF-8 rather than UTF-16 and atomically switch a short root record to
// a fresh set of keyring-only chunks when credentials exceed that limit.
const KEYRING_CHUNK_BYTES: usize = 2000;
const KEYRING_MAX_CHUNKS: usize = 32;
const KEYRING_CHUNK_PREFIX: &str = "luminants-credentials-v2:";

fn chunk_manifest(raw: &[u8]) -> Option<(&str, usize)> {
    let raw = std::str::from_utf8(raw)
        .ok()?
        .strip_prefix(KEYRING_CHUNK_PREFIX)?;
    let (generation, count) = raw.split_once(':')?;
    let count: usize = count.parse().ok()?;
    if generation.len() != 32
        || !generation.bytes().all(|b| b.is_ascii_hexdigit())
        || !(2..=KEYRING_MAX_CHUNKS).contains(&count)
    {
        return None;
    }
    Some((generation, count))
}
fn chunk_entry(generation: &str, index: usize) -> Result<keyring::Entry, &'static str> {
    keyring::Entry::new(
        KEYRING_SERVICE,
        &format!("{KEYRING_USER}-{generation}-{index}"),
    )
    .map_err(|_| "KEYRING_ERROR")
}
fn cleanup_chunks(generation: &str, count: usize) {
    for index in 0..count {
        if let Ok(entry) = chunk_entry(generation, index) {
            let _ = entry.delete_credential();
        }
    }
}
fn decode_credentials(raw: &[u8]) -> Result<Credentials, &'static str> {
    let credentials: Credentials =
        serde_json::from_slice(raw).map_err(|_| "CREDENTIALS_CORRUPT")?;
    if !credentials.valid() {
        return Err("CREDENTIALS_CORRUPT");
    }
    Ok(credentials)
}
async fn read_credentials() -> Result<Option<Credentials>, String> {
    tokio::task::spawn_blocking(|| {
        let entry =
            keyring::Entry::new(KEYRING_SERVICE, KEYRING_USER).map_err(|_| "KEYRING_ERROR")?;
        let raw = match entry.get_secret() {
            Ok(raw) => raw,
            Err(keyring::Error::NoEntry) => return Ok(None),
            Err(_) => return Err("KEYRING_ERROR"),
        };
        if let Some((generation, count)) = chunk_manifest(&raw) {
            let mut data = Vec::new();
            for index in 0..count {
                let bytes = chunk_entry(generation, index)?
                    .get_secret()
                    .map_err(|_| "KEYRING_ERROR")?;
                if bytes.is_empty() || bytes.len() > KEYRING_CHUNK_BYTES {
                    return Err("CREDENTIALS_CORRUPT");
                }
                data.extend_from_slice(&bytes);
            }
            return decode_credentials(&data).map(Some);
        }
        if let Ok(credentials) = decode_credentials(&raw) {
            return Ok(Some(credentials));
        }
        // v1 on Windows was written by set_password (UTF-16); preserve it.
        let legacy = entry.get_password().map_err(|_| "CREDENTIALS_CORRUPT")?;
        decode_credentials(legacy.as_bytes()).map(Some)
    })
    .await
    .map_err(|_| "KEYRING_ERROR".to_owned())?
    .map_err(str::to_owned)
}
async fn write_credentials(credentials: &Credentials) -> Result<(), String> {
    if !credentials.valid() {
        return Err("CREDENTIALS_CORRUPT".into());
    }
    let serialized = serde_json::to_vec(credentials).map_err(|_| "CREDENTIALS_CORRUPT")?;
    tokio::task::spawn_blocking(move || {
        let entry =
            keyring::Entry::new(KEYRING_SERVICE, KEYRING_USER).map_err(|_| "KEYRING_ERROR")?;
        let old = match entry.get_secret() {
            Ok(bytes) => bytes,
            Err(keyring::Error::NoEntry) => Vec::new(),
            Err(_) => return Err("KEYRING_ERROR"),
        };
        if serialized.len() <= KEYRING_CHUNK_BYTES {
            entry.set_secret(&serialized).map_err(|_| "KEYRING_ERROR")?;
        } else {
            let count = serialized.len().div_ceil(KEYRING_CHUNK_BYTES);
            if count > KEYRING_MAX_CHUNKS {
                return Err("CREDENTIALS_CORRUPT");
            }
            let mut entropy = [0u8; 16];
            rand::rngs::OsRng.fill_bytes(&mut entropy);
            let generation = hex::encode(entropy);
            let result = (|| {
                for (index, bytes) in serialized.chunks(KEYRING_CHUNK_BYTES).enumerate() {
                    chunk_entry(&generation, index)?
                        .set_secret(bytes)
                        .map_err(|_| "KEYRING_ERROR")?;
                }
                let manifest = format!("{KEYRING_CHUNK_PREFIX}{generation}:{count}");
                entry
                    .set_secret(manifest.as_bytes())
                    .map_err(|_| "KEYRING_ERROR")
            })();
            if result.is_err() {
                cleanup_chunks(&generation, count);
            }
            result?;
        }
        if let Some((generation, count)) = chunk_manifest(&old) {
            cleanup_chunks(generation, count);
        }
        Ok(())
    })
    .await
    .map_err(|_| "KEYRING_ERROR".to_owned())?
    .map_err(str::to_owned)
}

fn unsafe_link(metadata: &fs::Metadata) -> bool {
    if metadata.file_type().is_symlink() {
        return true;
    }
    #[cfg(windows)]
    {
        use std::os::windows::fs::MetadataExt;
        // Covers Windows directory junctions and other reparse points.
        if metadata.file_attributes() & 0x400 != 0 {
            return true;
        }
    }
    false
}

fn safe_config_directory(path: &Path) -> Result<(), String> {
    if !path.is_absolute()
        || path
            .components()
            .any(|component| matches!(component, Component::ParentDir | Component::CurDir))
    {
        return Err("ONBOARDING_IO_ERROR".into());
    }
    let mut current = PathBuf::new();
    for component in path.components() {
        current.push(component.as_os_str());
        match fs::symlink_metadata(&current) {
            Ok(metadata) if unsafe_link(&metadata) || !metadata.is_dir() => {
                return Err("ONBOARDING_IO_ERROR".into());
            }
            Ok(_) => {}
            Err(error) if error.kind() == std::io::ErrorKind::NotFound => {}
            Err(_) => return Err("ONBOARDING_IO_ERROR".into()),
        }
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::{collections::VecDeque, future::ready};

    fn profile() -> Profile {
        Profile {
            id: "1234567890abcdef1234567890abcdef".into(),
            name: "LuminantsPlayer".into(),
        }
    }

    fn session_fixture() -> Credentials {
        Credentials {
            version: 1,
            provider: AuthProvider::ElyByYggdrasil,
            refresh_token: None,
            expires_at: None,
            client_token: "a".repeat(64),
            access_token: Some("original-token".into()),
            profile: Some(profile()),
        }
    }

    fn refreshed_response(name: &str, uuid: &str) -> Vec<u8> {
        serde_json::to_vec(&json!({
            "accessToken": "rotated-token",
            "clientToken": "a".repeat(64),
            "selectedProfile": { "id": uuid, "name": name }
        }))
        .unwrap()
    }

    #[test]
    fn valid_session_refreshes_and_persists_rotated_token_and_new_nickname() {
        tauri::async_runtime::block_on(async {
            let mut scripted = VecDeque::from([
                ("/auth/validate", StatusCode::OK, Vec::new()),
                (
                    "/auth/refresh",
                    StatusCode::OK,
                    refreshed_response("RenamedPlayer", &profile().id),
                ),
                ("/auth/validate", StatusCode::OK, Vec::new()),
            ]);
            let mut requests = Vec::new();
            let mut stored = Vec::new();
            let session = refresh_and_validate_with(
                session_fixture(),
                |path, body| {
                    let (expected_path, status, response) = scripted.pop_front().unwrap();
                    assert_eq!(path, expected_path);
                    requests.push((path, body));
                    ready(Ok((status, response)))
                },
                |credentials| {
                    stored.push(credentials);
                    ready(Ok(()))
                },
            )
            .await
            .unwrap();
            assert!(scripted.is_empty());
            assert_eq!(requests.len(), 3);
            assert_eq!(requests[0].1["accessToken"], "original-token");
            assert_eq!(requests[1].1["accessToken"], "original-token");
            assert_eq!(requests[1].1["clientToken"], "a".repeat(64));
            assert_eq!(requests[2].1["accessToken"], "rotated-token");
            assert_eq!(session.access_token.as_deref(), Some("rotated-token"));
            assert_eq!(session.profile.as_ref().unwrap().name, "RenamedPlayer");
            assert_eq!(stored.len(), 1);
            assert_eq!(stored[0].access_token.as_deref(), Some("rotated-token"));
            assert_eq!(stored[0].profile.as_ref().unwrap().name, "RenamedPlayer");
        });
    }

    #[test]
    fn initially_invalid_session_attempts_one_refresh_then_revalidates() {
        tauri::async_runtime::block_on(async {
            let mut scripted = VecDeque::from([
                ("/auth/validate", StatusCode::UNAUTHORIZED, Vec::new()),
                (
                    "/auth/refresh",
                    StatusCode::OK,
                    refreshed_response("RecoveredPlayer", &profile().id),
                ),
                ("/auth/validate", StatusCode::OK, Vec::new()),
            ]);
            let mut saved = Vec::new();
            let credentials = refresh_and_validate_with(
                session_fixture(),
                |path, _| {
                    let (expected, status, body) = scripted.pop_front().unwrap();
                    assert_eq!(path, expected);
                    ready(Ok((status, body)))
                },
                |new_credentials| {
                    saved.push(new_credentials);
                    ready(Ok(()))
                },
            )
            .await
            .unwrap();
            assert!(scripted.is_empty());
            assert_eq!(saved.len(), 1);
            assert_eq!(credentials.profile.unwrap().name, "RecoveredPlayer");
        });
    }

    #[test]
    fn stale_invalid_session_is_cleared_if_refresh_rejects_it() {
        tauri::async_runtime::block_on(async {
            let mut scripted = VecDeque::from([
                ("/auth/validate", StatusCode::BAD_REQUEST),
                ("/auth/refresh", StatusCode::UNAUTHORIZED),
            ]);
            let mut saved = Vec::new();
            let result = refresh_and_validate_with(
                session_fixture(),
                |path, _| {
                    let (expected, status) = scripted.pop_front().unwrap();
                    assert_eq!(path, expected);
                    ready(Ok((status, Vec::new())))
                },
                |new_credentials| {
                    saved.push(new_credentials);
                    ready(Ok(()))
                },
            )
            .await;
            assert_eq!(result.err().as_deref(), Some("SESSION_EXPIRED"));
            assert!(scripted.is_empty());
            assert_eq!(saved.len(), 1);
            assert!(saved[0].access_token.is_none());
            assert!(saved[0].profile.is_none());
            assert_eq!(saved[0].client_token, "a".repeat(64));
        });
    }

    #[test]
    fn refresh_failure_after_valid_token_never_returns_authenticated_session() {
        tauri::async_runtime::block_on(async {
            let mut scripted = VecDeque::from([
                ("/auth/validate", StatusCode::OK),
                ("/auth/refresh", StatusCode::SERVICE_UNAVAILABLE),
            ]);
            let mut saved = Vec::new();
            let result = refresh_and_validate_with(
                session_fixture(),
                |path, _| {
                    let (expected, status) = scripted.pop_front().unwrap();
                    assert_eq!(path, expected);
                    ready(Ok((status, Vec::new())))
                },
                |credentials| {
                    saved.push(credentials);
                    ready(Ok(()))
                },
            )
            .await;
            assert_eq!(result.err().as_deref(), Some("AUTH_SERVICE_UNAVAILABLE"));
            assert!(scripted.is_empty());
            assert!(saved.is_empty());
        });
    }

    #[test]
    fn rotated_token_is_retained_on_transient_second_validation_failure() {
        tauri::async_runtime::block_on(async {
            let mut scripted = VecDeque::from([
                ("/auth/validate", StatusCode::OK, Vec::new()),
                (
                    "/auth/refresh",
                    StatusCode::OK,
                    refreshed_response("RenamedPlayer", &profile().id),
                ),
                (
                    "/auth/validate",
                    StatusCode::SERVICE_UNAVAILABLE,
                    Vec::new(),
                ),
            ]);
            let mut saved = Vec::new();
            let result = refresh_and_validate_with(
                session_fixture(),
                |path, _| {
                    let (expected, status, body) = scripted.pop_front().unwrap();
                    assert_eq!(path, expected);
                    ready(Ok((status, body)))
                },
                |credentials| {
                    saved.push(credentials);
                    ready(Ok(()))
                },
            )
            .await;
            assert_eq!(result.err().as_deref(), Some("AUTH_SERVICE_UNAVAILABLE"));
            assert!(scripted.is_empty());
            assert_eq!(saved.len(), 1);
            assert_eq!(saved[0].access_token.as_deref(), Some("rotated-token"));
        });
    }

    #[test]
    fn second_validation_rejection_clears_rotated_credentials() {
        tauri::async_runtime::block_on(async {
            let mut scripted = VecDeque::from([
                ("/auth/validate", StatusCode::OK, Vec::new()),
                (
                    "/auth/refresh",
                    StatusCode::OK,
                    refreshed_response("RenamedPlayer", &profile().id),
                ),
                ("/auth/validate", StatusCode::UNAUTHORIZED, Vec::new()),
            ]);
            let mut saved = Vec::new();
            let result = refresh_and_validate_with(
                session_fixture(),
                |path, _| {
                    let (expected, status, body) = scripted.pop_front().unwrap();
                    assert_eq!(path, expected);
                    ready(Ok((status, body)))
                },
                |credentials| {
                    saved.push(credentials);
                    ready(Ok(()))
                },
            )
            .await;
            assert_eq!(result.err().as_deref(), Some("SESSION_EXPIRED"));
            assert!(scripted.is_empty());
            assert_eq!(saved.len(), 2);
            assert_eq!(saved[0].access_token.as_deref(), Some("rotated-token"));
            assert!(saved[1].access_token.is_none());
            assert!(saved[1].profile.is_none());
            assert_eq!(saved[1].client_token, "a".repeat(64));
        });
    }

    #[test]
    fn legacy_credentials_default_to_password_provider() {
        let legacy = json!({"version":1,"clientToken":"a".repeat(64),"accessToken":"legacy-token","profile":{"id":profile().id,"name":profile().name}});
        let restored = decode_credentials(&serde_json::to_vec(&legacy).unwrap()).unwrap();
        assert!(restored.provider == AuthProvider::ElyByYggdrasil);
        assert!(restored.refresh_token.is_none());
        assert!(restored.valid());
    }
    #[test]
    fn chunk_manifest_rejects_unbounded_or_invalid_keys() {
        let generation = "a".repeat(32);
        let manifest = format!("{KEYRING_CHUNK_PREFIX}{generation}:2");
        assert_eq!(
            chunk_manifest(manifest.as_bytes()),
            Some((generation.as_str(), 2))
        );
        for invalid in [
            format!("{KEYRING_CHUNK_PREFIX}{generation}:100"),
            format!("{KEYRING_CHUNK_PREFIX}../bad:2"),
            format!("{KEYRING_CHUNK_PREFIX}{generation}:0"),
        ] {
            assert!(chunk_manifest(invalid.as_bytes()).is_none());
        }
    }

    #[test]
    fn credentials_serialize_only_to_secret_store_payload() {
        let credentials = Credentials {
            version: 1,
            provider: AuthProvider::ElyByYggdrasil,
            refresh_token: None,
            expires_at: None,
            client_token: "a".repeat(64),
            access_token: Some("private_access_token".into()),
            profile: Some(profile()),
        };
        assert!(credentials.valid());
        let serialized = serde_json::to_string(&credentials).unwrap();
        assert!(serialized.contains("private_access_token"));
        assert!(!serialized.contains("password"));
        let view = AccountView {
            status: "AUTHENTICATED".into(),
            nickname: Some(profile().name),
            uuid: Some(profile().id),
            country_code: Some("KG".into()),
            accepted_rules_version: Some(RULES_VERSION.into()),
            accepted_privacy_version: Some(PRIVACY_VERSION.into()),
        };
        let public = serde_json::to_string(&view).unwrap();
        assert!(!public.contains("private_access_token"));
        assert!(!public.contains("clientToken"));
        assert!(public.contains("\"acceptedRulesVersion\""));
    }

    #[test]
    fn totp_errors_do_not_expose_server_messages() {
        let protected = br#"{"errorMessage":"Account protected with two factor auth."}"#;
        assert_eq!(
            login_failure(StatusCode::UNAUTHORIZED, protected, false),
            "TOTP_REQUIRED"
        );
        let invalid = br#"{"errorMessage":"Invalid credentials. Invalid email or password."}"#;
        assert_eq!(
            login_failure(StatusCode::UNAUTHORIZED, invalid, true),
            "INVALID_TOTP"
        );
        assert_eq!(
            login_failure(StatusCode::UNAUTHORIZED, invalid, false),
            "AUTH_FAILED"
        );
        assert_eq!(
            login_failure(StatusCode::SERVICE_UNAVAILABLE, b"abc", false),
            "AUTH_SERVICE_UNAVAILABLE"
        );
        assert_eq!(
            login_failure(StatusCode::TOO_MANY_REQUESTS, b"", true),
            "RATE_LIMITED"
        );
    }

    #[test]
    fn token_response_verifies_identity_and_selected_profile() {
        let response = json!({
            "accessToken": "secret.jwt",
            "clientToken": "a".repeat(64),
            "selectedProfile": { "id": profile().id, "name": profile().name },
            "availableProfiles": [{ "id": profile().id, "name": profile().name }]
        });
        let encoded = serde_json::to_vec(&response).unwrap();
        assert_eq!(
            parse_token_response(&encoded, &"a".repeat(64))
                .unwrap()
                .1
                .name,
            "LuminantsPlayer"
        );
        assert!(parse_token_response(&encoded, &"b".repeat(64)).is_err());
        let wrong_profile = json!({
            "accessToken": "secret.jwt",
            "clientToken": "a".repeat(64),
            "selectedProfile": {"id": "bad", "name": "Player"}
        });
        assert!(parse_token_response(
            &serde_json::to_vec(&wrong_profile).unwrap(),
            &"a".repeat(64)
        )
        .is_err());
    }

    #[test]
    fn expired_token_can_rotate_without_changing_account_uuid() {
        let original = Credentials {
            version: 1,
            provider: AuthProvider::ElyByYggdrasil,
            refresh_token: None,
            expires_at: None,
            client_token: "a".repeat(64),
            access_token: Some("expired-token".into()),
            profile: Some(profile()),
        };
        assert!(!invalid_token(StatusCode::OK));
        assert!(invalid_token(StatusCode::UNAUTHORIZED));
        assert!(invalid_token(StatusCode::BAD_REQUEST));
        assert!(!invalid_token(StatusCode::SERVICE_UNAVAILABLE));
        assert!(!invalid_token(StatusCode::TOO_MANY_REQUESTS));

        let rotated = json!({
            "accessToken": "rotated-token",
            "clientToken": original.client_token,
            "selectedProfile": { "id": profile().id, "name": "RenamedPlayer" }
        });
        let updated = refreshed_credentials(&original, &serde_json::to_vec(&rotated).unwrap())
            .expect("same UUID with a new nickname is valid");
        assert_eq!(updated.access_token.as_deref(), Some("rotated-token"));
        assert_eq!(updated.profile.unwrap().name, "RenamedPlayer");
        assert_eq!(original.access_token.as_deref(), Some("expired-token"));

        let hijack = json!({
            "accessToken": "rotated-token",
            "clientToken": original.client_token,
            "selectedProfile": {
                "id": "00000000000000000000000000000000",
                "name": "OtherPlayer"
            }
        });
        assert_eq!(
            refreshed_credentials(&original, &serde_json::to_vec(&hijack).unwrap())
                .err()
                .as_deref(),
            Some("PROFILE_MISMATCH")
        );
    }

    #[test]
    fn consent_is_scoped_by_uuid_and_versions() {
        let dir = tempfile::tempdir().unwrap();
        let service = AuthService::new(dir.path().join("config")).unwrap();
        let mut store = ConsentStore::default();
        store.accounts.insert(
            profile().id,
            Consent {
                country_code: "KG".into(),
                accepted_rules_version: RULES_VERSION.into(),
                accepted_privacy_version: PRIVACY_VERSION.into(),
            },
        );
        service.save_consents(&store).unwrap();
        let loaded = service.read_consents().unwrap();
        assert_eq!(loaded.accounts.len(), 1);
        assert!(loaded.accounts.values().next().unwrap().is_current());
        assert!(!loaded
            .accounts
            .contains_key("00000000000000000000000000000000"));
        assert!(!Consent {
            country_code: "KG".into(),
            accepted_rules_version: "obsolete".into(),
            accepted_privacy_version: PRIVACY_VERSION.into(),
        }
        .is_current());
        assert!(!valid_country("kg"));
        assert!(!valid_country("USA"));
        assert!(!valid_country("ZZ"));
    }

    #[cfg(unix)]
    #[test]
    fn consent_symlinks_are_rejected() {
        use std::os::unix::fs::symlink;
        let dir = tempfile::tempdir().unwrap();
        let service = AuthService::new(dir.path().join("config")).unwrap();
        let other = dir.path().join("different.json");
        fs::write(&other, b"{}").unwrap();
        symlink(&other, service.config_directory.join(ONBOARDING_FILE)).unwrap();
        assert_eq!(
            service.read_consents().err().as_deref(),
            Some("ONBOARDING_IO_ERROR")
        );
        assert_eq!(
            service
                .save_consents(&ConsentStore::default())
                .err()
                .as_deref(),
            Some("ONBOARDING_IO_ERROR")
        );
        assert_eq!(fs::read(&other).unwrap(), b"{}");
    }
}
