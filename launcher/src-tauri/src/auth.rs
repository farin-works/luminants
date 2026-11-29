use crate::{
    credentials::{self, SavedRefresh},
    manifest::Res,
};
use base64::{engine::general_purpose::URL_SAFE_NO_PAD, Engine};
use rand::RngCore;
use serde::Serialize;
use serde_json::{json, Value};
use sha2::{Digest, Sha256};
use std::{
    io::{Read, Write},
    net::{TcpListener, TcpStream},
    thread,
    time::{Duration, Instant},
};
use tauri_plugin_opener::OpenerExt;

const AUTHORIZE_URL: &str = "https://login.microsoftonline.com/consumers/oauth2/v2.0/authorize";
const TOKEN_URL: &str = "https://login.microsoftonline.com/consumers/oauth2/v2.0/token";
const XBL_URL: &str = "https://user.auth.xboxlive.com/user/authenticate";
const XSTS_URL: &str = "https://xsts.auth.xboxlive.com/xsts/authorize";
const MINECRAFT_TOKEN_URL: &str =
    "https://api.minecraftservices.com/authentication/login_with_xbox";
const ENTITLEMENTS_URL: &str = "https://api.minecraftservices.com/entitlements/mcstore";
const PROFILE_URL: &str = "https://api.minecraftservices.com/minecraft/profile";
const SCOPES: &str = "XboxLive.signin offline_access";
// A fixed URI is registered for this application's public Microsoft OAuth
// client. Runtime/build-time overrides must match the registered URI exactly.
const DEFAULT_REDIRECT_URI: &str = "http://localhost:4528/microsoft/callback";
const CALLBACK_WAIT: Duration = Duration::from_secs(180);
const REQUEST_WAIT: Duration = Duration::from_secs(30);
const MAX_RESPONSE: usize = 128 * 1024;
const MAX_CALLBACK: usize = 8192;

#[derive(Clone, Debug, Serialize)]
pub struct Account {
    pub username: String,
    pub uuid: String,
    /// Verified Xbox identifier, if the service included one.
    #[serde(skip_serializing_if = "Option::is_none")]
    pub xuid: Option<String>,
}

/// Credentials remain in the native Rust process, never in the serialized
/// LauncherState or a browser event. Do not derive Debug or Serialize here.
#[derive(Clone)]
pub struct Session {
    pub account: Account,
    /// Short-lived Minecraft authentication token for the Java launch arguments.
    pub token: String,
    pub xuid: String,
    pub client_id: String,
    pub expires: Instant,
    /// Microsoft refresh token. Persisted only via the native credential store.
    pub refresh_token: Option<String>,
}

impl Session {
    pub fn needs_refresh(&self) -> bool {
        Instant::now() >= self.expires
    }
}

#[derive(Clone, Copy)]
enum Service {
    Microsoft,
    XboxLive,
    Xsts,
    Minecraft,
    Entitlements,
    Profile,
}

impl Service {
    fn label(self) -> &'static str {
        match self {
            Self::Microsoft => "Microsoft sign-in",
            Self::XboxLive => "Xbox Live authentication",
            Self::Xsts => "Xbox security token",
            Self::Minecraft => "Minecraft authentication",
            Self::Entitlements => "Minecraft ownership check",
            Self::Profile => "Minecraft profile",
        }
    }
}

struct MicrosoftTokens {
    access: String,
    refresh: Option<String>,
}

fn nonempty<'a>(value: &'a Value, key: &str, service: &str) -> Res<&'a str> {
    value[key]
        .as_str()
        .filter(|s| !s.is_empty())
        .ok_or_else(|| format!("{service}: missing or invalid {key}"))
}

fn token_response(value: &Value) -> Res<MicrosoftTokens> {
    if !value["token_type"]
        .as_str()
        .is_some_and(|kind| kind.eq_ignore_ascii_case("Bearer"))
    {
        return Err("Microsoft returned an unsupported token type".into());
    }
    if value["expires_in"].as_u64().unwrap_or(0) == 0 {
        return Err("Microsoft returned an invalid token lifetime".into());
    }
    let access = nonempty(value, "access_token", "Microsoft")?.to_owned();
    let refresh = value["refresh_token"]
        .as_str()
        .filter(|s| !s.is_empty())
        .map(str::to_owned);
    Ok(MicrosoftTokens { access, refresh })
}

fn random_verifier() -> String {
    let mut random_bytes = [0u8; 32];
    rand::rngs::OsRng.fill_bytes(&mut random_bytes);
    URL_SAFE_NO_PAD.encode(random_bytes)
}

fn pkce_challenge(verifier: &str) -> String {
    URL_SAFE_NO_PAD.encode(Sha256::digest(verifier.as_bytes()))
}

fn valid_client_id(id: &str) -> bool {
    let b = id.as_bytes();
    if b.len() != 36 {
        return false;
    }
    b.iter().enumerate().all(|(index, value)| match index {
        8 | 13 | 18 | 23 => *value == b'-',
        _ => value.is_ascii_hexdigit(),
    })
}

fn configured_client_id() -> Res<String> {
    // Client IDs are public application identifiers; never bundle a client
    // secret in a desktop app. Build-time registration is the release default.
    let id = std::env::var("LUMINANTS_MICROSOFT_CLIENT_ID")
        .ok()
        .filter(|s| !s.trim().is_empty())
        .or_else(|| option_env!("LUMINANTS_MICROSOFT_CLIENT_ID").map(str::to_owned))
        .ok_or(
            "Microsoft sign-in is not configured: set the registered public LUMINANTS_MICROSOFT_CLIENT_ID",
        )?;
    if !valid_client_id(&id) {
        return Err("Microsoft client ID is not a valid application GUID".into());
    }
    Ok(id)
}

fn configured_redirect_uri() -> Res<url::Url> {
    let configured = std::env::var("LUMINANTS_MICROSOFT_REDIRECT_URI")
        .ok()
        .filter(|value| !value.trim().is_empty())
        .or_else(|| option_env!("LUMINANTS_MICROSOFT_REDIRECT_URI").map(str::to_owned))
        .unwrap_or_else(|| DEFAULT_REDIRECT_URI.to_owned());
    validate_redirect_uri(&configured)
}

fn validate_redirect_uri(value: &str) -> Res<url::Url> {
    let parsed = url::Url::parse(value).map_err(|_| "Microsoft redirect URI is not a valid URL")?;
    if parsed.scheme() != "http"
        || parsed.host_str() != Some("localhost")
        || parsed.port().is_none()
        || parsed.port() == Some(0)
        || parsed.path() == "/"
        || parsed.query().is_some()
        || parsed.fragment().is_some()
        || !parsed.username().is_empty()
        || parsed.password().is_some()
    {
        return Err(
            "Microsoft redirect URI must be a registered http://localhost:PORT/PATH callback"
                .into(),
        );
    }
    Ok(parsed)
}

fn oauth_url(client_id: &str, redirect: &str, state: &str, verifier: &str) -> url::Url {
    let mut url = url::Url::parse(AUTHORIZE_URL).expect("static Microsoft OAuth URL");
    let challenge = pkce_challenge(verifier);
    url.query_pairs_mut().extend_pairs([
        ("client_id", client_id),
        ("response_type", "code"),
        ("response_mode", "query"),
        ("redirect_uri", redirect),
        ("scope", SCOPES),
        ("state", state),
        ("code_challenge", challenge.as_str()),
        ("code_challenge_method", "S256"),
        ("prompt", "select_account"),
    ]);
    url
}

fn oauth_error(code: &str) -> &'static str {
    match code {
        "access_denied" => "Microsoft sign-in was cancelled or denied",
        "invalid_client" => "Microsoft rejected the desktop client (invalid_client). Check its application ID and native public-client registration in Microsoft Entra",
        "unauthorized_client" => "Microsoft does not permit this desktop application to sign in (unauthorized_client). Check supported account types and public-client platform in Entra",
        "redirect_uri_mismatch" => "Microsoft rejected the redirect URI. Register http://localhost:4528/microsoft/callback under Mobile and desktop applications in Entra",
        "invalid_scope" | "consent_required" => {
            "Microsoft application has not been granted the XboxLive.signin permission"
        }
        "invalid_grant" | "interaction_required" | "login_required" => {
            "Microsoft authentication expired or needs another interactive sign-in"
        }
        "temporarily_unavailable" | "server_error" => {
            "Microsoft authentication is temporarily unavailable"
        }
        _ => "Microsoft authentication was unsuccessful",
    }
}

/// Microsoft returns structured numeric AADSTS codes for token exchange
/// failures. Never display its raw error_description: it may contain user,
/// tenant or request details unrelated to the remedy.
fn microsoft_error_code(body: &Value) -> Option<u32> {
    if let Some(code) = body["error_codes"]
        .as_array()
        .and_then(|codes| codes.iter().find_map(Value::as_u64))
        .and_then(|value| u32::try_from(value).ok())
    {
        return Some(code);
    }
    let description = body["error_description"].as_str()?;
    let index = description.find("AADSTS")? + "AADSTS".len();
    let digits: String = description[index..]
        .chars()
        .take_while(char::is_ascii_digit)
        .take(8)
        .collect();
    if digits.len() < 5 {
        return None;
    }
    digits.parse().ok()
}

fn microsoft_error(body: &Value) -> Option<String> {
    let error = body["error"].as_str()?;
    let details = match microsoft_error_code(body) {
        Some(7000218) => "AADSTS7000218: Microsoft requires a client secret because this registration is being treated as a confidential app. Register http://localhost:4528/microsoft/callback as Mobile and desktop applications and enable public client flows in Entra; do not add a client secret to Luminants",
        Some(50011 | 70004) => "Microsoft rejected the desktop redirect URI (AADSTS50011/70004). Register http://localhost:4528/microsoft/callback under Mobile and desktop applications in Entra",
        Some(700016) => "AADSTS700016: Microsoft cannot find this application ID in the selected tenant. Check the Application (client) ID and supported Microsoft personal accounts in Entra",
        Some(7000215) => "AADSTS7000215: Microsoft rejected a client secret. Luminants uses public-client PKCE; verify that the desktop redirect is registered as a native app, without a secret",
        _ => return Some(oauth_error(error).to_owned()),
    };
    Some(details.to_owned())
}

fn xsts_error(code: u64) -> &'static str {
    match code {
        2148916233 => "This Microsoft account has no Xbox profile. Create one before signing in",
        2148916235 => "Xbox Live is unavailable for this account's country or region",
        2148916236 | 2148916237 => {
            "Xbox Live requires additional adult identity verification for this account"
        }
        2148916238 => "This child account needs its Xbox family permissions updated",
        _ => "Xbox Live rejected the security token",
    }
}

fn response_error(service: Service, status: reqwest::StatusCode, body: &Value) -> String {
    match service {
        Service::Microsoft => {
            if let Some(message) = microsoft_error(body) {
                return message;
            }
        }
        Service::Xsts => {
            if let Some(code) = body["XErr"]
                .as_u64()
                .or_else(|| body["XErr"].as_str().and_then(|s| s.parse::<u64>().ok()))
            {
                return xsts_error(code).to_owned();
            }
        }
        Service::Minecraft if status == reqwest::StatusCode::FORBIDDEN => {
            // HTTP 403 occurs before Java ownership checks. The Minecraft API
            // may reject an unapproved app ID or suspend a player account.
            // Interpret only known safe error markers; do not expose arbitrary
            // provider errorMessage values, URLs or identity/token data.
            if body["details"]["reason"].as_str() == Some("ACCOUNT_SUSPENDED") {
                return "Minecraft Services reported ACCOUNT_SUSPENDED (HTTP 403). Check your Minecraft account status with official Minecraft Support; ownership was not checked".into();
            }
            let invalid_app = body["errorMessage"].as_str().is_some_and(|message| {
                message
                    .to_ascii_lowercase()
                    .contains("invalid app registration")
            });
            if invalid_app {
                return "Minecraft Services rejected the Luminants Client ID (HTTP 403: Invalid app registration). Mojang must approve the app for Java Edition game-service API access; your Minecraft ownership has not been checked. AppID review: https://aka.ms/mce-reviewappid".into();
            }
            return "Minecraft authentication rejected (HTTP 403) after Xbox XSTS, before checking Java Edition ownership. The service did not identify whether the app or account was restricted".into();
        }
        Service::Entitlements if status == reqwest::StatusCode::UNAUTHORIZED => {
            return "Minecraft token has expired; sign in again".into();
        }
        Service::Profile if status == reqwest::StatusCode::NOT_FOUND => {
            return "Minecraft Java profile not found. Create a Java profile on minecraft.net first"
                .into();
        }
        _ => {}
    }
    if status == reqwest::StatusCode::TOO_MANY_REQUESTS {
        return format!(
            "{} is rate-limiting requests; try again later",
            service.label()
        );
    }
    format!("{} failed (HTTP {})", service.label(), status.as_u16())
}

async fn json_response(request: reqwest::RequestBuilder, service: Service) -> Res<Value> {
    let mut response = request
        .timeout(REQUEST_WAIT)
        .header(reqwest::header::ACCEPT, "application/json")
        .send()
        .await
        .map_err(|_| format!("{} connection failed or timed out", service.label()))?;
    let status = response.status();
    let mut bytes = Vec::new();
    while let Some(chunk) = response
        .chunk()
        .await
        .map_err(|_| format!("{} connection interrupted", service.label()))?
    {
        if chunk.len() > MAX_RESPONSE - bytes.len() {
            return Err(format!(
                "{} returned an oversized response",
                service.label()
            ));
        }
        bytes.extend_from_slice(&chunk);
    }
    let parsed: Value = match serde_json::from_slice(&bytes) {
        Ok(value) => value,
        Err(_) if !status.is_success() => {
            return Err(format!(
                "{} failed (HTTP {})",
                service.label(),
                status.as_u16()
            ));
        }
        Err(_) => return Err(format!("{} returned invalid JSON", service.label())),
    };
    if !status.is_success() {
        return Err(response_error(service, status, &parsed));
    }
    Ok(parsed)
}

// Token exchange requests contain credentials in POST bodies, which a 307/308
// redirect could otherwise forward to another origin. Never share the download
// client's redirect policy with authentication.
fn auth_client() -> Res<reqwest::Client> {
    reqwest::Client::builder()
        .redirect(reqwest::redirect::Policy::none())
        .connect_timeout(Duration::from_secs(15))
        .timeout(REQUEST_WAIT)
        .build()
        .map_err(|_| "Could not initialize authentication HTTP client".into())
}

fn entitlement_owns_java(value: &Value) -> Res<bool> {
    let items = value["items"]
        .as_array()
        .ok_or("Minecraft entitlements response has no items")?;
    Ok(items.iter().any(|item| {
        matches!(
            item["name"].as_str(),
            Some("game_minecraft" | "product_minecraft")
        )
    }))
}

fn valid_uuid(raw: &str) -> bool {
    raw.len() == 32 && raw.bytes().all(|byte| byte.is_ascii_hexdigit())
}

/// Validate an incoming callback without accepting credentials from unexpected
/// paths/hosts, repeated parameters or an OAuth response with the wrong state.
fn parse_callback(
    request: &str,
    expected_host: &str,
    expected_path: &str,
    expected_state: &str,
) -> Callback {
    let Some((headers, _)) = request.split_once("\r\n\r\n") else {
        return Callback::Reject(400);
    };
    let mut lines = headers.split("\r\n");
    let Some(first) = lines.next() else {
        return Callback::Reject(400);
    };
    let words: Vec<_> = first.split_whitespace().collect();
    if words.len() != 3 || words[0] != "GET" || !matches!(words[2], "HTTP/1.0" | "HTTP/1.1") {
        return Callback::Reject(405);
    }
    let actual_host = lines
        .filter_map(|line| line.split_once(':'))
        .filter(|(name, _)| name.eq_ignore_ascii_case("host"))
        .map(|(_, value)| value.trim())
        .collect::<Vec<_>>();
    if actual_host.len() != 1 || !actual_host[0].eq_ignore_ascii_case(expected_host) {
        return Callback::Reject(400);
    }
    let target = words[1];
    if !target.starts_with('/') || target.starts_with("//") {
        return Callback::Reject(400);
    }
    let Ok(uri) = url::Url::parse(&format!("http://{expected_host}{target}")) else {
        return Callback::Reject(400);
    };
    if target.split('?').next() != Some(expected_path)
        || uri.path() != expected_path
        || uri.fragment().is_some()
    {
        return Callback::Reject(404);
    }
    let mut state = None;
    let mut code = None;
    let mut error = None;
    for (key, value) in uri.query_pairs() {
        match key.as_ref() {
            "state" if state.replace(value.to_string()).is_some() => {
                return Callback::Reject(400);
            }
            "code" if code.replace(value.to_string()).is_some() => {
                return Callback::Reject(400);
            }
            "error" if error.replace(value.to_string()).is_some() => {
                return Callback::Reject(400);
            }
            _ => {}
        }
    }
    if state.as_deref() != Some(expected_state) {
        return Callback::Reject(400);
    }
    if code.is_some() && error.is_some() {
        return Callback::Reject(400);
    }
    if let Some(error) = error {
        return Callback::Done(Err(oauth_error(&error).into()));
    }
    match code {
        Some(code) if !code.is_empty() && code.len() <= 4096 => Callback::Done(Ok(code)),
        _ => Callback::Done(Err("Microsoft did not return an authorization code".into())),
    }
}

enum Callback {
    Reject(u16),
    Done(Res<String>),
}

fn reply(stream: &mut TcpStream, status: u16, message: &str) {
    let description = match status {
        200 => "OK",
        404 => "Not Found",
        405 => "Method Not Allowed",
        _ => "Bad Request",
    };
    // All response strings are constants and contain no authorization codes,
    // token contents, user-provided values, cookies, JavaScript or fetches.
    let bytes = message.as_bytes();
    let header = format!(
        "HTTP/1.1 {status} {description}\r\nContent-Type: text/plain; charset=utf-8\r\nContent-Length: {}\r\nCache-Control: no-store\r\nReferrer-Policy: no-referrer\r\nX-Content-Type-Options: nosniff\r\nContent-Security-Policy: default-src 'none'\r\nConnection: close\r\n\r\n",
        bytes.len()
    );
    let _ = stream.write_all(header.as_bytes());
    let _ = stream.write_all(bytes);
    let _ = stream.flush();
}

/// This response is kept open while native code verifies Microsoft, Xbox and
/// Minecraft. Nothing here exposes the authorization code or access tokens.
struct BrowserPage {
    stream: TcpStream,
    nonce: String,
}

impl BrowserPage {
    fn send_chunk(&mut self, body: &str) -> std::io::Result<()> {
        self.stream
            .write_all(format!("{:X}\r\n", body.len()).as_bytes())?;
        self.stream.write_all(body.as_bytes())?;
        self.stream.write_all(b"\r\n")?;
        self.stream.flush()
    }

    fn start(mut stream: TcpStream) -> Self {
        let nonce = random_verifier();
        // Use the same checked-in Luminants mark as the desktop launcher. The
        // SVG is compiled into the binary; the callback never fetches images
        // or scripts from another origin.
        let logo = include_str!("../../src/assets/Luminants_logo.svg").replace(
            "width=\"3840\" height=\"2160\" viewBox=\"0 0 1920 1080\"",
            "viewBox=\"165 407 1625 290\" role=\"img\" aria-label=\"LUMINANTS\"",
        );
        let csp = format!(
            "default-src 'none'; style-src 'nonce-{nonce}'; script-src 'nonce-{nonce}'; \
             base-uri 'none'; form-action 'none'; frame-ancestors 'none'"
        );
        let header = format!(
            "HTTP/1.1 200 OK\r\nContent-Type: text/html; charset=utf-8\r\n\
             Transfer-Encoding: chunked\r\nCache-Control: no-store\r\n\
             Referrer-Policy: no-referrer\r\nX-Content-Type-Options: nosniff\r\n\
             X-Frame-Options: DENY\r\nContent-Security-Policy: {csp}\r\n\
             Connection: close\r\n\r\n"
        );
        let _ = stream.set_write_timeout(Some(Duration::from_secs(5)));
        let _ = stream.write_all(header.as_bytes());
        let mut page = Self { stream, nonce };
        let first = format!(
            r##"<!doctype html><html lang="ru"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width, initial-scale=1"><meta name="theme-color" content="#101014"><title>LUMINANTS · Microsoft</title>
<script nonce="{nonce}">try{{history.replaceState(null,"",location.pathname);}}catch{{}}</script>
<style nonce="{nonce}">
:root{{color-scheme:dark;font-family:Inter,"Segoe UI",system-ui,sans-serif;background:#090b10;color:#f3f5f8}}
*{{box-sizing:border-box}}body{{margin:0;min-height:100vh;display:grid;place-items:center;padding:28px;background:radial-gradient(ellipse at 76% 12%,#321723 0,transparent 43%),linear-gradient(150deg,#10141e,#090b10 70%)}}
.shell{{width:min(100%,550px);border:1px solid #363a46;background:linear-gradient(155deg,#1c202a,#111319 68%);box-shadow:0 32px 100px #0009;padding:38px 42px 32px;position:relative}}
.shell:before{{content:"";position:absolute;left:-1px;top:0;width:56px;height:3px;background:#ff0058}}
.brand svg{{display:block;width:min(100%,207px);height:40px;overflow:visible}}.meta{{font-size:10px;color:#a1a8b6;letter-spacing:.2em;margin-top:7px}}
.state{{display:inline-flex;align-items:center;gap:10px;border:1px solid #464a53;padding:8px 11px;margin-top:34px;font-size:11px;font-weight:750;letter-spacing:.1em;color:#e3e6ed}}
.pulse{{height:8px;width:8px;border:2px solid #ff0058;border-radius:50%;animation:orbit 1.1s linear infinite;border-top-color:transparent}}@keyframes orbit{{to{{transform:rotate(360deg)}}}}
h1{{font-size:clamp(25px,5vw,32px);letter-spacing:-.045em;font-weight:730;line-height:1.14;margin:20px 0 11px}}
.description{{line-height:1.55;color:#b8bec8;font-size:14px;margin:0 0 18px}}.identity{{padding:22px 0 0;border-top:1px solid #343944;margin-top:22px}}
.nickname{{font-size:25px;font-weight:800;letter-spacing:-.04em;overflow-wrap:anywhere}}.identity small{{display:block;color:#9ca4b4;margin-bottom:5px;letter-spacing:.1em;font-size:10px;font-weight:700}}
.grid{{display:grid;grid-template-columns:minmax(0,1fr);gap:17px;margin-top:23px}}
.value{{font:12px/1.5 ui-monospace,SFMono-Regular,Consolas,monospace;color:#e0e4ee;user-select:text;overflow-wrap:anywhere}}
.footer{{font-size:12px;border-top:1px solid #343944;padding-top:20px;margin-top:26px;color:#9299a8;line-height:1.55}}
[data-result="success"] .state{{color:#b8f1d3;border-color:#396756}}[data-result="success"] .pulse{{border:0;background:#57d39a;animation:none}}
[data-result="error"] .state{{color:#ffb9cb;border-color:#773e54}}[data-result="error"] .pulse{{border:0;background:#ff0058;animation:none}}
[hidden]{{display:none!important}}@media(max-width:480px){{.shell{{padding:29px 25px}}}}@media(prefers-reduced-motion:reduce){{.pulse{{animation:none}}}}
</style></head><body><main class="shell" id="result" data-result="checking" aria-live="polite"><header><div class="brand">{logo}</div><div class="meta">MICROSOFT · JAVA EDITION</div></header>
<div class="state"><span class="pulse" aria-hidden="true"></span><span id="badge">ПРОВЕРКА АККАУНТА</span></div>
<h1 id="title">Почти готово.</h1><p class="description" id="description">Microsoft подтвердил вход. Проверяем Xbox Live, лицензию Java Edition и профиль Minecraft.</p>
<section class="identity" id="profile" hidden><small>ИГРОВОЙ ПРОФИЛЬ</small><div class="nickname" id="nickname"></div><div class="grid"><div><small>MINECRAFT UUID</small><div class="value" id="uuid"></div></div><div><small>XBOX XUID</small><div class="value" id="xuid"></div></div><div><small>ЛИЦЕНЗИЯ</small><div class="value">Minecraft Java Edition · подтверждена</div></div></div></section>
<footer class="footer">После завершения проверки вернитесь в Luminants Launcher. Эта страница не сохраняет токены и данные входа.</footer></main>
"##,
            nonce = page.nonce,
            logo = logo
        );
        let _ = page.send_chunk(&first);
        page
    }

    fn finish(mut self, outcome: Result<&Session, &str>) {
        let info = match outcome {
            Ok(session) => json!({
                "ok": true,
                "badge": "JAVA EDITION · ПОДТВЕРЖДЕНО",
                "title": "Вход выполнен.",
                "description": "Лицензия подтверждена. Ваш профиль Minecraft готов к игре.",
                "name": session.account.username,
                "uuid": session.account.uuid,
                "xuid": session.account.xuid.as_deref().unwrap_or("Не предоставлен Xbox Live")
            }),
            Err(error) => {
                let (title, description) = if error
                    .contains("does not have Minecraft Java Edition ownership")
                {
                    (
                        "Нет лицензии Java Edition.",
                        "Для игры требуется Minecraft Java Edition на этом Microsoft-аккаунте.",
                    )
                } else if error.contains("profile not found") {
                    (
                        "Профиль Java не найден.",
                        "Создайте Java-профиль на minecraft.net и повторите вход.",
                    )
                } else if error.contains("Invalid app registration") {
                    (
                        "Доступ Luminants к Minecraft Services отклонён.",
                        "Xbox-проверка прошла, но Minecraft Services не принял Client ID лаунчера. Лицензия игрока ещё не проверялась. Разработчику необходимо получить разрешение AppID у Mojang.",
                    )
                } else if error.contains("ACCOUNT_SUSPENDED") {
                    (
                        "Minecraft ограничил доступ аккаунта.",
                        "Minecraft Services сообщил об ограничении аккаунта. Проверьте его статус через официальную поддержку Minecraft.",
                    )
                } else if error.contains("Minecraft authentication rejected (HTTP 403)") {
                    (
                        "Minecraft Services отклонил запрос.",
                        "Проверка Xbox прошла, но Minecraft Services вернул HTTP 403. Лицензия Java Edition ещё не проверялась; причина отказа не уточнена.",
                    )
                } else if error.contains("AADSTS7000218") {
                    (
                            "Не настроена регистрация Microsoft.",
                            "В Microsoft Entra зарегистрируйте адрес возврата в разделе Mobile and desktop applications и включите public client flows.",
                        )
                } else if error.contains("redirect URI") {
                    (
                            "Неверный адрес возврата Microsoft.",
                            "Проверьте зарегистрированный адрес http://localhost:4528/microsoft/callback в настройках приложения Entra.",
                        )
                } else if error.contains("access_denied") || error.contains("cancel") {
                    (
                        "Вход отменён.",
                        "Повторите авторизацию из Luminants Launcher.",
                    )
                } else {
                    (
                        "Не удалось завершить вход.",
                        "Проверьте сообщение об ошибке в лаунчере и повторите попытку.",
                    )
                };
                json!({
                    "ok": false, "badge": "ПРОВЕРКА НЕ ПРОЙДЕНА",
                    "title": title, "description": description,
                    "name": "", "uuid": "", "xuid": ""
                })
            }
        };
        // External data appears only as textContent, never as executable code
        // or HTML. Escaping < prevents closing the inline script element.
        let data = info
            .to_string()
            .replace('<', "\\u003c")
            .replace('>', "\\u003e")
            .replace('&', "\\u0026");
        let end = format!(
            r#"<script nonce="{nonce}">(()=>{{
const data={data};
const text=(id,value)=>{{document.getElementById(id).textContent=value;}};
document.getElementById("result").dataset.result=data.ok?"success":"error";
text("badge",data.badge);text("title",data.title);text("description",data.description);
document.getElementById("profile").hidden=!data.ok;
if(data.ok){{text("nickname",data.name);text("uuid",data.uuid);text("xuid",data.xuid);}}
}})();</script></body></html>"#,
            nonce = self.nonce
        );
        let _ = self.send_chunk(&end);
        let _ = self.stream.write_all(b"0\r\n\r\n");
        let _ = self.stream.flush();
    }
}

fn callback_request(stream: &mut TcpStream) -> std::io::Result<String> {
    let deadline = Instant::now() + Duration::from_secs(2);
    stream.set_write_timeout(Some(Duration::from_secs(2)))?;
    let mut received = Vec::new();
    let mut buffer = [0u8; 2048];
    while received.len() < MAX_CALLBACK {
        let remaining = deadline.saturating_duration_since(Instant::now());
        if remaining.is_zero() {
            return Err(std::io::Error::new(
                std::io::ErrorKind::TimedOut,
                "callback timeout",
            ));
        }
        stream.set_read_timeout(Some(remaining))?;
        let count = stream.read(&mut buffer)?;
        if count == 0 {
            break;
        }
        if count > MAX_CALLBACK - received.len() {
            return Err(std::io::Error::new(
                std::io::ErrorKind::InvalidData,
                "callback too large",
            ));
        }
        received.extend_from_slice(&buffer[..count]);
        if let Some(end) = received.windows(4).position(|bytes| bytes == b"\r\n\r\n") {
            received.truncate(end + 4);
            return String::from_utf8(received).map_err(|_| {
                std::io::Error::new(std::io::ErrorKind::InvalidData, "callback encoding")
            });
        }
    }
    Err(std::io::Error::new(
        std::io::ErrorKind::InvalidData,
        "incomplete callback headers",
    ))
}

fn wait_for_code(
    listener: TcpListener,
    redirect: url::Url,
    state: String,
) -> Res<(String, BrowserPage)> {
    listener
        .set_nonblocking(true)
        .map_err(|_| "Could not initialize local sign-in listener")?;
    let deadline = Instant::now() + CALLBACK_WAIT;
    let host = format!(
        "localhost:{}",
        redirect.port().ok_or("Microsoft redirect has no port")?
    );
    while Instant::now() < deadline {
        match listener.accept() {
            Ok((mut stream, peer)) => {
                if !peer.ip().is_loopback() {
                    continue;
                }
                let Ok(request) = callback_request(&mut stream) else {
                    reply(&mut stream, 400, "Invalid Microsoft sign-in callback.");
                    continue;
                };
                match parse_callback(&request, &host, redirect.path(), &state) {
                    Callback::Reject(status) => {
                        reply(
                            &mut stream,
                            status,
                            "Unexpected Microsoft sign-in callback.",
                        );
                    }
                    Callback::Done(Ok(code)) => {
                        return Ok((code, BrowserPage::start(stream)));
                    }
                    Callback::Done(Err(error)) => {
                        BrowserPage::start(stream).finish(Err(&error));
                        return Err(error);
                    }
                }
            }
            Err(error) if error.kind() == std::io::ErrorKind::WouldBlock => {
                thread::sleep(Duration::from_millis(75));
            }
            Err(_) => return Err("Local Microsoft sign-in listener failed".into()),
        }
    }
    Err("Microsoft sign-in timed out; restart sign-in from the launcher".into())
}

async fn exchange_code(
    client: &reqwest::Client,
    id: &str,
    code: &str,
    redirect: &str,
    verifier: &str,
) -> Res<MicrosoftTokens> {
    let response = json_response(
        client.post(TOKEN_URL).form(&[
            ("client_id", id),
            ("grant_type", "authorization_code"),
            ("code", code),
            ("redirect_uri", redirect),
            ("code_verifier", verifier),
            ("scope", SCOPES),
        ]),
        Service::Microsoft,
    )
    .await?;
    token_response(&response)
}

async fn renew_microsoft(
    client: &reqwest::Client,
    client_id: &str,
    refresh_token: &str,
) -> Res<MicrosoftTokens> {
    let response = json_response(
        client.post(TOKEN_URL).form(&[
            ("client_id", client_id),
            ("grant_type", "refresh_token"),
            ("refresh_token", refresh_token),
            ("scope", SCOPES),
        ]),
        Service::Microsoft,
    )
    .await?;
    token_response(&response)
}

async fn minecraft_session(
    client: &reqwest::Client,
    client_id: &str,
    microsoft: MicrosoftTokens,
    previous_refresh: Option<&str>,
) -> Res<Session> {
    let xbl = json_response(
        client.post(XBL_URL).json(&json!({
            "Properties": {
                "AuthMethod": "RPS",
                "SiteName": "user.auth.xboxlive.com",
                "RpsTicket": format!("d={}", microsoft.access)
            },
            "RelyingParty": "http://auth.xboxlive.com",
            "TokenType": "JWT"
        })),
        Service::XboxLive,
    )
    .await?;
    let xbl_token = nonempty(&xbl, "Token", "Xbox Live")?;
    let xbl_hash = nonempty(&xbl["DisplayClaims"]["xui"][0], "uhs", "Xbox Live")?;

    let xsts = json_response(
        client.post(XSTS_URL).json(&json!({
            "Properties": {
                "SandboxId": "RETAIL",
                "UserTokens": [xbl_token]
            },
            "RelyingParty": "rp://api.minecraftservices.com/",
            "TokenType": "JWT"
        })),
        Service::Xsts,
    )
    .await?;
    let claims = &xsts["DisplayClaims"]["xui"][0];
    let hash = nonempty(claims, "uhs", "Xbox security token")?;
    if xbl_hash != hash {
        return Err("Xbox authentication returned inconsistent account identities".into());
    }
    let identity = format!(
        "XBL3.0 x={hash};{}",
        nonempty(&xsts, "Token", "Xbox security token")?
    );
    let mc = json_response(
        client
            .post(MINECRAFT_TOKEN_URL)
            .json(&json!({ "identityToken": identity })),
        Service::Minecraft,
    )
    .await?;
    let issued_at = Instant::now();
    if mc["token_type"]
        .as_str()
        .is_some_and(|kind| !kind.eq_ignore_ascii_case("Bearer"))
    {
        return Err("Minecraft returned an unsupported access token".into());
    }
    let token = nonempty(&mc, "access_token", "Minecraft")?.to_owned();
    let lifetime = mc["expires_in"]
        .as_u64()
        .filter(|seconds| *seconds > 0 && *seconds <= 7 * 24 * 60 * 60)
        .ok_or("Minecraft returned an invalid token lifetime")?;

    let entitlements = json_response(
        client.get(ENTITLEMENTS_URL).bearer_auth(&token),
        Service::Entitlements,
    )
    .await?;
    if !entitlement_owns_java(&entitlements)? {
        return Err("This Microsoft account does not have Minecraft Java Edition ownership".into());
    }

    let profile = json_response(
        client.get(PROFILE_URL).bearer_auth(&token),
        Service::Profile,
    )
    .await?;
    let username = nonempty(&profile, "name", "Minecraft profile")?;
    let uuid = nonempty(&profile, "id", "Minecraft profile")?;
    if !valid_uuid(uuid)
        || username.len() < 3
        || username.len() > 16
        || !username
            .bytes()
            .all(|byte| byte.is_ascii_alphanumeric() || byte == b'_')
    {
        return Err("Minecraft profile returned an invalid username or UUID".into());
    }
    let xuid = claims["xid"]
        .as_str()
        .or_else(|| xbl["DisplayClaims"]["xui"][0]["xid"].as_str())
        .unwrap_or("")
        .to_owned();
    let display_xuid = if !xuid.is_empty() && xuid.bytes().all(|byte| byte.is_ascii_digit()) {
        Some(xuid.clone())
    } else {
        None
    };
    Ok(Session {
        account: Account {
            username: username.to_owned(),
            uuid: uuid.to_owned(),
            xuid: display_xuid,
        },
        token,
        xuid,
        client_id: client_id.to_owned(),
        expires: issued_at + Duration::from_secs(lifetime.saturating_sub(60)),
        refresh_token: microsoft
            .refresh
            .or_else(|| previous_refresh.map(str::to_owned)),
    })
}

/// Launch the real Microsoft OAuth Authorization Code + PKCE flow using the
/// application's registered public client ID.
///
/// Requirements:
/// - Microsoft Entra app: personal accounts, Mobile/Desktop public client.
/// - Register the exact `http://localhost:4528/microsoft/callback` callback.
///   Override LUMINANTS_MICROSOFT_REDIRECT_URI only if the new URI is registered.
/// - Request XboxLive.signin + offline_access scopes.
/// - Minecraft services may additionally require approval of this app ID.
///
/// No Microsoft app ID or a rejected registration means a real error.
pub async fn login(app: &tauri::AppHandle, client: &reqwest::Client) -> Res<Session> {
    let client_id = configured_client_id()?;
    login_with_client_id(app, client, &client_id).await
}

/// Same flow for clients that supply their own registered public application ID.
pub async fn login_with_client_id(
    app: &tauri::AppHandle,
    _client: &reqwest::Client,
    client_id: &str,
) -> Res<Session> {
    if !valid_client_id(client_id) {
        return Err("Microsoft client ID is not a valid application GUID".into());
    }
    let client = auth_client()?;

    let redirect = configured_redirect_uri()?;
    let port = redirect.port().ok_or("Microsoft redirect has no port")?;
    // The full redirect URI must exactly match the registered URI; bind only
    // its fixed port, and only to loopback (never 0.0.0.0).
    let listener = TcpListener::bind(("127.0.0.1", port)).map_err(|_| {
        format!("Microsoft sign-in port {port} is unavailable; close the app using it")
    })?;
    let verifier = random_verifier();
    let state = random_verifier();
    let authorization = oauth_url(client_id, redirect.as_str(), &state, &verifier);

    app.opener()
        .open_url(authorization.as_str(), None::<&str>)
        .map_err(|_| "Unable to open the system browser for Microsoft sign-in")?;

    let callback_redirect = redirect.clone();
    let (code, page) =
        tokio::task::spawn_blocking(move || wait_for_code(listener, callback_redirect, state))
            .await
            .map_err(|_| "Local Microsoft sign-in listener failed")??;
    let result: Res<Session> = async {
        let microsoft =
            exchange_code(&client, client_id, &code, redirect.as_str(), &verifier).await?;
        let session = minecraft_session(&client, client_id, microsoft, None).await?;
        persist_session(&session).await?;
        Ok(session)
    }
    .await;
    page.finish(result.as_ref().map_err(String::as_str));
    result
}

fn saved_refresh(session: &Session) -> Res<SavedRefresh> {
    Ok(SavedRefresh {
        client_id: session.client_id.clone(),
        uuid: session.account.uuid.clone(),
        refresh_token: session
            .refresh_token
            .clone()
            .ok_or("Microsoft did not return a refresh token; sign in again")?,
    })
}

async fn persist_session(session: &Session) -> Res<()> {
    credentials::save(saved_refresh(session)?).await
}

fn verify_saved_identity(saved: &SavedRefresh, client_id: &str) -> Res<()> {
    if !saved.client_id.eq_ignore_ascii_case(client_id) {
        return Err(
            "Saved Microsoft credentials belong to another application registration; sign in again"
                .into(),
        );
    }
    Ok(())
}

fn verify_account(expected_uuid: &str, next: &Session) -> Res<()> {
    if !next.account.uuid.eq_ignore_ascii_case(expected_uuid) {
        return Err("Microsoft account identity changed; sign in again".into());
    }
    Ok(())
}

/// Restore only after a fresh OAuth exchange and ownership/profile verification.
/// Absence is normal; inaccessible or invalid credentials are explicit errors.
pub async fn restore(_client: &reqwest::Client) -> Res<Option<Session>> {
    let Some(saved) = credentials::load().await? else {
        return Ok(None);
    };
    let client_id = configured_client_id()?;
    verify_saved_identity(&saved, &client_id)?;
    let client = auth_client()?;
    let microsoft = renew_microsoft(&client, &client_id, &saved.refresh_token).await?;
    let session =
        minecraft_session(&client, &client_id, microsoft, Some(&saved.refresh_token)).await?;
    verify_account(&saved.uuid, &session)?;
    persist_session(&session).await?;
    Ok(Some(session))
}

/// Delete the durable credential before committing local logout. Errors must
/// remain visible because the stored credential may still be present.
pub async fn forget_credentials() -> Res<()> {
    credentials::forget().await
}

/// Refresh a native session with the Microsoft offline_access refresh token,
/// then repeat the Xbox Live, XSTS, Minecraft entitlement and profile checks.
/// Returned session replaces the previous one, including rotated refresh token.
pub async fn refresh(_client: &reqwest::Client, previous: &Session) -> Res<Session> {
    if !valid_client_id(&previous.client_id) {
        return Err("Microsoft client registration is invalid".into());
    }
    let refresh_token = previous
        .refresh_token
        .as_deref()
        .ok_or("This Microsoft session cannot be refreshed; sign in again")?;
    let client = auth_client()?;
    let microsoft = renew_microsoft(&client, &previous.client_id, refresh_token).await?;
    let next =
        minecraft_session(&client, &previous.client_id, microsoft, Some(refresh_token)).await?;
    verify_account(&previous.account.uuid, &next)?;
    persist_session(&next).await?;
    Ok(next)
}

/// Clears native in-memory credentials after successful forget_credentials;
/// this is local sign-out, not a claim
/// that Microsoft has globally revoked already-issued bearer tokens.
pub fn logout(session: &mut Option<Session>) {
    *session = None;
}

#[cfg(test)]
mod tests {
    use super::*;

    const ID: &str = "12345678-1234-1234-1234-123456789abc";

    #[test]
    fn pkce_is_s256_and_random() {
        let a = random_verifier();
        let b = random_verifier();
        assert_eq!(a.len(), 43);
        assert_ne!(a, b);
        assert!(a
            .bytes()
            .all(|byte| byte.is_ascii_alphanumeric() || byte == b'-' || byte == b'_'));
        assert_eq!(
            pkce_challenge("dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk"),
            "E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM"
        );
    }

    #[test]
    fn public_client_and_query_require_native_pkce() {
        assert!(valid_client_id(ID));
        assert!(!valid_client_id("not-a-client-id"));
        let url = oauth_url(
            ID,
            "http://localhost:12345/callback",
            "state123",
            "verifier",
        );
        let params = url
            .query_pairs()
            .collect::<std::collections::HashMap<_, _>>();
        assert_eq!(params["response_type"], "code");
        assert_eq!(params["state"], "state123");
        assert_eq!(params["code_challenge_method"], "S256");
        assert_eq!(params["redirect_uri"], "http://localhost:12345/callback");
        assert_eq!(params["scope"], SCOPES);
        assert!(!params.contains_key("client_secret"));
        assert!(validate_redirect_uri(DEFAULT_REDIRECT_URI).is_ok());
        assert!(validate_redirect_uri("http://127.0.0.1:4528/microsoft/callback").is_err());
        assert!(validate_redirect_uri("https://localhost:4528/microsoft/callback").is_err());
        assert!(
            validate_redirect_uri("http://localhost:4528/microsoft/callback?secret=1").is_err()
        );
    }

    #[test]
    fn callback_checks_host_state_and_duplicates() {
        let request = |suffix: &str, host: &str| {
            format!("GET /callback?{suffix} HTTP/1.1\r\nHost: {host}\r\n\r\n")
        };
        let host = "localhost:52334";
        let ok = request("state=secret&code=authorization", host);
        assert!(
            matches!(parse_callback(&ok, host, "/callback", "secret"), Callback::Done(Ok(s)) if s == "authorization")
        );
        let bad_state = request("state=wrong&code=stolen", host);
        assert!(matches!(
            parse_callback(&bad_state, host, "/callback", "secret"),
            Callback::Reject(400)
        ));
        let duplicate = request("state=secret&state=secret&code=authorization", host);
        assert!(matches!(
            parse_callback(&duplicate, host, "/callback", "secret"),
            Callback::Reject(400)
        ));
        let other_host = request("state=secret&code=authorization", "evil.example");
        assert!(matches!(
            parse_callback(&other_host, host, "/callback", "secret"),
            Callback::Reject(400)
        ));
        let denied = request("state=secret&error=access_denied", host);
        assert!(matches!(
            parse_callback(&denied, host, "/callback", "secret"),
            Callback::Done(Err(_))
        ));
        let ambiguous = request("state=secret&code=token&error=access_denied", host);
        assert!(matches!(
            parse_callback(&ambiguous, host, "/callback", "secret"),
            Callback::Reject(400)
        ));
        let missing = request("state=secret", host);
        assert!(matches!(
            parse_callback(&missing, host, "/callback", "secret"),
            Callback::Done(Err(_))
        ));
    }

    #[test]
    fn completed_browser_page_shows_verified_profile_without_credentials() {
        let listener = TcpListener::bind(("127.0.0.1", 0)).unwrap();
        let address = listener.local_addr().unwrap();
        let server = std::thread::spawn(move || {
            let (stream, _) = listener.accept().unwrap();
            let session = Session {
                account: Account {
                    username: "JavaTester".into(),
                    uuid: "0123456789abcdef0123456789abcdef".into(),
                    xuid: Some("2535401234567890".into()),
                },
                token: "DO_NOT_LEAK_ACCESS_TOKEN".into(),
                xuid: "2535401234567890".into(),
                client_id: ID.into(),
                expires: Instant::now(),
                refresh_token: Some("DO_NOT_LEAK_REFRESH_TOKEN".into()),
            };
            BrowserPage::start(stream).finish(Ok(&session));
        });
        let mut client = TcpStream::connect(address).unwrap();
        client
            .set_read_timeout(Some(Duration::from_secs(5)))
            .unwrap();
        let mut response = String::new();
        client.read_to_string(&mut response).unwrap();
        server.join().unwrap();
        assert!(response.contains("Transfer-Encoding: chunked"));
        assert!(response.contains("Content-Security-Policy:"));
        assert!(response.contains("history.replaceState"));
        assert!(response.contains("location.pathname"));
        assert!(response.contains("aria-label=\"LUMINANTS\""));
        assert!(response.contains("viewBox=\"165 407 1625 290\""));
        assert!(response.contains("JavaTester"));
        assert!(response.contains("2535401234567890"));
        assert!(response.contains("0123456789abcdef0123456789abcdef"));
        assert!(!response.contains("DO_NOT_LEAK_ACCESS_TOKEN"));
        assert!(!response.contains("DO_NOT_LEAK_REFRESH_TOKEN"));
    }

    #[test]
    fn denied_java_entitlement_gets_a_visible_error_not_a_profile() {
        let listener = TcpListener::bind(("127.0.0.1", 0)).unwrap();
        let address = listener.local_addr().unwrap();
        let server = std::thread::spawn(move || {
            let (stream, _) = listener.accept().unwrap();
            BrowserPage::start(stream).finish(Err(
                "This Microsoft account does not have Minecraft Java Edition ownership",
            ));
        });
        let mut client = TcpStream::connect(address).unwrap();
        client
            .set_read_timeout(Some(Duration::from_secs(5)))
            .unwrap();
        let mut response = String::new();
        client.read_to_string(&mut response).unwrap();
        server.join().unwrap();
        assert!(response.contains("Нет лицензии Java Edition"));
        assert!(response.contains(r#""ok":false"#));
        assert!(!response.contains(r#""ok":true"#));
    }

    #[test]
    fn browser_result_escapes_untrusted_profile_text() {
        let listener = TcpListener::bind(("127.0.0.1", 0)).unwrap();
        let address = listener.local_addr().unwrap();
        let server = std::thread::spawn(move || {
            let (stream, _) = listener.accept().unwrap();
            let session = Session {
                account: Account {
                    username: "</script><script>window.evil=true</script>".into(),
                    uuid: "0123456789abcdef0123456789abcdef".into(),
                    xuid: None,
                },
                token: "UNSAFE_TEST_ACCESS_TOKEN".into(),
                xuid: String::new(),
                client_id: ID.into(),
                expires: Instant::now(),
                refresh_token: Some("UNSAFE_TEST_REFRESH_TOKEN".into()),
            };
            BrowserPage::start(stream).finish(Ok(&session));
        });
        let mut client = TcpStream::connect(address).unwrap();
        client
            .set_read_timeout(Some(Duration::from_secs(5)))
            .unwrap();
        let mut response = String::new();
        client.read_to_string(&mut response).unwrap();
        server.join().unwrap();
        assert!(!response.contains("</script><script>window.evil=true</script>"));
        assert!(response.contains(r"\u003c/script\u003e"));
        assert!(!response.contains("UNSAFE_TEST_ACCESS_TOKEN"));
        assert!(!response.contains("UNSAFE_TEST_REFRESH_TOKEN"));
    }

    #[test]
    fn entitlement_gate_checks_java_not_bedrock() {
        assert!(!entitlement_owns_java(&json!({"items": []})).unwrap());
        assert!(!entitlement_owns_java(&json!({"items": [
            {"name": "game_minecraft_bedrock"},
            {"name": "product_minecraft_bedrock"},
            {"name": "unrelated_item"}
        ]}))
        .unwrap());
        assert!(entitlement_owns_java(&json!({"items": [
            {"name": "product_minecraft"}
        ]}))
        .unwrap());
        assert!(entitlement_owns_java(&json!({"items": [
            {"name": "game_minecraft"}
        ]}))
        .unwrap());
        assert!(entitlement_owns_java(&json!({})).is_err());
    }

    #[test]
    fn callback_rejects_incomplete_and_normalized_requests() {
        let host = "localhost:4528";
        for request in [
            "GET /microsoft/callback?state=s&code=c HTTP/1.1\r\nHost: localhost:4528\r\n",
            "GET /other/../microsoft/callback?state=s&code=c HTTP/1.1\r\nHost: localhost:4528\r\n\r\n",
            "GET /microsoft/callback?state=s&code=c HTTP/1.9\r\nHost: localhost:4528\r\n\r\n",
            "GET /microsoft/callback?state=s&code=c HTTP/1.1\r\n\r\nHost: localhost:4528\r\n",
        ] {
            assert!(matches!(parse_callback(request, host, "/microsoft/callback", "s"), Callback::Reject(_)));
        }
    }

    #[test]
    fn callback_reader_rejects_partial_headers_on_eof() {
        let listener = TcpListener::bind(("127.0.0.1", 0)).unwrap();
        let mut sender = TcpStream::connect(listener.local_addr().unwrap()).unwrap();
        sender
            .write_all(b"GET /callback HTTP/1.1\r\nHost: localhost\r\n")
            .unwrap();
        sender.shutdown(std::net::Shutdown::Write).unwrap();
        let (mut receiver, _) = listener.accept().unwrap();
        assert_eq!(
            callback_request(&mut receiver).unwrap_err().kind(),
            std::io::ErrorKind::InvalidData
        );
    }

    #[test]
    fn token_and_profile_validation_do_not_make_up_credentials() {
        assert!(token_response(
            &json!({"token_type": "Bearer", "expires_in": 3600, "access_token": "real-token"})
        )
        .is_ok());
        assert!(token_response(&json!({"token_type": "Bearer", "expires_in": 3600})).is_err());
        assert!(token_response(
            &json!({"token_type": "Basic", "expires_in": 3600, "access_token": "token"})
        )
        .is_err());
        assert!(valid_uuid("0123456789abcdef0123456789ABCDEF"));
        assert!(!valid_uuid("faked-uuid"));
    }

    #[test]
    fn xsts_errors_are_specific() {
        let response = json!({"XErr": 2148916238u64});
        let err = response_error(Service::Xsts, reqwest::StatusCode::UNAUTHORIZED, &response);
        assert!(err.contains("child account"));
    }

    #[test]
    fn minecraft_403_distinguishes_unapproved_app_from_account_suspension() {
        let status = reqwest::StatusCode::FORBIDDEN;
        let app_denied = json!({
            "path": "/authentication/login_with_xbox",
            "errorMessage": "Invalid app registration, see https://aka.ms/AppRegInfo for more information"
        });
        let error = response_error(Service::Minecraft, status, &app_denied);
        assert!(error.contains("Invalid app registration"));
        assert!(error.contains("ownership has not been checked"));
        assert!(error.contains("mce-reviewappid"));

        let suspended = json!({
            "details": {"reason": "ACCOUNT_SUSPENDED"},
            "errorMessage": "Your account has been suspended"
        });
        let error = response_error(Service::Minecraft, status, &suspended);
        assert!(error.contains("ACCOUNT_SUSPENDED"));
        assert!(!error.contains("Invalid app registration"));
        assert!(!error.contains("mce-reviewappid"));

        let other = json!({
            "errorMessage": "user=jane@example.com secret_token=sensitive"
        });
        let error = response_error(Service::Minecraft, status, &other);
        assert!(error.contains("HTTP 403"));
        assert!(error.contains("did not identify"));
        assert!(!error.contains("jane@example.com"));
        assert!(!error.contains("secret_token"));
    }

    #[test]
    fn microsoft_token_errors_identify_misconfigured_public_client_without_leaking_details() {
        let invalid_client = json!({
            "error": "invalid_client",
            "error_codes": [7000218],
            "error_description": "AADSTS7000218: auth detail about user@example.com with access_token=do-not-leak"
        });
        let error = response_error(
            Service::Microsoft,
            reqwest::StatusCode::BAD_REQUEST,
            &invalid_client,
        );
        assert!(error.contains("AADSTS7000218"));
        assert!(error.contains("Mobile and desktop applications"));
        assert!(!error.contains("user@example.com"));
        assert!(!error.contains("do-not-leak"));

        let missing_redirect = json!({
            "error": "invalid_client",
            "error_description": "AADSTS50011: wrong reply URL secret_value=hidden"
        });
        let error = response_error(
            Service::Microsoft,
            reqwest::StatusCode::BAD_REQUEST,
            &missing_redirect,
        );
        assert!(error.contains("redirect URI"));
        assert!(!error.contains("secret_value"));

        let wrong_id = json!({ "error": "unauthorized_client", "error_codes": [700016] });
        assert!(response_error(
            Service::Microsoft,
            reqwest::StatusCode::BAD_REQUEST,
            &wrong_id
        )
        .contains("AADSTS700016"));
        let unknown = json!({
            "error": "invalid_client",
            "error_description": "AADSTS799999: sensitive-provider-info"
        });
        let error = response_error(
            Service::Microsoft,
            reqwest::StatusCode::BAD_REQUEST,
            &unknown,
        );
        assert!(error.contains("invalid_client"));
        assert!(!error.contains("sensitive-provider-info"));
    }

    #[test]
    fn restored_session_requires_original_client_and_account() {
        let uuid = "0123456789abcdef0123456789abcdef";
        let saved = SavedRefresh {
            client_id: ID.into(),
            uuid: uuid.into(),
            refresh_token: "fixture-refresh".into(),
        };
        assert!(verify_saved_identity(&saved, &ID.to_ascii_uppercase()).is_ok());
        assert!(verify_saved_identity(&saved, "aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa").is_err());
        let mut session = Session {
            account: Account {
                username: "Fixture".into(),
                uuid: uuid.to_ascii_uppercase(),
                xuid: None,
            },
            token: "fixture-access".into(),
            xuid: "fixture-xuid".into(),
            client_id: ID.into(),
            expires: Instant::now(),
            refresh_token: Some("fixture-rotated".into()),
        };
        assert!(verify_account(&saved.uuid, &session).is_ok());
        let rotated = saved_refresh(&session).unwrap();
        assert!(rotated.refresh_token == "fixture-rotated");
        session.account.uuid = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa".into();
        assert!(verify_account(&saved.uuid, &session).is_err());
        session.refresh_token = None;
        assert!(saved_refresh(&session).is_err());
    }
}
