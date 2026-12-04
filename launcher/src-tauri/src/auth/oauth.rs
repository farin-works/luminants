//! Native public-client OAuth, RFC 8252 loopback and PKCE S256.
use super::*;
use base64::{engine::general_purpose::URL_SAFE_NO_PAD, Engine};
use sha2::{Digest, Sha256};
use std::{
    sync::Mutex as SyncMutex,
    time::{SystemTime, UNIX_EPOCH},
};
use tauri::{AppHandle, Emitter};
use tauri_plugin_opener::OpenerExt;
use tokio::{
    io::{AsyncReadExt, AsyncWriteExt},
    net::{TcpListener, TcpStream},
    sync::watch,
    time::{timeout, Instant},
};
use url::Url;

const ISSUER: &str = "https://account.ely.by";
const CLIENT_ID: &str = "Luminants";
const AUTHORIZE: &str = "https://account.ely.by/oauth2/v1";
const TOKEN: &str = "https://account.ely.by/api/oauth2/v1/token";
const REVOKE: &str = "https://account.ely.by/api/oauth2/v1/revoke";
const INFO: &str = "https://account.ely.by/api/account/v1/info";
const SCOPES: &str = "account_info minecraft_server_session offline_access";
const CALLBACK: &str = "/oauth/callback";
const MAX_HEADER: usize = 16 * 1024;
const LOGIN_TIMEOUT: Duration = Duration::from_secs(300);

#[derive(Default)]
pub(super) struct Flow {
    pending: SyncMutex<Option<Pending>>,
}
struct Pending {
    cancel: watch::Sender<bool>,
    url: Option<String>,
}
struct Active<'a>(&'a Flow);
impl Drop for Active<'_> {
    fn drop(&mut self) {
        if let Ok(mut pending) = self.0.pending.lock() {
            *pending = None;
        }
    }
}
impl Flow {
    fn begin(&self, url: String) -> Result<(Active<'_>, watch::Receiver<bool>), String> {
        let mut pending = self.pending.lock().map_err(|_| "AUTH_BUSY")?;
        if pending.is_some() {
            return Err("AUTH_BUSY".into());
        }
        let (cancel, receiver) = watch::channel(false);
        *pending = Some(Pending {
            cancel,
            url: Some(url),
        });
        Ok((Active(self), receiver))
    }
    fn consumed(&self) {
        if let Ok(mut pending) = self.pending.lock() {
            if let Some(active) = pending.as_mut() {
                active.url = None;
            }
        }
    }
    fn cancel(&self) -> Result<(), String> {
        if let Some(active) = self.pending.lock().map_err(|_| "AUTH_BUSY")?.as_ref() {
            let _ = active.cancel.send(true);
        }
        Ok(())
    }
    fn reopen(&self, app: &AppHandle) -> Result<(), String> {
        let pending = self.pending.lock().map_err(|_| "AUTH_BUSY")?;
        let url = pending
            .as_ref()
            .filter(|p| !*p.cancel.borrow())
            .and_then(|p| p.url.as_ref())
            .ok_or("AUTH_CANCELLED")?;
        open_browser(app, url)
    }
}
fn open_browser(app: &AppHandle, url: &str) -> Result<(), String> {
    app.opener()
        .open_url(url, None::<&str>)
        .map_err(|_| "OAUTH_BROWSER_ERROR".into())
}
fn stage(app: &AppHandle, value: &str) {
    let _ = app.emit("oauth-stage", value);
}
fn random_url() -> String {
    let mut bytes = [0u8; 32];
    rand::rngs::OsRng.fill_bytes(&mut bytes);
    URL_SAFE_NO_PAD.encode(bytes)
}
fn challenge(verifier: &str) -> String {
    URL_SAFE_NO_PAD.encode(Sha256::digest(verifier.as_bytes()))
}
fn now() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .unwrap_or_default()
        .as_secs()
}
fn authorize_url(redirect: &str, state: &str, verifier: &str) -> Url {
    let mut url = Url::parse(AUTHORIZE).expect("static OAuth URL");
    url.query_pairs_mut().extend_pairs([
        ("client_id", CLIENT_ID),
        ("response_type", "code"),
        ("redirect_uri", redirect),
        ("scope", SCOPES),
        ("state", state),
        ("code_challenge", &challenge(verifier)),
        ("code_challenge_method", "S256"),
    ]);
    url
}

#[derive(Debug, PartialEq, Eq)]
enum Callback {
    Invalid,
    Denied,
    Code(String),
}
fn parse_callback(header: &str, port: u16, state: &str) -> Callback {
    let mut lines = header.split("\r\n");
    let Some(first) = lines.next() else {
        return Callback::Invalid;
    };
    let mut parts = first.split(' ');
    let (Some("GET"), Some(target), Some("HTTP/1.1"), None) =
        (parts.next(), parts.next(), parts.next(), parts.next())
    else {
        return Callback::Invalid;
    };
    let host = format!("127.0.0.1:{port}");
    let mut hosts = lines
        .filter_map(|line| line.split_once(':'))
        .filter(|(name, _)| name.eq_ignore_ascii_case("Host"));
    if hosts.next().map(|(_, value)| value.trim()) != Some(host.as_str())
        || hosts.next().is_some()
        || !target.starts_with("/oauth/callback?")
    {
        return Callback::Invalid;
    }
    let Ok(url) = Url::parse(&format!("http://{host}{target}")) else {
        return Callback::Invalid;
    };
    if url.path() != CALLBACK || url.fragment().is_some() {
        return Callback::Invalid;
    }
    let mut values = BTreeMap::new();
    for (key, value) in url.query_pairs() {
        if values
            .insert(key.into_owned(), value.into_owned())
            .is_some()
        {
            return Callback::Invalid;
        }
    }
    if values.get("state").map(String::as_str) != Some(state)
        || values.get("iss").map(String::as_str) != Some(ISSUER)
    {
        return Callback::Invalid;
    }
    match (values.get("code"), values.get("error")) {
        (Some(code), None) if valid_access_token(code) => Callback::Code(code.clone()),
        (None, Some(_)) => Callback::Denied,
        _ => Callback::Invalid,
    }
}
async fn receive(stream: &mut TcpStream, port: u16, state: &str) -> Callback {
    let mut header = Vec::new();
    let mut chunk = [0u8; 1024];
    loop {
        let Ok(n) = stream.read(&mut chunk).await else {
            return Callback::Invalid;
        };
        if n == 0 || header.len() + n > MAX_HEADER {
            return Callback::Invalid;
        }
        header.extend_from_slice(&chunk[..n]);
        if let Some(end) = header.windows(4).position(|w| w == b"\r\n\r\n") {
            return std::str::from_utf8(&header[..end])
                .map(|header| parse_callback(header, port, state))
                .unwrap_or(Callback::Invalid);
        }
    }
}
async fn respond(stream: &mut TcpStream, accepted: bool) {
    let (status, body) = if accepted {
        ("200 OK", "You can close this tab and return to Luminants.")
    } else {
        ("400 Bad Request", "Invalid authorization callback.")
    };
    let response = format!("HTTP/1.1 {status}\r\nContent-Type: text/plain; charset=utf-8\r\nContent-Length: {}\r\nCache-Control: no-store\r\nReferrer-Policy: no-referrer\r\nConnection: close\r\n\r\n{body}", body.len());
    let _ = timeout(
        Duration::from_secs(2),
        stream.write_all(response.as_bytes()),
    )
    .await;
}
async fn wait_callback(
    listener: TcpListener,
    port: u16,
    state: &str,
    duration: Duration,
) -> Result<String, String> {
    let deadline = Instant::now() + duration;
    loop {
        let (mut stream, _) = tokio::time::timeout_at(deadline, listener.accept())
            .await
            .map_err(|_| "OAUTH_TIMEOUT")?
            .map_err(|_| "OAUTH_CALLBACK_ERROR")?;
        let result = timeout(Duration::from_secs(3), receive(&mut stream, port, state))
            .await
            .unwrap_or(Callback::Invalid);
        respond(&mut stream, result != Callback::Invalid).await;
        match result {
            Callback::Invalid => continue,
            Callback::Denied => return Err("AUTH_CANCELLED".into()),
            Callback::Code(code) => return Ok(code),
        }
    }
}
async fn cancelled(receiver: &mut watch::Receiver<bool>) {
    if !*receiver.borrow() {
        let _ = receiver.wait_for(|value| *value).await;
    }
}

#[derive(Deserialize)]
struct OAuthToken {
    access_token: String,
    refresh_token: Option<String>,
    expires_in: Option<u64>,
    token_type: String,
    scope: Option<String>,
}
#[derive(Deserialize)]
struct AccountInfo {
    uuid: String,
    username: String,
}
async fn bounded(request: reqwest::RequestBuilder) -> Result<(StatusCode, Vec<u8>), String> {
    let mut res = request.send().await.map_err(|_| "NETWORK_ERROR")?;
    let status = res.status();
    let mut body = Vec::new();
    if res
        .content_length()
        .is_some_and(|len| len > MAX_RESPONSE_BYTES as u64)
    {
        return Err("INVALID_AUTH_RESPONSE".into());
    }
    while let Some(chunk) = res.chunk().await.map_err(|_| "NETWORK_ERROR")? {
        if body.len().saturating_add(chunk.len()) > MAX_RESPONSE_BYTES {
            return Err("INVALID_AUTH_RESPONSE".into());
        }
        body.extend_from_slice(&chunk);
    }
    Ok((status, body))
}
async fn token(client: &Client, params: &[(&str, &str)]) -> Result<OAuthToken, String> {
    token_at(client, TOKEN, params).await
}
async fn token_at(
    client: &Client,
    endpoint: &str,
    params: &[(&str, &str)],
) -> Result<OAuthToken, String> {
    let (status, body) = bounded(client.post(endpoint).form(params)).await?;
    if !status.is_success() {
        let error = serde_json::from_slice::<serde_json::Value>(&body)
            .ok()
            .and_then(|v| v.get("error").and_then(|s| s.as_str()).map(str::to_owned));
        return Err(if error.as_deref() == Some("invalid_grant") {
            "SESSION_EXPIRED"
        } else if status.is_client_error() && status != StatusCode::TOO_MANY_REQUESTS {
            "OAUTH_REJECTED"
        } else {
            service_error(status)
        }
        .into());
    }
    let token: OAuthToken = serde_json::from_slice(&body).map_err(|_| "INVALID_AUTH_RESPONSE")?;
    if !token.token_type.eq_ignore_ascii_case("bearer")
        || !valid_access_token(&token.access_token)
        || token
            .refresh_token
            .as_deref()
            .is_some_and(|t| !valid_access_token(t))
        || token.expires_in == Some(0)
        || token.scope.as_ref().is_some_and(|scope| {
            !SCOPES
                .split_whitespace()
                .all(|required| scope.split_whitespace().any(|s| s == required))
        })
    {
        return Err("INVALID_AUTH_RESPONSE".into());
    }
    Ok(token)
}
async fn profile(client: &Client, access: &str) -> Result<Profile, String> {
    let (status, body) = bounded(client.get(INFO).bearer_auth(access)).await?;
    if !status.is_success() {
        return Err(if invalid_token(status) {
            "SESSION_EXPIRED"
        } else {
            service_error(status)
        }
        .into());
    }
    let account: AccountInfo =
        serde_json::from_slice(&body).map_err(|_| "INVALID_AUTH_RESPONSE")?;
    let profile = Profile {
        id: account.uuid.replace('-', "").to_ascii_lowercase(),
        name: account.username,
    };
    if !valid_profile(&profile) {
        return Err("INVALID_AUTH_RESPONSE".into());
    }
    Ok(profile)
}
async fn game_proof(client: &Client, access: &str, profile: &Profile) -> Result<(), String> {
    let mut bytes = [0u8; 20];
    rand::rngs::OsRng.fill_bytes(&mut bytes);
    let id = hex::encode(bytes);
    let (status, _) = bounded(
        client
            .post(format!("{AUTH_URL}/session/join"))
            .json(&json!({"accessToken":access,"selectedProfile":profile.id,"serverId":id})),
    )
    .await?;
    if !status.is_success() {
        return Err(if invalid_token(status) {
            "SESSION_EXPIRED"
        } else {
            service_error(status)
        }
        .into());
    }
    let (status, body) = bounded(client.get(format!("{AUTH_URL}/session/hasJoined")).query(&[
        ("username", profile.name.as_str()),
        ("serverId", id.as_str()),
    ]))
    .await?;
    if status != StatusCode::OK {
        return Err(if status == StatusCode::NO_CONTENT
            || status == StatusCode::NOT_FOUND
            || invalid_token(status)
        {
            "OAUTH_SESSION_REJECTED"
        } else {
            service_error(status)
        }
        .into());
    }
    let proof: Profile = serde_json::from_slice(&body).map_err(|_| "INVALID_AUTH_RESPONSE")?;
    if proof.id.replace('-', "").to_ascii_lowercase() != profile.id
        || !proof.name.eq_ignore_ascii_case(&profile.name)
    {
        return Err("PROFILE_MISMATCH".into());
    }
    Ok(())
}
fn apply_token(credentials: &mut Credentials, response: OAuthToken) {
    credentials.provider = AuthProvider::ElyByOAuth;
    credentials.access_token = Some(response.access_token);
    if response.refresh_token.is_some() {
        credentials.refresh_token = response.refresh_token;
    }
    credentials.expires_at = response
        .expires_in
        .map(|seconds| now().saturating_add(seconds));
}
impl AuthService {
    pub async fn oauth_start(&self, app: &AppHandle) -> Result<AccountView, String> {
        let _lock = self.gate.try_lock().map_err(|_| "AUTH_BUSY")?;
        stage(app, "OAUTH_INITIALIZING");
        let listener = TcpListener::bind((std::net::Ipv4Addr::LOCALHOST, 0))
            .await
            .map_err(|_| "OAUTH_CALLBACK_ERROR")?;
        let port = listener
            .local_addr()
            .map_err(|_| "OAUTH_CALLBACK_ERROR")?
            .port();
        let redirect = format!("http://127.0.0.1:{port}{CALLBACK}");
        let state = random_url();
        let verifier = random_url();
        let url = authorize_url(&redirect, &state, &verifier);
        let (_active, mut cancel) = self.oauth.begin(url.to_string())?;
        open_browser(app, url.as_str())?;
        stage(app, "OAUTH_WAITING_BROWSER");
        let code = tokio::select! { biased; _ = cancelled(&mut cancel) => return Err("AUTH_CANCELLED".into()), value = wait_callback(listener, port, &state, LOGIN_TIMEOUT) => value? };
        self.oauth.consumed();
        stage(app, "OAUTH_EXCHANGING_CODE");
        let params = [
            ("grant_type", "authorization_code"),
            ("client_id", CLIENT_ID),
            ("code", code.as_str()),
            ("redirect_uri", redirect.as_str()),
            ("code_verifier", verifier.as_str()),
        ];
        let response = tokio::select! { biased; _ = cancelled(&mut cancel) => return Err("AUTH_CANCELLED".into()), value = token(&self.client, &params) => value? };
        if response.refresh_token.is_none() {
            return Err("INVALID_AUTH_RESPONSE".into());
        }
        stage(app, "VERIFYING_SESSION");
        let mut credentials = read_credentials().await?.unwrap_or_else(Credentials::fresh);
        credentials.clear_session();
        apply_token(&mut credentials, response);
        let access = credentials
            .access_token
            .as_deref()
            .ok_or("INVALID_AUTH_RESPONSE")?;
        let confirmed = tokio::select! { biased; _ = cancelled(&mut cancel) => return Err("AUTH_CANCELLED".into()), result = async { let p = profile(&self.client, access).await?; game_proof(&self.client, access, &p).await?; Ok::<Profile, String>(p) } => result? };
        credentials.profile = Some(confirmed);
        if *cancel.borrow() {
            return Err("AUTH_CANCELLED".into());
        }
        write_credentials(&credentials).await?;
        self.view(&credentials)
    }
    pub fn oauth_cancel(&self) -> Result<(), String> {
        self.oauth.cancel()
    }
    pub fn oauth_reopen(&self, app: &AppHandle) -> Result<(), String> {
        self.oauth.reopen(app)
    }
    pub(super) async fn oauth_refresh(
        &self,
        mut credentials: Credentials,
    ) -> Result<Credentials, String> {
        let expected = credentials.profile.clone().ok_or("UNAUTHENTICATED")?;
        let result = async {
            if credentials
                .expires_at
                .is_some_and(|expiry| expiry <= now().saturating_add(120))
            {
                let refresh = credentials
                    .refresh_token
                    .as_deref()
                    .ok_or("SESSION_EXPIRED")?;
                let response = token(
                    &self.client,
                    &[
                        ("grant_type", "refresh_token"),
                        ("client_id", CLIENT_ID),
                        ("refresh_token", refresh),
                    ],
                )
                .await?;
                apply_token(&mut credentials, response);
                // Persist a rotated refresh token even if subsequent network validation fails.
                write_credentials(&credentials).await?;
            }
            let access = credentials
                .access_token
                .as_deref()
                .ok_or("SESSION_EXPIRED")?;
            let confirmed = profile(&self.client, access).await?;
            if confirmed.id != expected.id {
                return Err("PROFILE_MISMATCH".into());
            }
            game_proof(&self.client, access, &confirmed).await?;
            credentials.profile = Some(confirmed);
            write_credentials(&credentials).await?;
            Ok::<(), String>(())
        }
        .await;
        match result {
            Ok(()) => Ok(credentials),
            Err(error)
                if matches!(
                    error.as_str(),
                    "SESSION_EXPIRED" | "PROFILE_MISMATCH" | "OAUTH_SESSION_REJECTED"
                ) =>
            {
                credentials.clear_session();
                write_credentials(&credentials).await?;
                Err(error)
            }
            Err(error) => Err(error),
        }
    }
    pub(super) async fn oauth_revoke(&self, credentials: &Credentials) -> Result<(), String> {
        let token = credentials
            .refresh_token
            .as_deref()
            .or(credentials.access_token.as_deref())
            .ok_or("REMOTE_LOGOUT_FAILED")?;
        let (status, _) = bounded(
            self.client
                .post(REVOKE)
                .form(&[("client_id", CLIENT_ID), ("token", token)]),
        )
        .await
        .map_err(|_| "REMOTE_LOGOUT_FAILED")?;
        if status.is_success() {
            Ok(())
        } else {
            Err("REMOTE_LOGOUT_FAILED".into())
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn pkce_and_client_id() {
        assert_eq!(
            challenge("dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk"),
            "E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM"
        );
        let url = authorize_url("http://127.0.0.1:1234/oauth/callback", "state", "verifier");
        let query: BTreeMap<_, _> = url.query_pairs().collect();
        assert_eq!(query["client_id"], "Luminants");
        assert_eq!(query["code_challenge_method"], "S256");
        assert!(!query.contains_key("client_secret"));
        assert_eq!(random_url().len(), 43);
    }
    #[test]
    fn callback_checks_host_path_state_issuer_and_duplicates() {
        let header =
            |query: &str| format!("GET /oauth/callback?{query} HTTP/1.1\r\nHost: 127.0.0.1:1234");
        let valid = "code=abc&state=xyz&iss=https%3A%2F%2Faccount.ely.by";
        assert_eq!(
            parse_callback(&header(valid), 1234, "xyz"),
            Callback::Code("abc".into())
        );
        assert_eq!(
            parse_callback(&header(valid), 1235, "xyz"),
            Callback::Invalid
        );
        assert_eq!(
            parse_callback(&header(valid), 1234, "wrong"),
            Callback::Invalid
        );
        assert_eq!(
            parse_callback(&header(&format!("{valid}&code=other")), 1234, "xyz"),
            Callback::Invalid
        );
        assert_eq!(
            parse_callback(&header("code=abc&state=xyz"), 1234, "xyz"),
            Callback::Invalid
        );
        assert_eq!(
            parse_callback(
                &header("error=access_denied&state=xyz&iss=https%3A%2F%2Faccount.ely.by"),
                1234,
                "xyz"
            ),
            Callback::Denied
        );
    }
    #[test]
    fn actual_loopback_ignores_invalid_callback_then_consumes_valid_code() {
        tauri::async_runtime::block_on(async {
            let listener = TcpListener::bind((std::net::Ipv4Addr::LOCALHOST, 0))
                .await
                .unwrap();
            let addr = listener.local_addr().unwrap();
            let waiter = tokio::spawn(wait_callback(
                listener,
                addr.port(),
                "expected",
                Duration::from_secs(5),
            ));
            let client = Client::builder().no_proxy().build().unwrap();
            let url = format!("http://{addr}/oauth/callback");
            let invalid = client
                .get(&url)
                .query(&[("code", "bad"), ("state", "wrong"), ("iss", ISSUER)])
                .send()
                .await
                .unwrap();
            assert_eq!(invalid.status(), StatusCode::BAD_REQUEST);
            let valid = client
                .get(&url)
                .query(&[("code", "one-use"), ("state", "expected"), ("iss", ISSUER)])
                .send()
                .await
                .unwrap();
            assert_eq!(valid.status(), StatusCode::OK);
            assert_eq!(waiter.await.unwrap().unwrap(), "one-use");
            assert!(TcpStream::connect(addr).await.is_err());
        });
    }
    #[test]
    fn callback_timeout_closes_listener() {
        tauri::async_runtime::block_on(async {
            let listener = TcpListener::bind((std::net::Ipv4Addr::LOCALHOST, 0))
                .await
                .unwrap();
            let addr = listener.local_addr().unwrap();
            assert_eq!(
                wait_callback(listener, addr.port(), "state", Duration::from_millis(20))
                    .await
                    .unwrap_err(),
                "OAUTH_TIMEOUT"
            );
            assert!(TcpStream::connect(addr).await.is_err());
        });
    }
    #[test]
    fn public_client_exchanges_code_and_refresh_without_client_secret() {
        tauri::async_runtime::block_on(async {
            let listener = TcpListener::bind((std::net::Ipv4Addr::LOCALHOST, 0))
                .await
                .unwrap();
            let addr = listener.local_addr().unwrap();
            let server = tokio::spawn(async move {
                for (expected_grant, expected_value, response) in [
                    (
                        "authorization_code",
                        "code_verifier=example-verifier",
                        r#"{"access_token":"first-access","refresh_token":"first-refresh","token_type":"Bearer","expires_in":3600}"#,
                    ),
                    (
                        "refresh_token",
                        "refresh_token=first-refresh",
                        r#"{"access_token":"second-access","token_type":"Bearer","expires_in":3600}"#,
                    ),
                ] {
                    let (mut stream, _) = listener.accept().await.unwrap();
                    let mut request = Vec::new();
                    let mut buf = [0u8; 1024];
                    loop {
                        let n = stream.read(&mut buf).await.unwrap();
                        assert!(n > 0);
                        request.extend_from_slice(&buf[..n]);
                        if let Some(end) = request.windows(4).position(|w| w == b"\r\n\r\n") {
                            let headers = std::str::from_utf8(&request[..end]).unwrap();
                            let length: usize = headers
                                .lines()
                                .find_map(|l| {
                                    l.to_ascii_lowercase()
                                        .strip_prefix("content-length:")
                                        .map(|v| v.trim().parse().unwrap())
                                })
                                .unwrap();
                            if request.len() >= end + 4 + length {
                                break;
                            }
                        }
                    }
                    let raw = std::str::from_utf8(&request).unwrap();
                    assert!(raw.contains("client_id=Luminants"));
                    assert!(raw.contains(&format!("grant_type={expected_grant}")));
                    assert!(raw.contains(expected_value));
                    assert!(!raw.contains("client_secret"));
                    let reply = format!("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{response}", response.len());
                    stream.write_all(reply.as_bytes()).await.unwrap();
                }
            });
            let endpoint = format!("http://{addr}/token");
            let client = Client::builder()
                .no_proxy()
                .timeout(Duration::from_secs(2))
                .build()
                .unwrap();
            let response = token_at(
                &client,
                &endpoint,
                &[
                    ("grant_type", "authorization_code"),
                    ("client_id", CLIENT_ID),
                    ("code_verifier", "example-verifier"),
                ],
            )
            .await
            .unwrap();
            let mut credentials = Credentials::fresh();
            apply_token(&mut credentials, response);
            assert_eq!(credentials.refresh_token.as_deref(), Some("first-refresh"));
            let response = token_at(
                &client,
                &endpoint,
                &[
                    ("grant_type", "refresh_token"),
                    ("client_id", CLIENT_ID),
                    ("refresh_token", "first-refresh"),
                ],
            )
            .await
            .unwrap();
            apply_token(&mut credentials, response);
            assert_eq!(credentials.access_token.as_deref(), Some("second-access"));
            assert_eq!(credentials.refresh_token.as_deref(), Some("first-refresh"));
            server.await.unwrap();
        });
    }
    #[test]
    fn transaction_cancellation_and_cleanup() {
        let flow = Flow::default();
        let (guard, receiver) = flow.begin("url".into()).unwrap();
        assert!(flow.begin("other".into()).is_err());
        flow.cancel().unwrap();
        assert!(*receiver.borrow());
        drop(guard);
        assert!(flow.begin("new".into()).is_ok());
    }
}
