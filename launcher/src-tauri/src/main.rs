#![cfg_attr(not(debug_assertions), windows_subsystem = "windows")]
mod auth;
mod download;
mod ely_agent;
mod engine;
mod game_process;
mod launch_prefix;
mod manifest;
use manifest::{Manifest, Res};
use serde::{Deserialize, Serialize};
use std::{
    collections::{BTreeMap, VecDeque},
    io::{Read, Seek, SeekFrom},
    path::{Path, PathBuf},
    sync::{
        atomic::{AtomicBool, Ordering},
        Arc, Mutex,
    },
    time::{Duration, Instant},
};
use tauri::{AppHandle, Emitter, Manager, State};
use tauri_plugin_dialog::{DialogExt, MessageDialogButtons};
use tauri_plugin_opener::OpenerExt;
use tokio::io::{AsyncRead, AsyncReadExt, AsyncWriteExt};

#[derive(Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
struct Settings {
    installation_dir: String,
    java_path: Option<String>,
    memory_mb: u32,
    width: u32,
    height: u32,
    close_on_launch: bool,
    #[serde(default)]
    fullscreen: bool,
    #[serde(default)]
    jvm_args: Vec<String>,
    #[serde(default)]
    game_args: Vec<String>,
    #[serde(default)]
    launch_prefix: String,
}
#[derive(Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
struct Progress {
    stage: String,
    message: String,
    percent: Option<f64>,
    downloaded_bytes: u64,
    #[serde(default)]
    network_bytes: u64,
    total_bytes: u64,
    completed_files: usize,
    total_files: usize,
    speed_bytes_per_second: u64,
    eta_seconds: Option<u64>,
}
#[derive(Clone, Serialize)]
#[serde(rename_all = "camelCase")]
struct InstalledMod {
    id: String,
    version: String,
    installed: bool,
}
#[derive(Clone, Serialize)]
#[serde(rename_all = "camelCase")]
struct LauncherState {
    status: String,
    progress: Option<Progress>,
    #[serde(rename = "resumeOperation")]
    paused_operation: Option<String>,
    settings: Settings,
    error: Option<String>,
    installed_mods: Vec<InstalledMod>,
}
struct Inner {
    state: LauncherState,
    manifest: Option<Manifest>,
    plan: Option<engine::Plan>,
    resume_plan: Option<engine::Plan>,
    checkpoint: Option<InstallCheckpoint>,
}
#[derive(Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
struct InstallCheckpoint {
    manifest_hash: String,
    operation: String,
    #[serde(default)]
    runtime: Option<engine::Artifact>,
    #[serde(default)]
    progress: Option<Progress>,
}
struct Core {
    inner: Mutex<Inner>,
    client: reqwest::Client,
    auth: auth::AuthService,
    config: PathBuf,
    cancel: AtomicBool,
    busy: AtomicBool,
    disable_luminants_mod: bool,
    close_requested: AtomicBool,
    close_prompt_pending: AtomicBool,
    native_close_dialog_open: AtomicBool,
    game_stop: Mutex<Option<tokio::sync::oneshot::Sender<()>>>,
    game_process: Mutex<Option<game_process::GameProcessGuard>>,
    checkpoint_io: Mutex<Option<Instant>>,
    transfer_meter: Mutex<TransferMeter>,
}
#[derive(Default)]
struct TransferMeter {
    stage: String,
    samples: VecDeque<(Instant, u64)>,
}
impl TransferMeter {
    fn bytes_per_second(&mut self, stage: &str, network_bytes: u64) -> u64 {
        let now = Instant::now();
        if self.stage != stage
            || self
                .samples
                .back()
                .is_some_and(|(_, previous)| network_bytes < *previous)
        {
            self.stage = stage.to_owned();
            self.samples.clear();
        }
        self.samples.push_back((now, network_bytes));
        while self.samples.len() > 2
            && self
                .samples
                .get(1)
                .is_some_and(|(time, _)| now.duration_since(*time) >= Duration::from_secs(3))
        {
            self.samples.pop_front();
        }
        let Some((old_time, old_bytes)) = self.samples.front() else {
            return 0;
        };
        let elapsed_ms = now.duration_since(*old_time).as_millis();
        if elapsed_ms < 600 || network_bytes <= *old_bytes {
            return 0;
        }
        let transferred = network_bytes - *old_bytes;
        (u128::from(transferred) * 1000 / elapsed_ms).min(u128::from(u64::MAX)) as u64
    }
}
type Shared = Arc<Core>;
fn lock(c: &Core) -> std::sync::MutexGuard<'_, Inner> {
    c.inner.lock().unwrap_or_else(|e| e.into_inner())
}
fn snapshot(c: &Core) -> LauncherState {
    lock(c).state.clone()
}
fn publish(app: &AppHandle, c: &Core) {
    let _ = app.emit("launcher-state", snapshot(c));
}
fn update(app: &AppHandle, c: &Core, status: &str, error: Option<String>) {
    {
        let mut i = lock(c);
        i.state.status = status.into();
        i.state.error = error;
        if !matches!(
            status,
            "INSTALLING" | "REPAIRING" | "PAUSING" | "PAUSED" | "CHECKING"
        ) {
            i.state.progress = None
        }
        if !matches!(status, "INSTALLING" | "REPAIRING" | "PAUSING" | "PAUSED") {
            i.state.paused_operation = None;
        }
    }
    publish(app, c)
}
fn save_json<T: Serialize>(path: &Path, data: &T) -> Res<()> {
    let parent = path.parent().ok_or("Missing parent")?;
    std::fs::create_dir_all(parent).map_err(|e| e.to_string())?;
    let mut f = tempfile::NamedTempFile::new_in(parent).map_err(|e| e.to_string())?;
    serde_json::to_writer(&mut f, data).map_err(|e| e.to_string())?;
    f.as_file().sync_all().map_err(|e| e.to_string())?;
    f.persist(path).map_err(|e| e.to_string())?;
    Ok(())
}
fn read_json<T: serde::de::DeserializeOwned>(path: &Path) -> Option<T> {
    serde_json::from_reader(std::fs::File::open(path).ok()?).ok()
}
fn manifest_hash(m: &Manifest) -> Res<String> {
    use sha2::{Digest, Sha256};
    Ok(hex::encode(Sha256::digest(
        serde_json::to_vec(m).map_err(|e| e.to_string())?,
    )))
}
fn checkpoint_path(root: &Path) -> Res<PathBuf> {
    download::safe_join(root, "cache/install-checkpoint.json")
}
fn write_checkpoint(root: &Path, value: &InstallCheckpoint) -> Res<()> {
    download::check_root(root)?;
    save_json(&checkpoint_path(root)?, value)
}
fn clear_checkpoint(root: &Path) -> Res<()> {
    let path = checkpoint_path(root)?;
    match std::fs::symlink_metadata(&path) {
        Ok(meta) if meta.is_file() => std::fs::remove_file(path).map_err(|e| e.to_string()),
        Ok(_) => Err("Unsafe installation checkpoint".into()),
        Err(e) if e.kind() == std::io::ErrorKind::NotFound => Ok(()),
        Err(e) => Err(e.to_string()),
    }
}
fn valid_runtime_artifact(a: &engine::Artifact) -> bool {
    if !manifest::hash_ok(&a.hash, 64)
        || a.path != format!("cache/{}.runtime", a.hash)
        || a.size.is_some_and(|s| s == 0 || s > 2_000_000_000)
    {
        return false;
    }
    let Ok(url) = url::Url::parse(&a.url) else {
        return false;
    };
    url.scheme() == "https"
        && url.host_str() == Some("github.com")
        && url.port_or_known_default() == Some(443)
        && url.username().is_empty()
        && url.password().is_none()
        && url
            .path()
            .starts_with("/adoptium/temurin25-binaries/releases/download/")
}
fn read_checkpoint(root: &Path, m: &Manifest) -> Option<InstallCheckpoint> {
    let path = checkpoint_path(root).ok()?;
    let meta = std::fs::symlink_metadata(&path).ok()?;
    if !meta.is_file() || meta.len() > 8192 {
        return None;
    }
    let saved: InstallCheckpoint = read_json(&path)?;
    (saved.manifest_hash == manifest_hash(m).ok()?
        && matches!(saved.operation.as_str(), "INSTALLING" | "REPAIRING")
        && saved.runtime.as_ref().is_none_or(valid_runtime_artifact))
    .then_some(saved)
}
// Serialize checkpoint writes while holding the IO guard so older progress
// snapshots cannot overwrite a newer Java package or finished paused marker.
fn persist_checkpoint(c: &Core, force: bool) -> Res<()> {
    let mut written = c.checkpoint_io.lock().unwrap_or_else(|e| e.into_inner());
    if !force && written.is_some_and(|t| t.elapsed().as_millis() < 750) {
        return Ok(());
    }
    let (directory, checkpoint) = {
        let inner = lock(c);
        (root(&inner.state.settings), inner.checkpoint.clone())
    };
    if let Some(checkpoint) = checkpoint {
        write_checkpoint(&directory, &checkpoint)?;
        *written = Some(Instant::now());
    }
    Ok(())
}
fn root(s: &Settings) -> PathBuf {
    PathBuf::from(&s.installation_dir)
}
fn unsafe_filesystem_link(meta: &std::fs::Metadata) -> bool {
    if meta.file_type().is_symlink() {
        return true;
    }
    #[cfg(windows)]
    {
        use std::os::windows::fs::MetadataExt;
        // Junctions and reparse points are not necessarily symlinks in Rust.
        if meta.file_attributes() & 0x400 != 0 {
            return true;
        }
    }
    false
}
fn validate_directory_tree_path(path: &Path) -> Res<()> {
    use std::path::Component;
    if !path.is_absolute()
        || path
            .components()
            .any(|component| matches!(component, Component::CurDir | Component::ParentDir))
        || path.parent().is_none_or(|parent| parent == path)
    {
        return Err("Invalid installation directory path".into());
    }
    let mut prefix = PathBuf::new();
    for component in path.components() {
        prefix.push(component.as_os_str());
        match prefix.symlink_metadata() {
            Ok(metadata) if unsafe_filesystem_link(&metadata) => {
                return Err("Links and reparse points in installation paths are forbidden".into());
            }
            Ok(metadata) if prefix != path && !metadata.is_dir() => {
                return Err("Installation path contains a file instead of a directory".into());
            }
            Ok(_) => {}
            Err(error) if error.kind() == std::io::ErrorKind::NotFound => {}
            Err(error) => return Err(error.to_string()),
        }
    }
    Ok(())
}

fn hash_file_sha256(path: &Path) -> Res<[u8; 32]> {
    use sha2::{Digest, Sha256};
    use std::io::Read;
    let mut file = std::fs::File::open(path).map_err(|e| e.to_string())?;
    let mut hash = Sha256::new();
    let mut buf = [0u8; 131072];
    loop {
        let n = file.read(&mut buf).map_err(|e| e.to_string())?;
        if n == 0 {
            break;
        }
        hash.update(&buf[..n]);
    }
    Ok(hash.finalize().into())
}

/// Replicates the recognized installation into a private directory beside the
/// destination and only publishes after checking every copied file. The old
/// installation is intentionally retained as a recovery copy.
fn migrate_verified_tree(
    source: &Path,
    destination: &Path,
    cancel: &AtomicBool,
    mut progress: impl FnMut(u64),
) -> Res<()> {
    validate_directory_tree_path(source)?;
    validate_directory_tree_path(destination)?;
    if source == destination || source.starts_with(destination) || destination.starts_with(source) {
        return Err("Overlapping game installation directories".into());
    }
    if !source.is_dir() {
        return Err("Original installation directory is missing".into());
    }
    // Also exclude installation or repair operations in another launcher
    // process while files are being copied for migration.
    let _source_lock = engine::installation_lock(source)?;
    let parent = destination.parent().ok_or("Missing destination parent")?;
    std::fs::create_dir_all(parent).map_err(|e| e.to_string())?;
    if destination.exists()
        && std::fs::read_dir(destination)
            .map_err(|e| e.to_string())?
            .next()
            .is_some()
    {
        return Err("Choose an empty installation directory to migrate existing game files".into());
    }
    let staging = tempfile::Builder::new()
        .prefix(".luminants-copy-")
        .tempdir_in(parent)
        .map_err(|e| e.to_string())?;
    let mut stack = vec![(source.to_owned(), staging.path().to_owned())];
    let mut entries = 0u64;
    let mut bytes = 0u64;
    while let Some((from, into)) = stack.pop() {
        if cancel.load(Ordering::Relaxed) {
            return Err("Game directory migration cancelled".into());
        }
        for entry in std::fs::read_dir(&from).map_err(|e| e.to_string())? {
            let entry = entry.map_err(|e| e.to_string())?;
            // The advisory lock belongs to the old installation's inode and
            // must not be copied into the new instance as user game data.
            if from == source && entry.file_name() == ".install.lock" {
                continue;
            }
            entries += 1;
            if entries > 1_000_000 {
                return Err("Installation contains too many files".into());
            }
            let metadata = std::fs::symlink_metadata(entry.path()).map_err(|e| e.to_string())?;
            let target = into.join(entry.file_name());
            if unsafe_filesystem_link(&metadata) {
                return Err("Cannot migrate a directory with links or reparse points".into());
            }
            if metadata.is_dir() {
                std::fs::create_dir(&target).map_err(|e| e.to_string())?;
                stack.push((entry.path(), target));
                continue;
            }
            if !metadata.is_file() {
                return Err("Unsupported file type inside the game directory".into());
            }
            bytes = bytes
                .checked_add(metadata.len())
                .ok_or("Game directory too large")?;
            if bytes > 200 * 1024 * 1024 * 1024 {
                return Err("Game directory exceeds the migration size limit".into());
            }
            std::fs::copy(entry.path(), &target).map_err(|e| e.to_string())?;
            std::fs::set_permissions(&target, metadata.permissions()).map_err(|e| e.to_string())?;
            if hash_file_sha256(&entry.path())? != hash_file_sha256(&target)? {
                return Err(format!(
                    "Migration copy failed verification: {}",
                    entry.path().display()
                ));
            }
            progress(bytes);
        }
    }
    if cancel.load(Ordering::Relaxed) {
        return Err("Game directory migration cancelled".into());
    }
    if destination.exists() {
        std::fs::remove_dir(destination).map_err(|e| e.to_string())?;
    }
    std::fs::rename(staging.path(), destination).map_err(|e| e.to_string())?;
    Ok(())
}
fn plan_matches_manifest(plan: &engine::Plan, manifest: &Manifest) -> bool {
    if plan.revision != manifest.revision || plan.artifacts.len() <= 100 {
        return false;
    }
    let pinned = |path: String, hash: &str, size: u64, url: &str| {
        plan.artifacts.iter().any(|a| {
            a.path == path
                && a.hash.eq_ignore_ascii_case(hash)
                && a.size == Some(size)
                && a.url == url
        })
    };
    manifest
        .mods
        .iter()
        .all(|m| pinned(format!("mods/{}.jar", m.id), &m.sha512, m.size, &m.url))
        && manifest.resource_packs.managed.iter().all(|p| {
            pinned(
                format!("resourcepacks/{}.zip", p.id),
                &p.sha512,
                p.size,
                &p.url,
            )
        })
}
fn plan_matches_authoritative_metadata(saved: &engine::Plan, official: &engine::Plan) -> bool {
    let mut candidate = saved.clone();
    // The chosen Java installation is a local setting, not signed remote
    // metadata. Every other byte of launch metadata must agree with Mojang
    // and Fabric's freshly verified version manifests.
    candidate.java = None;
    match (
        serde_json::to_value(&candidate),
        serde_json::to_value(official),
    ) {
        (Ok(local), Ok(trusted)) => local == trusted,
        _ => false,
    }
}
fn validate_settings(s: &Settings) -> Res<()> {
    let p = root(s);
    validate_directory_tree_path(&p)?;
    if !p.is_absolute()
        || p.parent().is_none()
        || p.symlink_metadata()
            .is_ok_and(|m| m.file_type().is_symlink())
        || p.exists() && !p.is_dir()
    {
        return Err("Invalid installation directory".into());
    }
    if !(1024..=65536).contains(&s.memory_mb)
        || !(320..=7680).contains(&s.width)
        || !(240..=4320).contains(&s.height)
    {
        return Err("Invalid game settings".into());
    }
    if let Some(j) = &s.java_path {
        if !j.is_empty() && (!Path::new(j).is_absolute() || !Path::new(j).is_file()) {
            return Err("Invalid Java executable".into());
        }
    }
    if s.jvm_args.len() > 8
        || !s
            .jvm_args
            .iter()
            .all(|arg| safe_jvm_option(arg, s.memory_mb))
    {
        return Err("Unsupported Java option. Use only the documented performance flags".into());
    }
    validate_game_args(&s.game_args)?;
    launch_prefix::parse(&s.launch_prefix)?;
    Ok(())
}
// Steam-like launch options are passed as separate process arguments, never
// through a shell. Do not let them override player identity, game paths or
// authentication placeholders controlled by the launcher.
fn validate_game_args(args: &[String]) -> Res<()> {
    if args.is_empty() {
        return Ok(());
    }
    if args.len() != 2 {
        return Err("Specify one supported launch option and its value".into());
    }
    let option = args[0].as_str();
    let value = args[1].as_str();
    let valid = match option {
        "--quickPlayMultiplayer" => {
            !value.is_empty()
                && value.len() <= 253
                && value
                    .bytes()
                    .all(|b| b.is_ascii_alphanumeric() || b".-_:".contains(&b))
                && !value.starts_with('-')
                && !value.contains("..")
        }
        "--quickPlaySingleplayer" => {
            !value.is_empty()
                && value.len() <= 64
                && value
                    .bytes()
                    .all(|b| b.is_ascii_alphanumeric() || b"_-".contains(&b))
        }
        "--quickPlayRealms" => {
            value.len() <= 20 && !value.is_empty() && value.bytes().all(|b| b.is_ascii_digit())
        }
        _ => false,
    };
    if !valid {
        return Err("Unsupported game launch option; use --quickPlayMultiplayer, --quickPlaySingleplayer or --quickPlayRealms with one value".into());
    }
    Ok(())
}

// Game identity is established by Ely.by only. No anonymous fallback may
// reach Minecraft, including when the secret store or network is unavailable.
fn game_identity(session: &auth::GameSession) -> BTreeMap<&'static str, String> {
    BTreeMap::from([
        ("auth_player_name", session.name.clone()),
        ("auth_uuid", session.uuid.clone()),
        ("auth_access_token", session.access_token.clone()),
        ("user_type", "mojang".into()),
    ])
}
fn is_account_launch_error(message: &str) -> bool {
    matches!(
        message,
        "UNAUTHENTICATED"
            | "SESSION_EXPIRED"
            | "ONBOARDING_REQUIRED"
            | "NETWORK_ERROR"
            | "RATE_LIMITED"
            | "AUTH_SERVICE_UNAVAILABLE"
            | "INVALID_AUTH_RESPONSE"
            | "NO_GAME_PROFILE"
            | "PROFILE_MISMATCH"
            | "OAUTH_SESSION_REJECTED"
            | "OAUTH_REJECTED"
            | "KEYRING_ERROR"
            | "CREDENTIALS_CORRUPT"
            | "ONBOARDING_IO_ERROR"
            | "ONBOARDING_CORRUPT"
    )
}
fn safe_jvm_option(arg: &str, memory_mb: u32) -> bool {
    if matches!(arg, "-XX:+UseG1GC" | "-XX:+UseStringDeduplication") {
        return true;
    }
    if let Some(value) = arg.strip_prefix("-Xms").and_then(|v| v.strip_suffix('M')) {
        return value
            .parse::<u32>()
            .is_ok_and(|n| (256..=memory_mb).contains(&n));
    }
    for (prefix, min, max) in [
        ("-XX:MaxGCPauseMillis=", 10, 500),
        ("-XX:ParallelGCThreads=", 1, 64),
        ("-XX:ConcGCThreads=", 1, 64),
    ] {
        if let Some(value) = arg.strip_prefix(prefix) {
            return value.parse::<u32>().is_ok_and(|n| (min..=max).contains(&n));
        }
    }
    false
}
fn java_argument_file_line(argument: &str) -> Res<String> {
    if argument.chars().any(|c| c.is_control()) {
        return Err("Java arguments may not contain control characters".into());
    }
    // Java 25 argument files accept quoted, escaped arguments. This avoids
    // overflowing Windows CreateProcessW when the official classpath spans
    // many nested Minecraft libraries.
    Ok(format!(
        "\"{}\"\n",
        argument.replace('\\', "\\\\").replace('"', "\\\"")
    ))
}

async fn capture_game_stream<R: AsyncRead + Unpin>(
    mut stream: R,
    output: Arc<tokio::sync::Mutex<tokio::fs::File>>,
    label: &'static str,
    protected_token: Arc<str>,
) -> Res<()> {
    // Keep memory bounded even if a mod emits a never-ending line.
    const LINE_LIMIT: usize = 16_384;
    let mut chunk = [0u8; 4096];
    let mut line = Vec::new();
    let mut oversized = false;
    loop {
        let count = stream.read(&mut chunk).await.map_err(|e| e.to_string())?;
        if count == 0 {
            break;
        }
        for byte in &chunk[..count] {
            if *byte == b'\n' {
                let safe = if oversized {
                    "[oversized game log line discarded]".into()
                } else {
                    String::from_utf8_lossy(&line).into_owned()
                };
                append_captured_line(&output, label, &safe, &protected_token).await?;
                line.clear();
                oversized = false;
            } else if !oversized {
                if line.len() < LINE_LIMIT {
                    line.push(*byte);
                } else {
                    oversized = true;
                    line.clear();
                }
            }
        }
    }
    if oversized || !line.is_empty() {
        let safe = if oversized {
            "[oversized game log line discarded]".into()
        } else {
            String::from_utf8_lossy(&line).into_owned()
        };
        append_captured_line(&output, label, &safe, &protected_token).await?;
    }
    Ok(())
}

async fn append_captured_line(
    output: &Arc<tokio::sync::Mutex<tokio::fs::File>>,
    stream: &str,
    text: &str,
    token: &str,
) -> Res<()> {
    let timestamp = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map_err(|_| "System clock is before Unix epoch")?
        .as_millis();
    let safe = redact_token(text.to_owned(), token);
    let mut file = output.lock().await;
    // A single write under the lock keeps stdout and stderr records intact;
    // timestamps are captured on receipt, even for ordinary non-Log4j lines.
    file.write_all(format!("{stream}[at={timestamp}] {safe}\n").as_bytes())
        .await
        .map_err(|e| e.to_string())?;
    file.flush().await.map_err(|e| e.to_string())
}
fn redact_token(line: String, token: &str) -> String {
    engine::redact_game_output(&line, token)
}

// HotSpot writes -XX:ErrorFile itself on SIGSEGV, before the launcher can
// redact its stdout/stderr. The fatal report includes the *complete game
// command line*, including Minecraft's Ely.by --accessToken argument. Confine
// it to a private directory and replace every occurrence of that exact token
// immediately after the Java process exits. Keep the native stack trace.
fn private_jvm_reports(game: &Path) -> Res<PathBuf> {
    let directory = download::safe_join(game, "logs/private")?;
    std::fs::create_dir_all(&directory).map_err(|e| e.to_string())?;
    #[cfg(unix)]
    {
        use std::os::unix::fs::PermissionsExt;
        std::fs::set_permissions(&directory, std::fs::Permissions::from_mode(0o700))
            .map_err(|e| e.to_string())?;
    }
    Ok(directory)
}

fn redact_jvm_fatal_reports(directory: &Path, token: &str) -> Res<usize> {
    if token.is_empty() {
        return Ok(0);
    }
    let mut redacted_count = 0;
    for entry in std::fs::read_dir(directory).map_err(|e| e.to_string())? {
        let entry = entry.map_err(|e| e.to_string())?;
        let name = entry.file_name();
        let name = name.to_string_lossy();
        let Some(pid) = name
            .strip_prefix("hs_err_pid")
            .and_then(|suffix| suffix.strip_suffix(".log"))
        else {
            continue;
        };
        if pid.is_empty() || pid.len() > 15 || !pid.bytes().all(|byte| byte.is_ascii_digit()) {
            continue;
        }
        let path = entry.path();
        let metadata = std::fs::symlink_metadata(&path).map_err(|e| e.to_string())?;
        if !metadata.file_type().is_file() || unsafe_filesystem_link(&metadata) {
            return Err("Unsafe HotSpot crash report path".into());
        }
        if metadata.len() > 16 * 1024 * 1024 {
            return Err("HotSpot crash report exceeds safe size limit".into());
        }
        let original = std::fs::read(&path).map_err(|e| e.to_string())?;
        let needle = token.as_bytes();
        let mut result = Vec::with_capacity(original.len());
        let mut offset = 0;
        let mut changed = false;
        while let Some(found) = original[offset..]
            .windows(needle.len())
            .position(|bytes| bytes == needle)
        {
            let start = offset + found;
            result.extend_from_slice(&original[offset..start]);
            result.extend_from_slice(b"[ELY_TOKEN_REDACTED]");
            offset = start + needle.len();
            changed = true;
        }
        if !changed {
            continue;
        }
        result.extend_from_slice(&original[offset..]);
        let mut temporary =
            tempfile::NamedTempFile::new_in(directory).map_err(|e| e.to_string())?;
        std::io::Write::write_all(&mut temporary, &result).map_err(|e| e.to_string())?;
        temporary.as_file().sync_all().map_err(|e| e.to_string())?;
        temporary.persist(path).map_err(|e| e.to_string())?;
        redacted_count += 1;
    }
    Ok(redacted_count)
}

fn prepare_game_log(game: &Path) -> Res<std::fs::File> {
    let path = download::safe_join(game, "logs/luminants-launcher.log")?;
    let parent = path.parent().ok_or("Missing logs directory")?;
    std::fs::create_dir_all(parent).map_err(|e| e.to_string())?;
    match std::fs::symlink_metadata(&path) {
        Ok(metadata) if !metadata.file_type().is_file() || unsafe_filesystem_link(&metadata) => {
            return Err("Unsafe game log file".into())
        }
        Ok(_) => {}
        Err(e) if e.kind() == std::io::ErrorKind::NotFound => {}
        Err(e) => return Err(e.to_string()),
    }
    // Diagnostics always contains only the newest game session.
    // Never append the next session to an old log or rotate it into the UI.
    let older = download::safe_join(game, "logs/luminants-launcher.previous.log")?;
    match older.symlink_metadata() {
        Ok(metadata) if !metadata.file_type().is_file() || unsafe_filesystem_link(&metadata) => {
            return Err("Unsafe old game log".into());
        }
        Ok(_) => std::fs::remove_file(older).map_err(|e| e.to_string())?,
        Err(e) if e.kind() == std::io::ErrorKind::NotFound => {}
        Err(e) => return Err(e.to_string()),
    }
    std::fs::OpenOptions::new()
        .create(true)
        .write(true)
        .truncate(true)
        .open(path)
        .map_err(|e| e.to_string())
}

const RECENT_GAME_LOG_LIMIT: u64 = 512 * 1024;

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct RecentGameLog {
    text: String,
    truncated: bool,
}

fn read_recent_game_log(game: &Path) -> Res<RecentGameLog> {
    let path = download::safe_join(game, "logs/luminants-launcher.log")?;
    let metadata = match path.symlink_metadata() {
        Ok(metadata) if metadata.file_type().is_file() && !unsafe_filesystem_link(&metadata) => {
            metadata
        }
        Ok(_) => return Err("Unsafe game log file".into()),
        Err(e) if e.kind() == std::io::ErrorKind::NotFound => {
            return Ok(RecentGameLog {
                text: String::new(),
                truncated: false,
            });
        }
        Err(e) => return Err(e.to_string()),
    };
    let mut file = std::fs::File::open(&path).map_err(|e| e.to_string())?;
    let start = metadata.len().saturating_sub(RECENT_GAME_LOG_LIMIT);
    file.seek(SeekFrom::Start(start))
        .map_err(|e| e.to_string())?;
    let mut bytes = Vec::new();
    file.take(RECENT_GAME_LOG_LIMIT)
        .read_to_end(&mut bytes)
        .map_err(|e| e.to_string())?;
    if start > 0 {
        if let Some(index) = bytes.iter().position(|byte| *byte == b'\n') {
            bytes.drain(..=index);
        }
    }
    Ok(RecentGameLog {
        text: String::from_utf8_lossy(&bytes).into_owned(),
        truncated: start > 0,
    })
}

#[tauri::command]
async fn get_recent_game_log(c: State<'_, Shared>) -> Res<RecentGameLog> {
    let game = root(&snapshot(&c).settings);
    tokio::task::spawn_blocking(move || read_recent_game_log(&game))
        .await
        .map_err(|e| e.to_string())?
}

// READY must mean that both the official game artifacts and the pinned Ely.by
// agent are already present and valid. Never do a network fetch in this check.
async fn verified_installation(root: &Path, plan: &engine::Plan) -> bool {
    engine::verify(root, plan).await.is_ok() && ely_agent::verified_agent_path(root).is_ok()
}
async fn initialize(app: &AppHandle, c: &Core) -> Res<()> {
    let m = manifest::bundled_manifest()?;
    let r = root(&snapshot(c).settings);
    // Never trust a local plan as the source of launch commands; resolve authoritative metadata again before launch.
    let saved: Option<engine::Plan> = read_json(&download::safe_join(&r, "installation.json")?);
    let had_installation = saved.is_some();
    let candidate = saved.filter(|p| plan_matches_manifest(p, &m));
    let checkpoint = read_checkpoint(&r, &m);
    let official = if candidate.is_some() || checkpoint.is_some() {
        Some(engine::resolve(&c.client, &m).await?)
    } else {
        None
    };
    let plan = if let (Some(candidate), Some(official)) = (&candidate, &official) {
        if plan_matches_authoritative_metadata(candidate, official) {
            Some(candidate.clone())
        } else {
            None
        }
    } else {
        None
    };
    // A locally cached plan is only a hint. READY requires every required
    // file (including authlib-injector) to pass its checksum and the unknown-mod
    // quarantine to succeed. Legacy installs missing the agent get repaired.
    let ready = match &plan {
        Some(p) => verified_installation(&r, p).await,
        None => false,
    };
    let (resume_plan, paused) = if ready {
        (None, None)
    } else if let (Some(official), Some(checkpoint)) = (official, checkpoint) {
        if engine::has_resumable_data(&r, &official, checkpoint.runtime.as_ref()).await {
            (Some(official), Some(checkpoint))
        } else {
            (None, None)
        }
    } else {
        (None, None)
    };
    if paused.is_none() {
        clear_checkpoint(&r)?;
    }
    {
        let mut i = lock(c);
        i.state.installed_mods = m
            .mods
            .iter()
            .map(|x| InstalledMod {
                id: x.id.clone(),
                version: x.version.clone(),
                installed: ready,
            })
            .collect();
        i.manifest = Some(m);
        i.plan = plan;
        i.resume_plan = resume_plan;
        i.checkpoint = paused.clone();
        i.state.status = if ready {
            "READY"
        } else if paused.is_some() {
            "PAUSED"
        } else if had_installation {
            "REPAIR_REQUIRED"
        } else {
            "NOT_INSTALLED"
        }
        .into();
        i.state.progress = paused
            .as_ref()
            .and_then(|p| p.progress.clone())
            .map(|mut p| {
                p.speed_bytes_per_second = 0;
                p.eta_seconds = None;
                p
            });
        i.state.paused_operation = paused.map(|p| p.operation);
        i.state.error = None;
    }
    publish(app, c);
    Ok(())
}
fn startup_operation(status: &str) -> Option<&'static str> {
    match status {
        "NOT_INSTALLED" => Some("INSTALLING"),
        "REPAIR_REQUIRED" => Some("REPAIRING"),
        _ => None,
    }
}
#[tauri::command]
async fn initialize_launcher(app: AppHandle, c: State<'_, Shared>) -> Res<LauncherState> {
    // The game build is packaged with this launcher; a new app release
    // carries any changes to Minecraft, Fabric or mod artifact pins.
    if c.busy.swap(true, Ordering::SeqCst) {
        return Ok(snapshot(&c));
    }
    update(&app, &c, "CHECKING", None);
    let result = initialize(&app, &c).await;
    c.busy.store(false, Ordering::SeqCst);
    if let Err(e) = result {
        // Fail closed: a failed refresh must never leave the previous manifest
        // usable through direct IPC commands while the UI displays an error.
        let mut i = lock(&c);
        i.manifest = None;
        i.plan = None;
        for installed in &mut i.state.installed_mods {
            installed.installed = false;
        }
        drop(i);
        update(&app, &c, "MANIFEST_ERROR", Some(e));
    } else {
        // Managed installation and repair run before account checks. Initial
        // game setup is independent of Ely.by availability and login state.
        let operation = startup_operation(&snapshot(&c).status);
        if let Some(operation) = operation {
            if let Err(error) = start_operation(app.clone(), c.inner().clone(), operation) {
                update(&app, &c, "ERROR", Some(error));
            }
        }
    }
    Ok(snapshot(&c))
}
fn require_bundled_manifest(expected: &Manifest) -> Res<()> {
    let bundled = manifest::bundled_manifest()?;
    if serde_json::to_value(&bundled).map_err(|e| e.to_string())?
        != serde_json::to_value(expected).map_err(|e| e.to_string())?
    {
        return Err("Bundled game configuration changed; restart the launcher".into());
    }
    Ok(())
}
#[tauri::command]
fn get_launcher_state(app: AppHandle, c: State<'_, Shared>) -> LauncherState {
    if reconcile_paused_checkpoint(&c) {
        publish(&app, &c);
    }
    snapshot(&c)
}
#[tauri::command]
async fn get_account_state(c: State<'_, Shared>) -> Res<auth::AccountView> {
    c.auth.account_state().await
}
#[tauri::command]
async fn oauth_start(app: AppHandle, c: State<'_, Shared>) -> Res<auth::AccountView> {
    c.auth.oauth_start(&app).await
}
#[tauri::command]
fn oauth_cancel(c: State<'_, Shared>) -> Res<()> {
    c.auth.oauth_cancel()
}
#[tauri::command]
fn oauth_reopen(app: AppHandle, c: State<'_, Shared>) -> Res<()> {
    c.auth.oauth_reopen(&app)
}
#[tauri::command]
async fn login_ely(
    c: State<'_, Shared>,
    username: String,
    password: String,
    totp: Option<String>,
) -> Res<auth::AccountView> {
    c.auth.login(&username, &password, totp.as_deref()).await
}
#[tauri::command]
async fn complete_onboarding(
    c: State<'_, Shared>,
    country_code: String,
    accepted_rules_version: String,
    accepted_privacy_version: String,
) -> Res<auth::AccountView> {
    c.auth
        .complete_onboarding(
            &country_code,
            &accepted_rules_version,
            &accepted_privacy_version,
        )
        .await
}
#[tauri::command]
async fn update_country(c: State<'_, Shared>, country_code: String) -> Res<auth::AccountView> {
    c.auth.update_country(&country_code).await
}
#[tauri::command]
async fn logout_ely(c: State<'_, Shared>) -> Res<auth::AccountView> {
    if lock(&c).state.status == "RUNNING" {
        return Err("Stop Minecraft before signing out".into());
    }
    c.auth.logout().await
}
// Cheap on-demand check for deletion while the app remains open. A resumed
// install always resolves and verifies fresh authoritative metadata as well.
fn reconcile_paused_checkpoint(c: &Core) -> bool {
    if snapshot(c).status != "PAUSED" || c.busy.swap(true, Ordering::SeqCst) {
        return false;
    }
    let (directory, has_data) = {
        let inner = lock(c);
        let path = root(&inner.state.settings);
        let valid = match (&inner.resume_plan, &inner.checkpoint, &inner.manifest) {
            (Some(plan), Some(checkpoint), Some(manifest)) => {
                manifest_hash(manifest).ok().as_deref() == Some(&checkpoint.manifest_hash)
                    && engine::has_resumable_data_fast(&path, plan, checkpoint.runtime.as_ref())
            }
            _ => false,
        };
        (path, valid)
    };
    let mut changed = false;
    if !has_data {
        let _ = clear_checkpoint(&directory);
        let mut inner = lock(c);
        if inner.state.status == "PAUSED" {
            inner.state.status = "NOT_INSTALLED".into();
            inner.state.progress = None;
            inner.state.paused_operation = None;
            inner.resume_plan = None;
            inner.checkpoint = None;
            for installed in &mut inner.state.installed_mods {
                installed.installed = false;
            }
            changed = true;
        }
    }
    c.busy.store(false, Ordering::SeqCst);
    changed
}
#[tauri::command]
fn get_settings(c: State<'_, Shared>) -> Settings {
    snapshot(&c).settings
}
#[tauri::command]
async fn save_settings(
    app: AppHandle,
    c: State<'_, Shared>,
    mut settings: Settings,
) -> Res<Settings> {
    if c.busy.swap(true, Ordering::SeqCst) {
        return Err("Launcher is busy".into());
    }
    let previous_status = snapshot(&c).status;
    c.cancel.store(false, Ordering::SeqCst);
    let result: Res<Settings> = async {
        if settings.java_path.as_deref() == Some("") {
            settings.java_path = None;
        }
        validate_settings(&settings)?;
        let (old, plan) = {
            let inner = lock(&c);
            let known = inner.manifest.as_ref().and_then(|manifest| {
                inner
                    .plan
                    .as_ref()
                    .filter(|p| plan_matches_manifest(p, manifest))
                    .cloned()
            });
            (inner.state.settings.clone(), known)
        };
        let different = root(&old) != root(&settings);
        let recognized = different && plan.is_some() && root(&old).is_dir();
        if recognized {
            update(&app, &c, "MIGRATING", None);
            let start = Instant::now();
            let from = root(&old);
            let to = root(&settings);
            let shared = c.inner().clone();
            let emitter = app.clone();
            tokio::task::spawn_blocking(move || {
                migrate_verified_tree(&from, &to, &shared.cancel, |bytes| {
                    progress(
                        &emitter,
                        &shared,
                        "Moving game files",
                        0,
                        0,
                        bytes,
                        0,
                        0,
                        start,
                    )
                })
            })
            .await
            .map_err(|_| "Game migration worker failed".to_owned())??;
        }
        if c.cancel.load(Ordering::SeqCst) {
            return Err("Cancelled".into());
        }
        let ready = if recognized {
            verified_installation(&root(&settings), plan.as_ref().ok_or("Missing plan")?).await
        } else {
            false
        };
        if recognized && !ready {
            return Err(
                "Copied installation failed integrity verification; original directory remains selected"
                    .into(),
            );
        }
        save_json(&c.config, &settings)?;
        {
            let mut inner = lock(&c);
            if different {
                inner.plan = if recognized { plan } else { None };
                inner.state.status = if ready { "READY" } else { "NOT_INSTALLED" }.into();
                for m in &mut inner.state.installed_mods {
                    m.installed = ready;
                }
            }
            inner.state.settings = settings.clone();
            inner.state.progress = None;
        }
        publish(&app, &c);
        Ok(settings)
    }
    .await;
    c.busy.store(false, Ordering::SeqCst);
    if result.is_err() {
        update(&app, &c, &previous_status, None);
    }
    result
}
#[tauri::command]
async fn choose_installation_dir(app: AppHandle) -> Res<Option<String>> {
    let (tx, rx) = tokio::sync::oneshot::channel();
    app.dialog().file().pick_folder(move |p| {
        let _ = tx.send(p.map(|x| x.to_string()));
    });
    rx.await.map_err(|_| "Directory picker closed".into())
}
// The Tauri progress adapter takes independent counters rather than an opaque
// structure so callers cannot accidentally mix stage/file/byte units.
#[allow(clippy::too_many_arguments)]
fn progress(
    app: &AppHandle,
    c: &Core,
    stage: &str,
    done: usize,
    files: usize,
    bytes: u64,
    total: u64,
    network_bytes: u64,
    start: Instant,
) {
    let _ = start;
    let speed = c
        .transfer_meter
        .lock()
        .unwrap_or_else(|e| e.into_inner())
        .bytes_per_second(stage, network_bytes);
    let p = Progress {
        stage: stage.into(),
        message: stage.into(),
        percent: (total > 0).then(|| (100.0 * bytes as f64 / total as f64).min(100.0)),
        downloaded_bytes: bytes,
        network_bytes,
        total_bytes: total,
        completed_files: done,
        total_files: files,
        // Processed bytes include verified cache hits, but the displayed rate
        // only counts bytes actually received in HTTP response bodies.
        speed_bytes_per_second: speed,
        eta_seconds: (speed > 0 && total > bytes).then(|| (total - bytes).div_ceil(speed)),
    };
    {
        let mut inner = lock(c);
        inner.state.progress = Some(p.clone());
        if let Some(checkpoint) = &mut inner.checkpoint {
            checkpoint.progress = Some(p.clone());
        }
    }
    let _ = persist_checkpoint(c, false);
    let _ = app.emit("download-progress", p);
}
async fn installation(app: &AppHandle, c: &Core) -> Res<()> {
    let (m, s) = {
        let i = lock(c);
        (
            i.manifest.clone().ok_or("Manifest not initialized")?,
            i.state.settings.clone(),
        )
    };
    require_bundled_manifest(&m)?;
    validate_settings(&s)?;
    let r = root(&s);
    std::fs::create_dir_all(&r).map_err(|e| e.to_string())?;
    let start = Instant::now();
    progress(app, c, "Resolving metadata", 0, 0, 0, 0, 0, start);
    let mut plan = download::cancellable(&c.cancel, engine::resolve(&c.client, &m)).await??;
    lock(c).resume_plan = Some(plan.clone());
    let java = engine::ensure_java(
        &c.client,
        &r,
        s.java_path.as_deref(),
        &c.cancel,
        |stage, n, total, network| {
            progress(
                app,
                c,
                stage,
                usize::from(total > 0 && n == total),
                usize::from(total > 0),
                n,
                total,
                network,
                start,
            )
        },
        |runtime| {
            if let Some(checkpoint) = &mut lock(c).checkpoint {
                checkpoint.runtime = Some(runtime.clone());
            }
            persist_checkpoint(c, true)
        },
    )
    .await?;
    plan.java = Some(java);
    let files = plan.artifacts.len();
    let debug = false;
    engine::install(
        &c.client,
        &r,
        &plan,
        debug,
        &c.cancel,
        |i, n, total, network| {
            progress(
                app,
                c,
                "Minecraft / Fabric",
                i,
                files,
                n,
                total,
                network,
                start,
            )
        },
    )
    .await?;
    // The agent belongs to the installation, not the first authenticated
    // launch. Download and SHA-256-verify it even if the user is signed out.
    progress(app, c, "Authlib-injector", 0, 1, 0, 0, 0, start);
    download::cancellable(&c.cancel, ely_agent::ensure_agent(&c.client, &r)).await??;
    progress(app, c, "Authlib-injector", 1, 1, 0, 0, 0, start);
    save_json(&download::safe_join(&r, "installation.json")?, &plan)?;
    {
        let mut i = lock(c);
        i.plan = Some(plan);
        for m in &mut i.state.installed_mods {
            m.installed = true
        }
    }
    Ok(())
}
fn transient_install_error(message: &str) -> bool {
    let lower = message.to_ascii_lowercase();
    if let Some(status) = lower.strip_prefix("http status ") {
        if let Ok(code) = status.trim().parse::<u16>() {
            return code >= 500 || matches!(code, 408 | 429);
        }
    }
    [
        "timed out",
        "timeout",
        "connection reset",
        "connection refused",
        "connection closed",
        "connection aborted",
        "failed to connect",
        "network is unreachable",
        "no route to host",
        "temporary failure in name resolution",
        "broken pipe",
        "error sending request",
        "error decoding response body",
        "incomplete message",
        "dns error",
        "unexpected eof",
    ]
    .iter()
    .any(|text| lower.contains(text))
}
fn start_operation(app: AppHandle, c: Shared, status: &str) -> Res<LauncherState> {
    if c.busy.swap(true, Ordering::SeqCst) {
        return Err("Launcher is busy".into());
    }
    let checkpoint = (|| -> Res<InstallCheckpoint> {
        let inner = lock(&c);
        let m = inner.manifest.as_ref().ok_or("Manifest not initialized")?;
        validate_settings(&inner.state.settings)?;
        let digest = manifest_hash(m)?;
        let runtime = inner
            .checkpoint
            .as_ref()
            .filter(|p| p.manifest_hash == digest)
            .and_then(|p| p.runtime.clone());
        Ok(InstallCheckpoint {
            manifest_hash: digest,
            operation: status.into(),
            runtime,
            // A resumed job first revalidates metadata and on-disk artifacts.
            // The previous run's percentage is not proof of current progress.
            progress: None,
        })
    })();
    let checkpoint = match checkpoint {
        Ok(checkpoint) => checkpoint,
        Err(error) => {
            c.busy.store(false, Ordering::SeqCst);
            return Err(error);
        }
    };
    let directory = root(&snapshot(&c).settings);
    if let Err(error) = write_checkpoint(&directory, &checkpoint) {
        c.busy.store(false, Ordering::SeqCst);
        return Err(error);
    }
    c.cancel.store(false, Ordering::SeqCst);
    {
        let mut inner = lock(&c);
        inner.checkpoint = Some(checkpoint);
        inner.resume_plan = None;
        inner.state.status = status.into();
        inner.state.error = None;
        inner.state.progress = None;
        inner.state.paused_operation = Some(status.into());
    }
    publish(&app, &c);
    let state = snapshot(&c);
    tauri::async_runtime::spawn(async move {
        let result = installation(&app, &c).await;
        let (settings, previous_plan, resume_plan, checkpoint) = {
            let inner = lock(&c);
            (
                inner.state.settings.clone(),
                inner.plan.clone(),
                inner.resume_plan.clone(),
                inner.checkpoint.clone(),
            )
        };
        // The worker has exited: there are no outstanding staged transfers
        // or rollback tasks when we confirm PAUSED. Restore a prior complete
        // installation's READY state if the requested pause came too early.
        let still_ready = if result.is_err() {
            match previous_plan {
                Some(plan) => verified_installation(&root(&settings), &plan).await,
                None => false,
            }
        } else {
            true
        };
        let canceled =
            result.as_ref().is_err_and(|e| e == "Cancelled") && c.cancel.load(Ordering::SeqCst);
        let network_interrupted = result.as_ref().is_err_and(|e| transient_install_error(e));
        let resumable = if canceled || network_interrupted {
            match (&resume_plan, &checkpoint) {
                (Some(plan), Some(cp)) => {
                    engine::has_resumable_data(&root(&settings), plan, cp.runtime.as_ref()).await
                }
                _ => false,
            }
        } else {
            false
        };
        if resumable {
            let _ = persist_checkpoint(&c, true);
        } else {
            let _ = clear_checkpoint(&root(&settings));
        }
        {
            let mut inner = lock(&c);
            for m in &mut inner.state.installed_mods {
                m.installed = still_ready;
            }
            match result {
                Ok(()) => {
                    inner.state.status = "READY".into();
                    inner.state.error = None;
                }
                Err(error) if resumable => {
                    inner.state.status = "PAUSED".into();
                    inner.state.error = network_interrupted.then_some(error);
                }
                Err(_) if canceled => {
                    inner.state.status = if still_ready {
                        "READY"
                    } else {
                        "NOT_INSTALLED"
                    }
                    .into();
                    inner.state.error = None;
                }
                Err(error) => {
                    inner.state.status = if still_ready { "READY" } else { "ERROR" }.into();
                    inner.state.error = Some(error);
                }
            }
            if resumable {
                inner.state.paused_operation = checkpoint.map(|cp| cp.operation);
            } else {
                inner.state.paused_operation = None;
                inner.state.progress = None;
                inner.checkpoint = None;
                inner.resume_plan = None;
            }
            c.busy.store(false, Ordering::SeqCst);
        }
        publish(&app, &c);
    });
    Ok(state)
}
#[tauri::command]
fn start_installation(app: AppHandle, c: State<'_, Shared>) -> Res<LauncherState> {
    start_operation(app, c.inner().clone(), "INSTALLING")
}
#[tauri::command]
fn repair_installation(app: AppHandle, c: State<'_, Shared>) -> Res<LauncherState> {
    start_operation(app, c.inner().clone(), "REPAIRING")
}
#[tauri::command]
fn pause_download(app: AppHandle, c: State<'_, Shared>) -> LauncherState {
    request_pause(&app, &c)
}
fn mark_pausing(state: &mut LauncherState, cancel: &AtomicBool, busy: bool) -> bool {
    if !busy || !matches!(state.status.as_str(), "INSTALLING" | "REPAIRING") {
        return false;
    }
    cancel.store(true, Ordering::SeqCst);
    state.status = "PAUSING".into();
    if let Some(progress) = &mut state.progress {
        progress.speed_bytes_per_second = 0;
        progress.eta_seconds = None;
    }
    true
}
fn request_pause(app: &AppHandle, c: &Core) -> LauncherState {
    let mut inner = lock(c);
    let active = mark_pausing(&mut inner.state, &c.cancel, c.busy.load(Ordering::SeqCst));
    let state = inner.state.clone();
    drop(inner);
    if active {
        publish(app, c);
    }
    state
}
#[tauri::command]
fn cancel_download(app: AppHandle, c: State<'_, Shared>) -> LauncherState {
    let state = request_pause(&app, &c);
    // Keep the legacy cancellation behavior for migration, which has no
    // resumable download state and uses this same cancellation token.
    if c.busy.load(Ordering::SeqCst) && state.status == "MIGRATING" {
        c.cancel.store(true, Ordering::SeqCst);
    }
    state
}
async fn wait_for_game_exit(
    child: &mut tokio::process::Child,
    stop_rx: &mut tokio::sync::oneshot::Receiver<()>,
) -> (std::io::Result<std::process::ExitStatus>, bool) {
    #[cfg(unix)]
    let group = child.id();
    let outcome = tokio::select! {
        result = child.wait() => (result, false),
        requested = stop_rx => {
            if requested.is_ok() {
                // SIGTERM lets Java execute shutdown hooks and save worlds.
                // Escalate only after the process has had time to exit.
                #[cfg(unix)]
                if let Some(pid) = child.id() {
                    unsafe { libc::kill(-(pid as i32), libc::SIGTERM); }
                }
                #[cfg(not(unix))]
                let _ = child.start_kill();
                match tokio::time::timeout(Duration::from_secs(15), child.wait()).await {
                    Ok(result) => (result, true),
                    Err(_) => {
                        #[cfg(unix)]
                        if let Some(pid) = child.id() {
                            unsafe { libc::kill(-(pid as i32), libc::SIGKILL); }
                        }
                        let _ = child.start_kill();
                        (child.wait().await, true)
                    }
                }
            } else {
                (child.wait().await, false)
            }
        }
    };
    #[cfg(unix)]
    if outcome.1 {
        // A wrapper can exit before its Java grandchild finishes saving a
        // world. Give the whole group a bounded grace period after SIGTERM.
        if let Some(group) = group {
            let end = Instant::now() + Duration::from_secs(10);
            while Instant::now() < end {
                let alive = unsafe { libc::kill(-(group as i32), 0) } == 0;
                if !alive && std::io::Error::last_os_error().raw_os_error() == Some(libc::ESRCH) {
                    break;
                }
                tokio::time::sleep(Duration::from_millis(50)).await;
            }
        }
    }
    outcome
}

async fn launch(app: &AppHandle, c: &Core) -> Res<()> {
    let (m, s) = {
        let i = lock(c);
        (
            i.manifest.clone().ok_or("Manifest not initialized")?,
            i.state.settings.clone(),
        )
    };
    // Check managed game files before consulting Ely.by.
    require_bundled_manifest(&m)?;
    let r = root(&s);
    let plan = engine::resolve(&c.client, &m).await?;
    engine::verify(&r, &plan).await?;
    // Offline only: if it disappeared while the launcher was open, request
    // repair instead of silently downloading during Play.
    let agent = ely_agent::verified_agent_path(&r)?;
    let session = c.auth.game_session().await?;
    let exe = if cfg!(windows) { "java.exe" } else { "java" };
    let managed = download::safe_join(&r, &format!("runtime/java25/bin/{exe}"))?;
    let java = match s.java_path.clone() {
        Some(custom) => custom,
        None if managed.is_file()
            && engine::check_java(&managed.to_string_lossy()).await.is_ok() =>
        {
            managed.to_string_lossy().into_owned()
        }
        None => "java".into(),
    };
    engine::check_java(&java).await?;
    let cp: Vec<_> = plan
        .classpath
        .iter()
        .map(|p| download::safe_join(&r, p))
        .collect::<Res<Vec<_>>>()?;
    let cp = std::env::join_paths(cp)
        .map_err(|e| e.to_string())?
        .to_string_lossy()
        .into_owned();
    let native_root = download::safe_join(&r, "natives")?;
    std::fs::create_dir_all(&native_root).map_err(|e| e.to_string())?;
    let native_temp = tempfile::tempdir_in(&native_root).map_err(|e| e.to_string())?;
    let natives = native_temp.path().to_path_buf();
    engine::extract_natives(&r, &plan, &natives)?;
    let mut vars = BTreeMap::from([
        (
            "version_name",
            format!(
                "fabric-loader-{}-{}",
                m.minecraft.loader_version, m.minecraft.version
            ),
        ),
        ("game_directory", r.to_string_lossy().into_owned()),
        (
            "assets_root",
            r.join("assets").to_string_lossy().into_owned(),
        ),
        ("assets_index_name", plan.asset_index.clone()),
        ("clientid", "00000000-0000-0000-0000-000000000000".into()),
        ("auth_xuid", "".into()),
        ("version_type", "release".into()),
        ("natives_directory", natives.to_string_lossy().into_owned()),
        ("launcher_name", "Luminants".into()),
        ("launcher_version", env!("CARGO_PKG_VERSION").into()),
        ("classpath", cp),
        ("resolution_width", s.width.to_string()),
        ("resolution_height", s.height.to_string()),
    ]);
    vars.extend(game_identity(&session));
    let log = prepare_game_log(&r)?;
    let fatal_reports = private_jvm_reports(&r)?;
    let log = Arc::new(tokio::sync::Mutex::new(tokio::fs::File::from_std(log)));
    let prefix = launch_prefix::parse(&s.launch_prefix)?;
    let executable = prefix
        .wrapper
        .first()
        .cloned()
        .unwrap_or_else(|| java.clone());
    let mut command = launch_prefix::command(&java, &prefix);
    let mut jvm_args = vec![
        format!("-javaagent:{}=ely.by", agent.display()),
        format!("-Xmx{}M", s.memory_mb),
        format!(
            "-XX:ErrorFile={}",
            fatal_reports.join("hs_err_pid%p.log").display()
        ),
    ];
    if c.disable_luminants_mod {
        jvm_args.push("-Dluminants.mod.disabled=true".into());
    }
    // The native lobby can reopen this exact Launcher instance when its
    // Ely.by session expires; the browser never receives this executable path.
    if let Ok(exe) = std::env::current_exe() {
        jvm_args.push(format!("-Dluminants.launcher.path={}", exe.display()));
    }
    // An optional deployment URL is supplied by the Launcher operator, not
    // by React or the player game arguments. Remote API access requires TLS.
    if let Ok(raw_url) = std::env::var("LUMINANTS_BACKEND_URL") {
        if !raw_url.is_empty() {
            let backend =
                url::Url::parse(&raw_url).map_err(|e| format!("Invalid backend URL: {e}"))?;
            let host = backend.host_str().unwrap_or("");
            let local = matches!(host, "127.0.0.1" | "::1" | "localhost" | "[::1]");
            if !(backend.scheme() == "https" || (backend.scheme() == "http" && local))
                || !backend.username().is_empty()
                || backend.password().is_some()
                || backend.query().is_some()
                || backend.fragment().is_some()
                || backend.path() != "/"
                || raw_url.chars().any(char::is_control)
                || raw_url.len() > 2048
            {
                return Err(
                    "Luminants backend URL must be an HTTPS origin (HTTP only on localhost)".into(),
                );
            }
            jvm_args.push(format!("-Dluminants.backend.url={backend}"));
        }
    }
    jvm_args.extend(s.jvm_args.iter().cloned());
    jvm_args.extend(engine::substitute(&plan.jvm, &vars)?);
    let mut _jvm_argfile = None;
    if cfg!(windows) {
        use std::io::Write;
        let mut file = tempfile::NamedTempFile::new_in(&natives).map_err(|e| e.to_string())?;
        for argument in &jvm_args {
            file.write_all(java_argument_file_line(argument)?.as_bytes())
                .map_err(|e| e.to_string())?;
        }
        file.as_file().sync_all().map_err(|e| e.to_string())?;
        command.arg(format!("@{}", file.path().display()));
        _jvm_argfile = Some(file);
    } else {
        command.args(&jvm_args);
    }
    command
        .current_dir(&r)
        .arg(&plan.main_class)
        .args(engine::substitute(&plan.game, &vars)?)
        .arg("--width")
        .arg(s.width.to_string())
        .arg("--height")
        .arg(s.height.to_string())
        .args(&s.game_args);
    if s.fullscreen {
        command.arg("--fullscreen");
    }
    command.args(&prefix.game_args);
    command
        .kill_on_drop(true)
        .stdin(std::process::Stdio::null())
        .stdout(std::process::Stdio::piped())
        .stderr(std::process::Stdio::piped());
    // A wrapper such as prime-run may have child processes. Put the entire
    // launch into its own Unix process group so Close can stop the game too.
    #[cfg(unix)]
    {
        use std::os::unix::process::CommandExt;
        command.as_std_mut().process_group(0);
    }
    // User environment cannot inject a Java agent, options, or a foreign
    // classpath into the managed instance.
    for variable in [
        "JAVA_TOOL_OPTIONS",
        "_JAVA_OPTIONS",
        "JDK_JAVA_OPTIONS",
        "CLASSPATH",
    ] {
        command.env_remove(variable);
    }
    #[cfg(windows)]
    {
        use std::os::windows::process::CommandExt;
        command.as_std_mut().creation_flags(0x08000000);
    }
    if c.close_requested.load(Ordering::SeqCst) {
        return Err("Launcher is closing".into());
    }
    let mut child = command
        .spawn()
        .map_err(|e| format!("Could not start {executable}: {e}"))?;
    let guard = game_process::GameProcessGuard::attach(&mut child)
        .map_err(|e| format!("Could not supervise Minecraft process: {e}"))?;
    let stdout = child.stdout.take().ok_or("Could not capture game output")?;
    let stderr = child.stderr.take().ok_or("Could not capture game errors")?;
    *c.game_process.lock().unwrap_or_else(|e| e.into_inner()) = Some(guard);
    let protected_token: Arc<str> = Arc::from(session.access_token);
    let fatal_redaction_token = protected_token.clone();
    let out = tokio::spawn(capture_game_stream(
        stdout,
        log.clone(),
        "stdout: ",
        protected_token.clone(),
    ));
    let err = tokio::spawn(capture_game_stream(
        stderr,
        log.clone(),
        "stderr: ",
        protected_token,
    ));
    let (stop_tx, mut stop_rx) = tokio::sync::oneshot::channel();
    *c.game_stop.lock().unwrap_or_else(|e| e.into_inner()) = Some(stop_tx);
    update(app, c, "RUNNING", None);
    if c.close_requested.load(Ordering::SeqCst) {
        if let Some(stop) = c.game_stop.lock().unwrap_or_else(|e| e.into_inner()).take() {
            let _ = stop.send(());
        }
    }
    if s.close_on_launch
        && !c.close_prompt_pending.load(Ordering::SeqCst)
        && !c.native_close_dialog_open.load(Ordering::SeqCst)
    {
        if let Some(w) = app.get_webview_window("main") {
            let _ = w.hide();
        }
    }
    let (status, stopped) = wait_for_game_exit(&mut child, &mut stop_rx).await;
    *c.game_stop.lock().unwrap_or_else(|e| e.into_inner()) = None;
    // This guard owns the entire process group/job, not only the wrapper.
    // Drop it before awaiting stdout/stderr readers: a wrapper can exit while
    // one of its grandchildren still holds the redirected output pipes.
    c.game_process
        .lock()
        .unwrap_or_else(|e| e.into_inner())
        .take();
    let logs = out.await;
    let errors = err.await;
    let sync = log.lock().await.sync_all().await;
    // HotSpot's own report bypasses capture_game_stream. The VM is no longer
    // writing it at this point, so replacement is atomic and preserves the
    // useful stack while removing the credential.
    let fatal_redaction = tokio::task::spawn_blocking(move || {
        redact_jvm_fatal_reports(&fatal_reports, &fatal_redaction_token)
    })
    .await
    .map_err(|_| "HotSpot crash report redaction task failed")?;
    // Restore the window even when a process, logging task, or disk sync
    // fails. Do not let a diagnostics failure strand the UI hidden forever.
    if s.close_on_launch {
        if let Some(w) = app.get_webview_window("main") {
            let _ = w.show();
        }
    }
    let status = status.map_err(|_| "Minecraft process monitoring failed")?;
    logs.map_err(|_| "Minecraft stdout reader failed")??;
    errors.map_err(|_| "Minecraft stderr reader failed")??;
    sync.map_err(|e| e.to_string())?;
    fatal_redaction?;
    if !stopped && !status.success() {
        return Err(format!("Minecraft exited with status {status}"));
    }
    Ok(())
}
#[tauri::command]
fn launch_minecraft(app: AppHandle, c: State<'_, Shared>) -> Res<LauncherState> {
    if c.busy.swap(true, Ordering::SeqCst) {
        return Err("Launcher is busy".into());
    }
    if lock(&c).state.status != "READY" {
        c.busy.store(false, Ordering::SeqCst);
        return Err("Install and verify the game before launching".into());
    }
    let c = c.inner().clone();
    update(&app, &c, "LAUNCHING", None);
    let state = snapshot(&c);
    tauri::async_runtime::spawn(async move {
        match launch(&app, &c).await {
            Ok(()) => update(&app, &c, "READY", None),
            Err(e) if e == ely_agent::AGENT_REPAIR_REQUIRED => {
                update(&app, &c, "REPAIR_REQUIRED", Some(e))
            }
            Err(e) if is_account_launch_error(&e) => update(&app, &c, "READY", Some(e)),
            Err(e) => update(&app, &c, "ERROR", Some(e)),
        }
        c.busy.store(false, Ordering::SeqCst);
    });
    Ok(state)
}
#[tauri::command]
fn stop_minecraft(app: AppHandle, c: State<'_, Shared>) -> Res<LauncherState> {
    let mut signal = c.game_stop.lock().unwrap_or_else(|e| e.into_inner());
    if lock(&c).state.status != "RUNNING" {
        return Err("Minecraft is not running".into());
    }
    let sender = signal.take().ok_or("Minecraft is already stopping")?;
    // Keep the state transition serialized with the stop channel. The
    // background monitor must not publish READY before this update.
    update(&app, &c, "STOPPING", None);
    drop(signal);
    let _ = sender.send(());
    Ok(snapshot(&c))
}

fn game_needs_close_confirmation(status: &str) -> bool {
    matches!(status, "LAUNCHING" | "RUNNING" | "STOPPING")
}

#[derive(Debug, PartialEq, Eq)]
enum CloseDisposition {
    AlreadyClosing,
    ConfirmGame,
    Exit,
}

fn close_disposition(close_requested: bool, status: &str) -> CloseDisposition {
    if close_requested {
        CloseDisposition::AlreadyClosing
    } else if game_needs_close_confirmation(status) {
        CloseDisposition::ConfirmGame
    } else {
        CloseDisposition::Exit
    }
}

fn shutdown_needs_game_wait(status: &str, has_game_process: bool) -> bool {
    has_game_process || status == "LAUNCHING"
}

fn dismiss_close_prompt(close_requested: &AtomicBool, close_prompt_pending: &AtomicBool) {
    if !close_requested.load(Ordering::SeqCst) {
        close_prompt_pending.store(false, Ordering::SeqCst);
    }
}

#[tauri::command]
fn dismiss_launcher_close(c: State<'_, Shared>) {
    dismiss_close_prompt(&c.close_requested, &c.close_prompt_pending);
}

/// The in-app X uses the React confirmation dialog; no window-close event is
/// synthesized, so the native OS close handler cannot intercept it twice.
#[tauri::command]
fn request_launcher_close(app: AppHandle, c: State<'_, Shared>) -> bool {
    match close_disposition(
        c.close_requested.load(Ordering::SeqCst),
        &snapshot(&c).status,
    ) {
        CloseDisposition::AlreadyClosing => false,
        CloseDisposition::ConfirmGame => {
            c.close_prompt_pending.store(true, Ordering::SeqCst);
            true
        }
        CloseDisposition::Exit => {
            begin_launcher_shutdown(&app, c.inner().clone());
            false
        }
    }
}

#[tauri::command]
fn confirm_launcher_close(app: AppHandle, c: State<'_, Shared>) -> Res<()> {
    begin_launcher_shutdown(&app, c.inner().clone());
    Ok(())
}

fn begin_launcher_shutdown(app: &AppHandle, c: Shared) {
    if c.close_requested.swap(true, Ordering::SeqCst) {
        return;
    }
    if let Some(sender) = c.game_stop.lock().unwrap_or_else(|e| e.into_inner()).take() {
        if lock(&c).state.status == "RUNNING" {
            update(app, &c, "STOPPING", None);
        }
        let _ = sender.send(());
    }
    // READY (or any other non-game state) must request process exit directly.
    // Closing the last Wayland window alone does not reliably stop the event
    // loop, which otherwise leaves a headless launcher process behind.
    let has_game_process = c
        .game_process
        .lock()
        .unwrap_or_else(|e| e.into_inner())
        .is_some();
    if !shutdown_needs_game_wait(&snapshot(&c).status, has_game_process) {
        app.exit(0);
        return;
    }
    // The monitor may need 15 seconds for Java and another 10 for a launch
    // wrapper's process group. Wait beyond both grace periods before forcing
    // the native Exit handler to clean up a genuinely stuck child.
    let app = app.clone();
    tauri::async_runtime::spawn(async move {
        for _ in 0..300 {
            if c.game_process
                .lock()
                .unwrap_or_else(|e| e.into_inner())
                .is_none()
                && lock(&c).state.status != "LAUNCHING"
            {
                break;
            }
            tokio::time::sleep(Duration::from_millis(100)).await;
        }
        app.exit(0);
    });
}

/// OS close events must still have a usable confirmation when the webview is
/// stalled or gone. Keep the native dialog separate from the React modal so
/// a second Alt+F4 cannot create duplicate native dialogs.
fn show_native_close_dialog(app: &AppHandle, c: &Shared) {
    if let Some(window) = app.get_webview_window("main") {
        let _ = window.show();
        let _ = window.set_focus();
    }
    if c.native_close_dialog_open.swap(true, Ordering::SeqCst) {
        return;
    }
    let app_for_response = app.clone();
    let c_for_response = c.clone();
    app.dialog()
        .message("Minecraft ещё работает. Если закрыть лаунчер, игра тоже завершится. Несохранённый прогресс может быть потерян.")
        .title("Закрыть Minecraft и лаунчер?")
        .buttons(MessageDialogButtons::OkCancelCustom(
            "Закрыть игру и лаунчер".into(),
            "Остаться в игре".into(),
        ))
        .show(move |confirmed| {
            if confirmed {
                begin_launcher_shutdown(&app_for_response, c_for_response.clone());
            }
            c_for_response
                .native_close_dialog_open
                .store(false, Ordering::SeqCst);
        });
}
fn copy_user_pack(source: &Path, game: &Path, managed: &[String]) -> Res<()> {
    if source.extension().and_then(|x| x.to_str()) != Some("zip")
        || !source
            .symlink_metadata()
            .is_ok_and(|m| m.file_type().is_file())
    {
        return Err("Select a regular ZIP resource pack".into());
    }
    let file = std::fs::File::open(source).map_err(|e| e.to_string())?;
    if file.metadata().map_err(|e| e.to_string())?.len() > 1024 * 1024 * 1024 {
        return Err("Resource pack too large".into());
    }
    let mut zip = zip::ZipArchive::new(file).map_err(|_| "Invalid ZIP resource pack")?;
    if zip.len() > 8192 {
        return Err("Resource pack contains too many entries".into());
    }
    let mut seen = std::collections::BTreeSet::new();
    let mut uncompressed = 0u64;
    for index in 0..zip.len() {
        let entry = zip.by_index(index).map_err(|e| e.to_string())?;
        let name = entry.enclosed_name().ok_or("Unsafe ZIP path")?;
        if !seen.insert(name.to_path_buf())
            || entry
                .unix_mode()
                .is_some_and(|mode| mode & 0o170000 == 0o120000)
        {
            return Err("Unsafe or duplicate ZIP entry".into());
        }
        let forbidden = name
            .extension()
            .and_then(|s| s.to_str())
            .is_some_and(|ext| {
                matches!(
                    ext.to_ascii_lowercase().as_str(),
                    "jar" | "class" | "exe" | "dll" | "so" | "dylib"
                )
            });
        if forbidden {
            return Err("Resource packs cannot contain executable code".into());
        }
        uncompressed = uncompressed
            .checked_add(entry.size())
            .ok_or("Invalid ZIP size")?;
        if uncompressed > 2 * 1024 * 1024 * 1024 {
            return Err("Resource pack exceeds unpacked size limit".into());
        }
    }
    {
        let mut meta = zip
            .by_name("pack.mcmeta")
            .map_err(|_| "Missing pack.mcmeta")?;
        if meta.size() > 65536 {
            return Err("Invalid pack metadata".into());
        }
        let value: serde_json::Value =
            serde_json::from_reader(&mut meta).map_err(|_| "Invalid pack.mcmeta")?;
        if !value["pack"].is_object() {
            return Err("Invalid pack metadata".into());
        }
    }
    let name = source
        .file_name()
        .and_then(|s| s.to_str())
        .ok_or("Invalid pack filename")?;
    if managed.iter().any(|id| format!("{id}.zip") == name) {
        return Err("Cannot replace managed resource pack".into());
    }
    let dest = download::safe_join(game, &format!("resourcepacks/{name}"))?;
    std::fs::create_dir_all(dest.parent().ok_or("Invalid resource pack directory")?)
        .map_err(|e| e.to_string())?;
    let mut out = std::fs::OpenOptions::new()
        .write(true)
        .create_new(true)
        .open(&dest)
        .map_err(|_| "Resource pack already exists or cannot be created")?;
    if let Err(error) = std::io::copy(
        &mut std::fs::File::open(source).map_err(|e| e.to_string())?,
        &mut out,
    ) {
        drop(out);
        let _ = std::fs::remove_file(dest);
        return Err(error.to_string());
    }
    Ok(())
}
#[tauri::command]
async fn import_resource_pack(c: State<'_, Shared>, path: String) -> Res<()> {
    if c.busy.swap(true, Ordering::SeqCst) {
        return Err("Launcher is busy".into());
    }
    let result = async {
        let (game, managed) = {
            let inner = lock(&c);
            let manifest = inner.manifest.as_ref().ok_or("Manifest not initialized")?;
            if !manifest.resource_packs.allow_user_packs {
                return Err("User resource packs disabled".into());
            }
            (
                root(&inner.state.settings),
                manifest
                    .resource_packs
                    .managed
                    .iter()
                    .map(|p| p.id.clone())
                    .collect::<Vec<_>>(),
            )
        };
        tokio::task::spawn_blocking(move || copy_user_pack(Path::new(&path), &game, &managed))
            .await
            .map_err(|_| "Resource pack import worker failed".to_owned())?
    }
    .await;
    c.busy.store(false, Ordering::SeqCst);
    result
}
#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct CacheResult {
    removed_files: u64,
    removed_bytes: u64,
}
#[derive(Clone, Serialize)]
#[serde(rename_all = "camelCase")]
struct DiskUsage {
    bytes: u64,
    files: u64,
}
fn calculate_disk_usage(root: &Path) -> Res<DiskUsage> {
    download::check_root(root)?;
    let mut usage = DiskUsage { bytes: 0, files: 0 };
    if !root.exists() {
        return Ok(usage);
    }
    let mut stack = vec![root.to_owned()];
    let mut inspected = 0u64;
    while let Some(folder) = stack.pop() {
        for entry in std::fs::read_dir(folder).map_err(|e| e.to_string())? {
            let entry = entry.map_err(|e| e.to_string())?;
            let metadata = std::fs::symlink_metadata(entry.path()).map_err(|e| e.to_string())?;
            inspected += 1;
            if inspected > 2_000_000 {
                return Err("Installation contains too many entries to inspect".into());
            }
            if unsafe_filesystem_link(&metadata) {
                continue;
            }
            if metadata.is_dir() {
                stack.push(entry.path());
            } else if metadata.is_file() {
                usage.files += 1;
                usage.bytes = usage
                    .bytes
                    .checked_add(metadata.len())
                    .ok_or("Installation size overflow")?;
            }
        }
    }
    Ok(usage)
}
#[tauri::command]
async fn get_installation_usage(c: State<'_, Shared>) -> Res<DiskUsage> {
    let root = root(&snapshot(&c).settings);
    tokio::task::spawn_blocking(move || calculate_disk_usage(&root))
        .await
        .map_err(|_| "Installation size inspection failed".to_owned())?
}
fn recognized_cache_file(name: &str, artifact: bool) -> bool {
    if !artifact {
        return name
            .strip_suffix(".runtime")
            .is_some_and(|digest| manifest::hash_ok(digest, 64));
    }
    let Some((key, ext)) = name.rsplit_once('.') else {
        return false;
    };
    if !matches!(ext, "blob" | "part" | "json") {
        return false;
    }
    let Some((digest, size)) = key.rsplit_once('-') else {
        return false;
    };
    [40, 64, 128].iter().any(|n| manifest::hash_ok(digest, *n))
        && (size == "unknown" || (!size.is_empty() && size.bytes().all(|b| b.is_ascii_digit())))
}
#[tauri::command]
fn clear_download_cache(c: State<'_, Shared>) -> Res<CacheResult> {
    if c.busy.swap(true, Ordering::SeqCst) {
        return Err("Launcher is busy".into());
    }
    let result: Res<CacheResult> = (|| {
        let root = root(&snapshot(&c).settings);
        let _lock = engine::installation_lock(&root)?;
        let cache = download::safe_join(&root, "cache")?;
        let artifacts = download::safe_join(&root, "cache/artifacts")?;
        let mut out = CacheResult {
            removed_files: 0,
            removed_bytes: 0,
        };
        for (directory, is_artifact) in [(cache, false), (artifacts, true)] {
            if !directory.exists() {
                continue;
            }
            for f in std::fs::read_dir(&directory).map_err(|e| e.to_string())? {
                let f = f.map_err(|e| e.to_string())?;
                if !f.file_type().map_err(|e| e.to_string())?.is_file() {
                    continue;
                }
                let name = f.file_name().to_string_lossy().into_owned();
                if !recognized_cache_file(&name, is_artifact) {
                    continue;
                }
                let n = f.metadata().map_err(|e| e.to_string())?.len();
                std::fs::remove_file(f.path()).map_err(|e| e.to_string())?;
                out.removed_files += 1;
                out.removed_bytes += n;
            }
        }
        Ok(out)
    })();
    c.busy.store(false, Ordering::SeqCst);
    result
}
#[tauri::command]
fn open_installation_directory(app: AppHandle, c: State<'_, Shared>) -> Res<()> {
    let path = root(&snapshot(&c).settings);
    if !path.is_dir()
        || path
            .symlink_metadata()
            .is_ok_and(|m| !m.file_type().is_dir())
    {
        return Err("Installation directory does not exist or is unsafe".into());
    }
    app.opener()
        .open_path(path.to_string_lossy().into_owned(), None::<&str>)
        .map_err(|e| e.to_string())
}
#[tauri::command]
fn open_game_logs_directory(app: AppHandle, c: State<'_, Shared>) -> Res<()> {
    let root = root(&snapshot(&c).settings);
    let path = download::safe_join(&root, "logs")?;
    std::fs::create_dir_all(&path).map_err(|e| e.to_string())?;
    app.opener()
        .open_path(path.to_string_lossy().into_owned(), None::<&str>)
        .map_err(|e| e.to_string())
}

/// Opt-in local integration harness. This is compiled only for development
/// builds and drives the *existing* launcher installer and authenticated game
/// launch path with the user's configured game directory and managed Java.
/// No credentials are exported, logged, injected or replaced.
#[cfg(debug_assertions)]
fn maybe_start_local_smoke(app: &mut tauri::App) {
    if std::env::var("LUMINANTS_LOCAL_SMOKE").as_deref() != Ok("1") {
        return;
    }
    let handle = app.handle().clone();
    let state = app.state::<Shared>().inner().clone();
    if state.busy.swap(true, Ordering::SeqCst) {
        return;
    }
    tauri::async_runtime::spawn(async move {
        eprintln!("LUMINANTS_SMOKE: validating installed game");
        let result: Res<()> = async {
            initialize(&handle, &state).await?;
            if snapshot(&state).status != "READY" {
                eprintln!("LUMINANTS_SMOKE: installing verified game artifacts");
                update(&handle, &state, "INSTALLING", None);
                installation(&handle, &state).await?;
                update(&handle, &state, "READY", None);
            }
            eprintln!("LUMINANTS_SMOKE: using managed Launcher Java and Minecraft");
            update(&handle, &state, "LAUNCHING", None);
            launch(&handle, &state).await
        }
        .await;
        match result {
            Ok(()) => {
                eprintln!("LUMINANTS_SMOKE: Minecraft exited normally");
                update(&handle, &state, "READY", None);
            }
            Err(error) => {
                eprintln!(
                    "LUMINANTS_SMOKE: stopped; {}",
                    if is_account_launch_error(&error) {
                        error.as_str()
                    } else {
                        "launch or installation failed (see Launcher diagnostics)"
                    }
                );
                if is_account_launch_error(&error) {
                    update(&handle, &state, "READY", Some(error));
                } else {
                    update(&handle, &state, "ERROR", Some(error));
                }
            }
        }
        state.busy.store(false, Ordering::SeqCst);
    });
}
fn main() {
    #[cfg(unix)]
    if let [_, marker, group] = std::env::args().collect::<Vec<_>>().as_slice() {
        if marker == "--luminants-internal-game-watchdog" {
            if let Ok(group) = group.parse::<i32>() {
                game_process::run_watchdog(group);
            }
            return;
        }
    }
    if let Err(error) = manifest::bundled_manifest() {
        eprintln!("{error}");
        std::process::exit(2);
    }
    let disable_luminants_mod = std::env::args_os()
        .skip(1)
        .any(|arg| arg == "--disable-luminants-mod");
    tauri::Builder::default()
        .plugin(tauri_plugin_dialog::init())
        .plugin(tauri_plugin_opener::init())
        .setup(move |app| {
            let config = app.path().app_config_dir()?.join("settings.json");
            let game = app.path().app_data_dir()?.join("game");
            let defaults = Settings {
                installation_dir: game.to_string_lossy().into_owned(),
                java_path: None,
                memory_mb: 4096,
                width: 1280,
                height: 720,
                close_on_launch: false,
                fullscreen: false,
                jvm_args: Vec::new(),
                game_args: Vec::new(),
                launch_prefix: String::new(),
            };
            let settings = read_json::<Settings>(&config)
                .filter(|s| validate_settings(s).is_ok())
                .unwrap_or(defaults);
            let state = LauncherState {
                status: "CHECKING".into(),
                progress: None,
                paused_operation: None,
                settings,
                error: None,
                installed_mods: vec![],
            };
            app.manage(Arc::new(Core {
                inner: Mutex::new(Inner {
                    state,
                    manifest: None,
                    plan: None,
                    resume_plan: None,
                    checkpoint: None,
                }),
                client: download::client().map_err(std::io::Error::other)?,
                auth: auth::AuthService::new(
                    config
                        .parent()
                        .ok_or("Missing config directory")?
                        .to_path_buf(),
                )
                .map_err(std::io::Error::other)?,
                config,
                cancel: AtomicBool::new(false),
                busy: AtomicBool::new(false),
                disable_luminants_mod,
                close_requested: AtomicBool::new(false),
                close_prompt_pending: AtomicBool::new(false),
                native_close_dialog_open: AtomicBool::new(false),
                game_stop: Mutex::new(None),
                game_process: Mutex::new(None),
                checkpoint_io: Mutex::new(None),
                transfer_meter: Mutex::new(TransferMeter::default()),
            }));
            #[cfg(debug_assertions)]
            maybe_start_local_smoke(app);
            Ok(())
        })
        .invoke_handler(tauri::generate_handler![
            initialize_launcher,
            get_launcher_state,
            get_account_state,
            oauth_start,
            oauth_cancel,
            oauth_reopen,
            login_ely,
            complete_onboarding,
            update_country,
            logout_ely,
            start_installation,
            repair_installation,
            pause_download,
            cancel_download,
            launch_minecraft,
            stop_minecraft,
            confirm_launcher_close,
            dismiss_launcher_close,
            request_launcher_close,
            get_settings,
            save_settings,
            choose_installation_dir,
            import_resource_pack,
            clear_download_cache,
            get_installation_usage,
            open_installation_directory,
            open_game_logs_directory,
            get_recent_game_log
        ])
        .build(tauri::generate_context!())
        .expect("Launcher failed")
        .run(|app, event| match event {
            tauri::RunEvent::WindowEvent {
                label,
                event: tauri::WindowEvent::CloseRequested { api, .. },
                ..
            } if label == "main" => {
                // Always consume the close event. Letting Wayland destroy the
                // final window can leave Tauri's event loop alive with no UI.
                // Exit through the same path as the in-app X instead.
                api.prevent_close();
                let c = app.state::<Shared>();
                match close_disposition(
                    c.close_requested.load(Ordering::SeqCst),
                    &snapshot(&c).status,
                ) {
                    CloseDisposition::AlreadyClosing => {}
                    CloseDisposition::ConfirmGame => show_native_close_dialog(app, &c),
                    CloseDisposition::Exit => begin_launcher_shutdown(app, c.inner().clone()),
                }
            }
            tauri::RunEvent::WindowEvent {
                label,
                event: tauri::WindowEvent::Destroyed,
                ..
            } if label == "main" && app.webview_windows().is_empty() => {
                // Recovery for an OS/compositor closing the window without
                // delivering CloseRequested, or for a lost main webview.
                let c = app.state::<Shared>();
                begin_launcher_shutdown(app, c.inner().clone());
            }
            tauri::RunEvent::ExitRequested { api, code, .. } if code.is_none() => {
                // An implicit exit can race a previously accepted graceful
                // Minecraft stop. Only our explicit app.exit(0) finishes it.
                api.prevent_exit();
                let c = app.state::<Shared>();
                if !c.close_requested.load(Ordering::SeqCst) {
                    if game_needs_close_confirmation(&snapshot(&c).status)
                        && !app.webview_windows().is_empty()
                    {
                        show_native_close_dialog(app, &c);
                    } else {
                        begin_launcher_shutdown(app, c.inner().clone());
                    }
                }
            }
            tauri::RunEvent::Exit => {
                let c = app.state::<Shared>();
                c.game_process
                    .lock()
                    .unwrap_or_else(|e| e.into_inner())
                    .take();
            }
            _ => {}
        });
}
#[cfg(test)]
mod settings_tests {
    use super::*;

    #[test]
    fn active_game_requires_close_confirmation() {
        for status in ["LAUNCHING", "RUNNING", "STOPPING"] {
            assert!(game_needs_close_confirmation(status));
            assert_eq!(
                close_disposition(false, status),
                CloseDisposition::ConfirmGame
            );
        }
        for status in ["CHECKING", "READY", "PAUSED", "ERROR"] {
            assert!(!game_needs_close_confirmation(status));
            assert_eq!(close_disposition(false, status), CloseDisposition::Exit);
        }
        assert_eq!(
            close_disposition(true, "RUNNING"),
            CloseDisposition::AlreadyClosing
        );
        assert!(!shutdown_needs_game_wait("READY", false));
        assert!(shutdown_needs_game_wait("RUNNING", true));
        assert!(shutdown_needs_game_wait("LAUNCHING", false));
    }

    #[test]
    fn dismissing_close_prompt_preserves_confirmed_shutdown() {
        let confirmed = AtomicBool::new(false);
        let pending = AtomicBool::new(true);
        dismiss_close_prompt(&confirmed, &pending);
        assert!(!pending.load(Ordering::SeqCst));

        pending.store(true, Ordering::SeqCst);
        confirmed.store(true, Ordering::SeqCst);
        dismiss_close_prompt(&confirmed, &pending);
        assert!(pending.load(Ordering::SeqCst));
    }

    #[test]
    fn checkpoints_without_network_bytes_remain_compatible() {
        let prior = serde_json::json!({
            "stage": "Downloading", "message": "Downloading", "percent": 40.0,
            "downloadedBytes": 400, "totalBytes": 1000,
            "completedFiles": 1, "totalFiles": 2,
            "speedBytesPerSecond": 0, "etaSeconds": null
        });
        let progress: Progress = serde_json::from_value(prior).unwrap();
        assert_eq!(progress.network_bytes, 0);
        assert_eq!(progress.downloaded_bytes, 400);
    }

    #[test]
    fn captured_game_stream_keeps_separate_lines_timestamps_and_scrubs_tokens() {
        let temporary = tempfile::tempdir().unwrap();
        let path = temporary.path().join("test.log");
        tauri::async_runtime::block_on(async {
            let file = tokio::fs::File::create(&path).await.unwrap();
            let shared = Arc::new(tokio::sync::Mutex::new(file));
            let (mut writer, reader) = tokio::io::duplex(512);
            writer
                .write_all(b"<log4j:Event level=\"INFO\">\n<log4j:Message><![CDATA[ready]]></log4j:Message>\n--accessToken private-test-token\n")
                .await
                .unwrap();
            drop(writer);
            capture_game_stream(reader, shared, "stdout: ", Arc::from("private-test-token"))
                .await
                .unwrap();
        });
        let data = std::fs::read_to_string(path).unwrap();
        let lines: Vec<_> = data.lines().collect();
        assert_eq!(lines.len(), 3);
        assert!(lines.iter().all(|line| line.starts_with("stdout: [at=")));
        assert!(lines[0].ends_with("<log4j:Event level=\"INFO\">"));
        assert!(lines[1].ends_with("<log4j:Message><![CDATA[ready]]></log4j:Message>"));
        assert!(lines[2].contains("[ELY_TOKEN_REDACTED]"));
        assert!(!data.contains("private-test-token"));
    }

    #[test]
    fn game_log_is_cleared_on_every_launch_and_legacy_log_removed() {
        use std::io::Write;
        let temp = tempfile::tempdir().unwrap();
        let game = temp.path();
        let mut first = prepare_game_log(game).unwrap();
        first.write_all(b"stdout: first session\n").unwrap();
        first.sync_all().unwrap();
        drop(first);
        assert_eq!(
            read_recent_game_log(game).unwrap().text,
            "stdout: first session\n"
        );
        let old = game.join("logs/luminants-launcher.previous.log");
        std::fs::write(&old, b"old game data").unwrap();
        let second = prepare_game_log(game).unwrap();
        assert!(!old.exists());
        assert!(read_recent_game_log(game).unwrap().text.is_empty());
        drop(second);
        assert!(read_recent_game_log(game).unwrap().text.is_empty());
    }

    #[test]
    fn hotspot_fatal_reports_are_private_and_redact_game_credentials() {
        let temporary = tempfile::tempdir().unwrap();
        let dir = private_jvm_reports(temporary.path()).unwrap();
        let report = dir.join("hs_err_pid1234.log");
        std::fs::write(
            &report,
            b"Command Line: --accessToken local-test-token\nNative frames: C [libglfw.so]\n--accessToken local-test-token\n",
        )
        .unwrap();
        let unrelated = dir.join("other.log");
        std::fs::write(&unrelated, b"local-test-token").unwrap();
        assert_eq!(
            redact_jvm_fatal_reports(&dir, "local-test-token").unwrap(),
            1
        );
        assert_eq!(
            redact_jvm_fatal_reports(&dir, "local-test-token").unwrap(),
            0
        );
        let content = std::fs::read_to_string(&report).unwrap();
        assert!(!content.contains("local-test-token"));
        assert_eq!(content.matches("[ELY_TOKEN_REDACTED]").count(), 2);
        assert!(content.contains("C [libglfw.so]"));
        assert_eq!(std::fs::read(&unrelated).unwrap(), b"local-test-token");
        #[cfg(unix)]
        {
            use std::os::unix::fs::PermissionsExt;
            assert_eq!(
                std::fs::metadata(&dir).unwrap().permissions().mode() & 0o777,
                0o700
            );
            assert_eq!(
                std::fs::metadata(&report).unwrap().permissions().mode() & 0o777,
                0o600
            );
            let outside = temporary.path().join("outside");
            std::fs::write(&outside, b"local-test-token").unwrap();
            std::os::unix::fs::symlink(&outside, dir.join("hs_err_pid9999.log")).unwrap();
            assert!(redact_jvm_fatal_reports(&dir, "local-test-token").is_err());
            assert_eq!(std::fs::read(&outside).unwrap(), b"local-test-token");
        }
    }

    #[test]
    fn game_log_returns_only_recent_complete_lines() {
        let temp = tempfile::tempdir().unwrap();
        assert!(read_recent_game_log(temp.path()).unwrap().text.is_empty());
        let path = temp.path().join("logs/luminants-launcher.log");
        std::fs::create_dir_all(path.parent().unwrap()).unwrap();
        let lines = format!(
            "{}\nstdout: latest line\n",
            "a".repeat(RECENT_GAME_LOG_LIMIT as usize)
        );
        std::fs::write(&path, lines).unwrap();
        let recent = read_recent_game_log(temp.path()).unwrap();
        assert!(recent.truncated);
        assert_eq!(recent.text, "stdout: latest line\n");
    }

    #[cfg(unix)]
    #[test]
    fn close_game_stops_a_process_without_minecraft() {
        tauri::async_runtime::block_on(async {
            use std::os::unix::process::CommandExt;
            let mut command = tokio::process::Command::new("sleep");
            command.arg("30").kill_on_drop(true);
            command.as_std_mut().process_group(0);
            let mut child = command.spawn().expect("sleep fixture must be available");
            let (tx, mut rx) = tokio::sync::oneshot::channel();
            tx.send(()).unwrap();
            let (status, stopped) = tokio::time::timeout(
                Duration::from_secs(3),
                wait_for_game_exit(&mut child, &mut rx),
            )
            .await
            .expect("close must not leave the child running");
            assert!(stopped);
            assert!(status.is_ok());
        });
    }

    #[cfg(target_os = "linux")]
    #[test]
    fn close_game_stops_launch_wrapper_and_its_child() {
        tauri::async_runtime::block_on(async {
            use std::os::unix::process::CommandExt;
            let mut command = tokio::process::Command::new("/bin/sh");
            command.args(["-c", "sleep 30 & wait"]).kill_on_drop(true);
            command.as_std_mut().process_group(0);
            let mut wrapper = command.spawn().unwrap();
            let group = wrapper.id().unwrap() as i32;
            tokio::time::sleep(Duration::from_millis(80)).await;
            let (tx, mut rx) = tokio::sync::oneshot::channel();
            tx.send(()).unwrap();
            let (status, stopped) = tokio::time::timeout(
                Duration::from_secs(12),
                wait_for_game_exit(&mut wrapper, &mut rx),
            )
            .await
            .expect("wrapper and its child must stop promptly");
            assert!(stopped);
            assert!(status.is_ok());
            // The group may contain a transient zombie awaiting reaping in
            // PID 1, but must not contain a live /bin/sleep process.
            let group_text = group.to_string();
            let live_sleep = std::fs::read_dir("/proc")
                .unwrap()
                .filter_map(Result::ok)
                .filter_map(|entry| entry.file_name().to_string_lossy().parse::<i32>().ok())
                .filter_map(|pid| std::fs::read_to_string(format!("/proc/{pid}/stat")).ok())
                .any(|stat| {
                    let Some((_, rest)) = stat.rsplit_once(") ") else {
                        return false;
                    };
                    let fields: Vec<_> = rest.split_whitespace().collect();
                    fields.get(2).copied() == Some(group_text.as_str())
                        && fields.first() != Some(&"Z")
                });
            assert!(!live_sleep, "game wrapper left a live child in its group");
        });
    }

    #[test]
    fn cached_launch_plan_cannot_override_official_classpath_or_arguments() {
        let official = engine::Plan {
            revision: "test-revision".into(),
            artifacts: vec![],
            classpath: vec!["libraries/trusted.jar".into()],
            main_class: "net.fabricmc.loader.impl.launch.knot.KnotClient".into(),
            jvm: vec!["-Djava.library.path=${natives_directory}".into()],
            game: vec!["--username".into(), "${auth_player_name}".into()],
            asset_index: "32".into(),
            java: None,
        };
        let mut candidate = official.clone();
        candidate.java = Some("/path/to/local/java".into());
        assert!(plan_matches_authoritative_metadata(&candidate, &official));
        candidate.classpath.push("libraries/untrusted.jar".into());
        assert!(!plan_matches_authoritative_metadata(&candidate, &official));
        candidate.classpath.pop();
        candidate.game.push("--foreign-argument".into());
        assert!(!plan_matches_authoritative_metadata(&candidate, &official));
    }

    #[test]
    fn blocks_code_injection_and_internal_vm_override() {
        for option in [
            "-javaagent:foreign.jar",
            "-agentlib:jdwp=transport=dt_socket",
            "-cp",
            "-classpath",
            "-Dfabric.addMods=foreign.jar",
            "-Djava.library.path=/tmp",
            "-Xbootclasspath/a:/tmp",
            "-XX:MaxGCPauseMillis=9999",
            "-Xms8192M",
        ] {
            assert!(!safe_jvm_option(option, 4096), "accepted {option}");
        }
        assert!(safe_jvm_option("-XX:+UseG1GC", 4096));
        assert!(safe_jvm_option("-XX:MaxGCPauseMillis=100", 4096));
        assert!(safe_jvm_option("-Xms1024M", 4096));
    }

    #[test]
    fn game_launch_options_cannot_override_player_or_installation() {
        assert!(validate_game_args(&[]).is_ok());
        assert!(validate_game_args(&[
            "--quickPlayMultiplayer".into(),
            "play.example.org:25565".into(),
        ])
        .is_ok());
        assert!(
            validate_game_args(&["--quickPlaySingleplayer".into(), "my_world".into(),]).is_ok()
        );
        for args in [
            vec!["--username", "Admin"],
            vec!["--accessToken", "stolen"],
            vec!["--gameDir", "/tmp/other"],
            vec!["--quickPlayMultiplayer", "../unsafe"],
            vec!["--quickPlaySingleplayer", "../../world"],
            vec!["--quickPlayMultiplayer"],
        ] {
            assert!(
                validate_game_args(&args.iter().map(|x| x.to_string()).collect::<Vec<_>>())
                    .is_err(),
                "accepted {args:?}"
            );
        }
    }

    #[test]
    fn game_log_redacts_access_token() {
        let secret = "sensitive-session-value";
        assert_eq!(
            redact_token(format!("Minecraft: --accessToken={secret}"), secret),
            "Minecraft: --accessToken=[ELY_TOKEN_REDACTED]"
        );
        assert_eq!(
            redact_token("ordinary line".into(), secret),
            "ordinary line"
        );
    }
    #[test]
    fn failed_ely_auth_is_not_mistaken_for_corrupted_game() {
        assert!(is_account_launch_error("SESSION_EXPIRED"));
        assert!(is_account_launch_error("NETWORK_ERROR"));
        assert!(is_account_launch_error("ONBOARDING_REQUIRED"));
        assert!(!is_account_launch_error("Minecraft classpath corrupted"));
        assert!(!is_account_launch_error(ely_agent::AGENT_REPAIR_REQUIRED));
    }
    #[test]
    fn game_startup_installs_or_repairs_before_account_use() {
        assert_eq!(startup_operation("NOT_INSTALLED"), Some("INSTALLING"));
        assert_eq!(startup_operation("REPAIR_REQUIRED"), Some("REPAIRING"));
        assert_eq!(startup_operation("READY"), None);
        assert_eq!(startup_operation("PAUSED"), None);
    }
    #[test]
    fn complete_game_without_pinned_authlib_agent_is_not_ready() {
        use sha1::{Digest, Sha1};
        let game = tempfile::tempdir().unwrap();
        std::fs::create_dir(game.path().join("mods")).unwrap();
        std::fs::write(game.path().join("mods/example.jar"), b"fixture bytes").unwrap();
        let plan = engine::Plan {
            revision: "fixture".into(),
            artifacts: vec![engine::Artifact {
                path: "mods/example.jar".into(),
                url: "https://cdn.modrinth.com/fixture".into(),
                hash: hex::encode(Sha1::digest(b"fixture bytes")),
                size: Some(13),
            }],
            classpath: vec![],
            main_class: String::new(),
            jvm: vec![],
            game: vec![],
            asset_index: String::new(),
            java: None,
        };
        assert!(tauri::async_runtime::block_on(engine::verify(game.path(), &plan)).is_ok());
        assert!(!tauri::async_runtime::block_on(verified_installation(
            game.path(),
            &plan
        )));
        assert_eq!(startup_operation("REPAIR_REQUIRED"), Some("REPAIRING"));
    }
    #[test]
    fn existing_settings_without_game_args_keep_their_values() {
        let previous = serde_json::json!({
            "installationDir": "/tmp/luminants-game",
            "javaPath": null,
            "memoryMb": 6144,
            "width": 1600,
            "height": 900,
            "fullscreen": true,
            "closeOnLaunch": false,
            "jvmArgs": ["-XX:+UseG1GC"]
        });
        let settings: Settings = serde_json::from_value(previous).unwrap();
        assert_eq!(settings.memory_mb, 6144);
        assert!(settings.fullscreen);
        assert!(settings.game_args.is_empty());
        assert!(settings.launch_prefix.is_empty());
        assert!(validate_settings(&settings).is_ok());
    }
    #[test]
    fn java_argfile_preserves_spaces_and_backslashes() {
        assert_eq!(
            java_argument_file_line(r"C:\Program Files\Java\bin").unwrap(),
            "\"C:\\\\Program Files\\\\Java\\\\bin\"\n"
        );
        assert_eq!(
            java_argument_file_line("-Dfoo=\"bar\"").unwrap(),
            "\"-Dfoo=\\\"bar\\\"\"\n"
        );
        assert!(java_argument_file_line("evil\n-inject").is_err());
        assert!(java_argument_file_line("evil\r-inject").is_err());
    }
    #[test]
    fn cache_cleanup_allowlist_only_accepts_known_file_names() {
        let sha256 = "a".repeat(64);
        let sha512 = "b".repeat(128);
        assert!(recognized_cache_file(&format!("{sha256}.runtime"), false));
        assert!(recognized_cache_file(&format!("{sha512}-123.blob"), true));
        assert!(recognized_cache_file(
            &format!("{sha256}-unknown.part"),
            true
        ));
        assert!(!recognized_cache_file("installation.json", true));
        assert!(!recognized_cache_file("../../secret.blob", true));
        assert!(!recognized_cache_file("not-valid.runtime", false));
    }
    #[test]
    fn paused_checkpoint_survives_restart_and_can_be_cleared() {
        use sha1::{Digest, Sha1};
        let game = tempfile::tempdir().unwrap();
        let manifest: Manifest = serde_json::from_value(serde_json::json!({
            "schemaVersion": 1, "revision": "synthetic-fixture", "revisionNumber": 1,
            "channel": "stable", "minLauncherVersion": "0.1.0",
            "minecraft": {"version": "26.2", "loader": "fabric", "loaderVersion": "0.20.1", "javaMajor": 25},
            "mods": [], "resourcePacks": {"managed": [], "allowUserPacks": true},
            "security": {"unknownMods": "quarantine"}
        }))
        .unwrap();
        let checkpoint = InstallCheckpoint {
            manifest_hash: manifest_hash(&manifest).unwrap(),
            operation: "REPAIRING".into(),
            runtime: None,
            progress: Some(Progress {
                stage: "Minecraft / Fabric".into(),
                message: "Minecraft / Fabric".into(),
                percent: Some(50.0),
                downloaded_bytes: 512,
                network_bytes: 0,
                total_bytes: 1024,
                completed_files: 2,
                total_files: 4,
                speed_bytes_per_second: 0,
                eta_seconds: None,
            }),
        };
        write_checkpoint(game.path(), &checkpoint).unwrap();
        let restored: InstallCheckpoint =
            read_json(&checkpoint_path(game.path()).unwrap()).unwrap();
        assert_eq!(restored.operation, "REPAIRING");
        assert_eq!(restored.progress.unwrap().downloaded_bytes, 512);
        assert!(read_checkpoint(game.path(), &manifest).is_some());
        let mut changed_manifest = manifest.clone();
        changed_manifest.revision = "next-release".into();
        assert!(read_checkpoint(game.path(), &changed_manifest).is_none());
        let plan = engine::Plan {
            revision: manifest.revision.clone(),
            artifacts: vec![engine::Artifact {
                path: "mods/synthetic.jar".into(),
                url: "https://cdn.modrinth.com/synthetic".into(),
                hash: hex::encode(Sha1::digest(b"synthetic bytes")),
                size: Some(15),
            }],
            classpath: vec![],
            main_class: String::new(),
            jvm: vec![],
            game: vec![],
            asset_index: String::new(),
            java: None,
        };
        let artifact = game.path().join("mods/synthetic.jar");
        std::fs::create_dir_all(artifact.parent().unwrap()).unwrap();
        std::fs::write(&artifact, b"synthetic bytes").unwrap();
        assert!(tauri::async_runtime::block_on(engine::has_resumable_data(
            game.path(),
            &plan,
            None
        )));
        std::fs::remove_file(&artifact).unwrap();
        assert!(!engine::has_resumable_data_fast(game.path(), &plan, None));
        clear_checkpoint(game.path()).unwrap();
        assert!(!checkpoint_path(game.path()).unwrap().exists());
    }
    #[test]
    fn network_retries_never_classify_integrity_errors_as_pauses() {
        assert!(transient_install_error("HTTP status 503"));
        assert!(transient_install_error("HTTP status 429"));
        assert!(transient_install_error("connection reset by peer"));
        assert!(transient_install_error("Network is unreachable"));
        assert!(transient_install_error("Failed to connect to host"));
        assert!(!transient_install_error("Artifact hash or size mismatch"));
        assert!(!transient_install_error("Missing recovery journal"));
        assert!(!transient_install_error("Signature verification failed"));
        assert!(!transient_install_error(
            "Permanent HTTP status 403 Forbidden"
        ));
    }
    #[test]
    fn pause_ipc_marks_pausing_until_worker_reports_exit() {
        let mut state = LauncherState {
            status: "REPAIRING".into(),
            progress: None,
            paused_operation: Some("REPAIRING".into()),
            settings: Settings {
                installation_dir: "/nonexistent-fixture".into(),
                java_path: None,
                memory_mb: 4096,
                width: 1280,
                height: 720,
                close_on_launch: false,
                fullscreen: false,
                jvm_args: vec![],
                game_args: vec![],
                launch_prefix: String::new(),
            },
            error: None,
            installed_mods: vec![],
        };
        let canceled = AtomicBool::new(false);
        assert!(!mark_pausing(&mut state, &canceled, false));
        assert!(!canceled.load(Ordering::SeqCst));
        assert!(mark_pausing(&mut state, &canceled, true));
        assert_eq!(state.status, "PAUSING");
        assert_eq!(state.paused_operation.as_deref(), Some("REPAIRING"));
        assert!(canceled.load(Ordering::SeqCst));
        assert!(!mark_pausing(&mut state, &canceled, true));
        assert_eq!(state.status, "PAUSING");
    }
    #[test]
    fn directory_size_counts_user_packs_and_game_artifacts() {
        let sandbox = tempfile::tempdir().unwrap();
        std::fs::create_dir(sandbox.path().join("resourcepacks")).unwrap();
        std::fs::write(sandbox.path().join("resourcepacks/user.zip"), b"hello").unwrap();
        std::fs::write(sandbox.path().join("client.bin"), b"123456789").unwrap();
        let usage = calculate_disk_usage(sandbox.path()).unwrap();
        assert_eq!(usage.files, 2);
        assert_eq!(usage.bytes, 14);
    }
    #[test]
    fn game_directory_migration_preserves_old_files_and_packs() {
        let sandbox = tempfile::tempdir().unwrap();
        let original = sandbox.path().join("original game");
        let target = sandbox.path().join("new game folder");
        std::fs::create_dir_all(original.join("resourcepacks")).unwrap();
        std::fs::create_dir_all(&target).unwrap();
        std::fs::write(
            original.join("installation.json"),
            b"synthetic plan fixture",
        )
        .unwrap();
        std::fs::write(
            original.join("resourcepacks/my-custom.zip"),
            b"user pack fixture",
        )
        .unwrap();
        let mut reported = Vec::new();
        migrate_verified_tree(&original, &target, &AtomicBool::new(false), |bytes| {
            reported.push(bytes)
        })
        .unwrap();
        assert_eq!(
            std::fs::read(original.join("resourcepacks/my-custom.zip")).unwrap(),
            b"user pack fixture"
        );
        assert_eq!(
            std::fs::read(target.join("resourcepacks/my-custom.zip")).unwrap(),
            b"user pack fixture"
        );
        assert_eq!(
            std::fs::read(target.join("installation.json")).unwrap(),
            b"synthetic plan fixture"
        );
        assert!(!reported.is_empty());
        assert!(reported.iter().all(|value| *value > 0));
    }
    #[test]
    fn aborted_migration_preserves_existing_installation() {
        let sandbox = tempfile::tempdir().unwrap();
        let original = sandbox.path().join("installed");
        let target = sandbox.path().join("new install");
        std::fs::create_dir(&original).unwrap();
        std::fs::write(original.join("owned.txt"), b"leave intact").unwrap();
        assert!(migrate_verified_tree(&original, &target, &AtomicBool::new(true), |_| {}).is_err());
        assert_eq!(
            std::fs::read(original.join("owned.txt")).unwrap(),
            b"leave intact"
        );
        assert!(!target.exists());
        assert!(migrate_verified_tree(
            &original,
            &original.join("nested"),
            &AtomicBool::new(false),
            |_| {}
        )
        .is_err());
    }
    #[test]
    #[cfg(unix)]
    fn migration_rejects_symlinked_user_data_without_modifying_old_files() {
        use std::os::unix::fs::symlink;
        let sandbox = tempfile::tempdir().unwrap();
        let source = sandbox.path().join("old-game");
        let destination = sandbox.path().join("new-game");
        std::fs::create_dir(&source).unwrap();
        let owned = source.join("keep.txt");
        std::fs::write(&owned, b"owned data").unwrap();
        symlink(&owned, source.join("shortcut.txt")).unwrap();
        let failure = migrate_verified_tree(&source, &destination, &AtomicBool::new(false), |_| {});
        assert!(failure.unwrap_err().contains("links"));
        assert_eq!(std::fs::read(owned).unwrap(), b"owned data");
        assert!(!destination.exists());
    }

    #[test]
    fn resource_pack_import_accepts_data_but_rejects_bundled_code() {
        use std::io::Write;
        let root = tempfile::tempdir().unwrap();
        let create_zip = |name: &str, entry: &str| {
            let file = root.path().join(name);
            let mut zip = zip::ZipWriter::new(std::fs::File::create(&file).unwrap());
            let options = zip::write::SimpleFileOptions::default();
            zip.start_file("pack.mcmeta", options).unwrap();
            zip.write_all(b"{\"pack\":{\"pack_format\":88,\"description\":\"fixture\"}}")
                .unwrap();
            zip.start_file(entry, options).unwrap();
            zip.write_all(b"fixture").unwrap();
            zip.finish().unwrap();
            file
        };
        let valid = create_zip("user.zip", "assets/minecraft/textures/gui/custom.png");
        copy_user_pack(&valid, root.path(), &[]).unwrap();
        assert!(root.path().join("resourcepacks/user.zip").is_file());
        let forbidden = create_zip("malicious.zip", "mods/injected.jar");
        assert!(copy_user_pack(&forbidden, root.path(), &[]).is_err());
        assert!(!root.path().join("resourcepacks/malicious.zip").exists());
    }
}
