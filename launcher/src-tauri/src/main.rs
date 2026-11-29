#![cfg_attr(not(debug_assertions), windows_subsystem = "windows")]
mod auth;
mod credentials;
mod download;
mod engine;
mod manifest;
use base64::Engine;
use manifest::{Manifest, Res};
use serde::{Deserialize, Serialize};
use std::{
    collections::{BTreeMap, VecDeque},
    path::{Path, PathBuf},
    sync::{
        atomic::{AtomicBool, Ordering},
        Arc, Mutex,
    },
    time::{Duration, Instant},
};
use tauri::{AppHandle, Emitter, Manager, State};
use tauri_plugin_dialog::DialogExt;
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
}
#[derive(Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
struct Progress {
    stage: String,
    message: String,
    percent: Option<f64>,
    downloaded_bytes: u64,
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
    account: Option<auth::Account>,
    account_warning: Option<String>,
    error: Option<String>,
    installed_mods: Vec<InstalledMod>,
}
struct Inner {
    state: LauncherState,
    manifest: Option<Manifest>,
    background: Option<String>,
    plan: Option<engine::Plan>,
    resume_plan: Option<engine::Plan>,
    checkpoint: Option<InstallCheckpoint>,
    session: Option<auth::Session>,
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
    url: url::Url,
    config: PathBuf,
    trust_path: PathBuf,
    cancel: AtomicBool,
    busy: AtomicBool,
    auth_busy: AtomicBool,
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
    Ok(())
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
fn redact_game_line(raw: &[u8], token: &str) -> String {
    if token.is_empty() {
        return "[log discarded: missing credential redaction key]\n".into();
    }
    String::from_utf8_lossy(raw).replace(token, "[REDACTED]")
}
fn java_argument_file_line(argument: &str) -> Res<String> {
    if argument.chars().any(|c| c.is_control()) {
        return Err("Java arguments may not contain control characters".into());
    }
    // Java 25 argument files accept quoted, escaped arguments. This avoids
    // overflowing Windows CreateProcessW when the official classpath spans
    // many nested Minecraft libraries, without persisting access tokens.
    Ok(format!(
        "\"{}\"\n",
        argument.replace('\\', "\\\\").replace('"', "\\\"")
    ))
}

async fn capture_game_stream<R: AsyncRead + Unpin>(
    mut stream: R,
    output: Arc<tokio::sync::Mutex<tokio::fs::File>>,
    token: String,
    label: &'static str,
) -> Res<()> {
    // Keep memory bounded even if a mod emits a never-ending line. Oversized
    // lines are discarded as a whole rather than partially revealing tokens.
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
                    "[oversized game log line discarded]\n".into()
                } else {
                    line.push(b'\n');
                    redact_game_line(&line, &token)
                };
                let mut file = output.lock().await;
                file.write_all(label.as_bytes())
                    .await
                    .map_err(|e| e.to_string())?;
                file.write_all(safe.as_bytes())
                    .await
                    .map_err(|e| e.to_string())?;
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
            "[oversized game log line discarded]\n".into()
        } else {
            redact_game_line(&line, &token)
        };
        let mut file = output.lock().await;
        file.write_all(label.as_bytes())
            .await
            .map_err(|e| e.to_string())?;
        file.write_all(safe.as_bytes())
            .await
            .map_err(|e| e.to_string())?;
    }
    Ok(())
}
fn prepare_game_log(game: &Path) -> Res<std::fs::File> {
    let path = download::safe_join(game, "logs/luminants-launcher.log")?;
    let parent = path.parent().ok_or("Missing logs directory")?;
    std::fs::create_dir_all(parent).map_err(|e| e.to_string())?;
    match std::fs::symlink_metadata(&path) {
        Ok(metadata) if !metadata.file_type().is_file() || unsafe_filesystem_link(&metadata) => {
            return Err("Unsafe game log file".into())
        }
        Ok(metadata) if metadata.len() > 10_000_000 => {
            let older = download::safe_join(game, "logs/luminants-launcher.previous.log")?;
            if older.exists() {
                let metadata = older.symlink_metadata().map_err(|e| e.to_string())?;
                if !metadata.file_type().is_file() || unsafe_filesystem_link(&metadata) {
                    return Err("Unsafe old game log".into());
                }
                std::fs::remove_file(&older).map_err(|e| e.to_string())?;
            }
            std::fs::rename(&path, older).map_err(|e| e.to_string())?;
        }
        Ok(_) => {}
        Err(e) if e.kind() == std::io::ErrorKind::NotFound => {}
        Err(e) => return Err(e.to_string()),
    }
    std::fs::OpenOptions::new()
        .create(true)
        .append(true)
        .open(path)
        .map_err(|e| e.to_string())
}
fn stored_revision_floor(path: &Path) -> Res<Option<manifest::RevisionFloor>> {
    match std::fs::symlink_metadata(path) {
        Ok(metadata) if !metadata.file_type().is_file() => {
            Err("Manifest revision history must be a regular file".into())
        }
        Ok(_) => {
            let file = std::fs::File::open(path).map_err(|e| e.to_string())?;
            let history = serde_json::from_reader(file)
                .map_err(|_| "Invalid manifest revision history; refusing rollback")?;
            Ok(Some(history))
        }
        Err(e) if e.kind() == std::io::ErrorKind::NotFound => Ok(None),
        Err(e) => Err(e.to_string()),
    }
}
async fn load_manifest(c: &Core) -> Res<(Manifest, manifest::RevisionFloor)> {
    let mut r = c
        .client
        .get(c.url.clone())
        .send()
        .await
        .map_err(|e| e.to_string())?
        .error_for_status()
        .map_err(|e| e.to_string())?;
    let sig = r
        .headers()
        .get("x-luminants-signature")
        .and_then(|v| v.to_str().ok())
        .map(str::to_owned);
    let key_id = r
        .headers()
        .get("x-luminants-key-id")
        .and_then(|v| v.to_str().ok())
        .map(str::to_owned);
    // A localhost debug URL cannot be redirected to an unsigned external manifest.
    if r.url() != &c.url {
        return Err("Manifest redirects are forbidden".into());
    }
    let mut b = Vec::new();
    while let Some(v) = r.chunk().await.map_err(|e| e.to_string())? {
        if b.len() + v.len() > 2_000_000 {
            return Err("Manifest too large".into());
        }
        b.extend_from_slice(&v)
    }
    let manifest = manifest::parse_with_key(&b, sig.as_deref(), key_id.as_deref(), &c.url)?;
    let floor = manifest::RevisionFloor::from_manifest(&manifest, &b);
    floor.check(stored_revision_floor(&c.trust_path)?.as_ref())?;
    Ok((manifest, floor))
}
async fn initialize(app: &AppHandle, c: &Core) -> Res<()> {
    let (m, floor) = load_manifest(c).await?;
    let debug = cfg!(debug_assertions) && manifest::loopback(&c.url);
    let b = download::get(&c.client, &m.appearance.background.url, debug, 20_000_000).await?;
    use sha2::{Digest, Sha256};
    if !hex::encode(Sha256::digest(&b)).eq_ignore_ascii_case(&m.appearance.background.sha256)
        || b.len() < 12
        || &b[..4] != b"RIFF"
        || &b[8..12] != b"WEBP"
    {
        return Err("Background verification failed".into());
    }
    // Keep the monotonic floor once the signed manifest and its background
    // are verified, even if the game itself has not yet been installed.
    save_json(&c.trust_path, &floor)?;
    let bg = format!(
        "data:image/webp;base64,{}",
        base64::engine::general_purpose::STANDARD.encode(b)
    );
    let r = root(&snapshot(c).settings);
    // Never trust a local plan as the source of launch commands; resolve authoritative metadata again before launch.
    let saved: Option<engine::Plan> = read_json(&download::safe_join(&r, "installation.json")?);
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
    // file to pass its checksum and the unknown-mod quarantine to succeed.
    let ready = match &plan {
        Some(p) => engine::verify(&r, p).await.is_ok(),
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
    let existing_session = lock(c).session.clone();
    let (session, account_warning) = if let Some(session) = existing_session {
        (Some(session), None)
    } else {
        match auth::restore(&c.client).await {
            Ok(session) => (session, None),
            Err(error) => (None, Some(error)),
        }
    };
    {
        let mut i = lock(c);
        i.background = Some(bg);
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
        i.state.account = session.as_ref().map(|s| s.account.clone());
        i.state.account_warning = account_warning;
        i.session = session;
        i.state.status = if ready {
            "READY"
        } else if paused.is_some() {
            "PAUSED"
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
#[tauri::command]
async fn initialize_launcher(app: AppHandle, c: State<'_, Shared>) -> Res<LauncherState> {
    // A manual refresh must contact the signed source even when a previous
    // manifest is cached; this is also how version updates are discovered.
    if c.busy.swap(true, Ordering::SeqCst) {
        return Ok(snapshot(&c));
    }
    if c.auth_busy.load(Ordering::SeqCst) {
        c.busy.store(false, Ordering::SeqCst);
        return Err("Microsoft authentication is in progress".into());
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
        i.background = None;
        for installed in &mut i.state.installed_mods {
            installed.installed = false;
        }
        drop(i);
        update(&app, &c, "MANIFEST_ERROR", Some(e));
    }
    Ok(snapshot(&c))
}
fn equal_signed_manifests(a: &Manifest, b: &Manifest) -> Res<bool> {
    Ok(serde_json::to_value(a).map_err(|e| e.to_string())?
        == serde_json::to_value(b).map_err(|e| e.to_string())?)
}
async fn require_current_manifest(c: &Core, expected: &Manifest) -> Res<()> {
    let (remote, _) = load_manifest(c).await?;
    if !equal_signed_manifests(&remote, expected)? {
        return Err("Signed build changed; recheck for updates before installation or Play".into());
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
fn get_verified_background(c: State<'_, Shared>) -> Res<String> {
    lock(&c)
        .background
        .clone()
        .ok_or("No verified background".into())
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
    if c.auth_busy.load(Ordering::SeqCst) {
        return Err("Microsoft authentication is in progress".into());
    }
    if c.busy.swap(true, Ordering::SeqCst) {
        return Err("Launcher is busy".into());
    }
    if c.auth_busy.load(Ordering::SeqCst) {
        c.busy.store(false, Ordering::SeqCst);
        return Err("Microsoft authentication is in progress".into());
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
            engine::verify(&root(&settings), plan.as_ref().ok_or("Missing plan")?)
                .await
                .is_ok()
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
    download::cancellable(&c.cancel, require_current_manifest(c, &m)).await??;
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
    let debug = cfg!(debug_assertions) && manifest::loopback(&c.url);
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
    if c.auth_busy.load(Ordering::SeqCst) {
        return Err("Microsoft authentication is in progress".into());
    }
    if c.busy.swap(true, Ordering::SeqCst) {
        return Err("Launcher is busy".into());
    }
    if c.auth_busy.load(Ordering::SeqCst) {
        c.busy.store(false, Ordering::SeqCst);
        return Err("Microsoft authentication is in progress".into());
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
                Some(plan) => engine::verify(&root(&settings), &plan).await.is_ok(),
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
#[tauri::command]
async fn login_microsoft(app: AppHandle, c: State<'_, Shared>) -> Res<LauncherState> {
    if c.auth_busy.swap(true, Ordering::SeqCst) {
        return Err("Sign-in already in progress".into());
    }
    if c.busy.load(Ordering::SeqCst) {
        c.auth_busy.store(false, Ordering::SeqCst);
        return Err("A game operation is in progress".into());
    }
    let result = auth::login(&app, &c.client).await;
    let session = match result {
        Ok(session) => session,
        Err(error) => {
            c.auth_busy.store(false, Ordering::SeqCst);
            return Err(error);
        }
    };
    {
        let mut i = lock(&c);
        i.state.account = Some(session.account.clone());
        i.state.account_warning = None;
        // AUTH_REQUIRED is reached only after a verified installation.
        // Once ownership has been checked, the player can launch directly.
        if i.state.status == "AUTH_REQUIRED" {
            i.state.status = "READY".into();
        }
        i.session = Some(session);
    }
    publish(&app, &c);
    let state = snapshot(&c);
    c.auth_busy.store(false, Ordering::SeqCst);
    Ok(state)
}
#[tauri::command]
async fn logout_microsoft(app: AppHandle, c: State<'_, Shared>) -> Res<LauncherState> {
    if c.auth_busy.swap(true, Ordering::SeqCst) {
        return Err("Sign-in in progress".into());
    }
    if c.busy.load(Ordering::SeqCst) {
        c.auth_busy.store(false, Ordering::SeqCst);
        return Err("A game operation is in progress".into());
    }
    let result = auth::forget_credentials().await;
    if let Err(error) = result {
        c.auth_busy.store(false, Ordering::SeqCst);
        return Err(error);
    }
    {
        let mut i = lock(&c);
        auth::logout(&mut i.session);
        i.state.account = None;
        i.state.account_warning = None;
    }
    publish(&app, &c);
    let state = snapshot(&c);
    c.auth_busy.store(false, Ordering::SeqCst);
    Ok(state)
}
async fn launch(app: &AppHandle, c: &Core) -> Res<()> {
    let (m, s, mut session) = {
        let i = lock(c);
        (
            i.manifest.clone().ok_or("Manifest not initialized")?,
            i.state.settings.clone(),
            i.session
                .clone()
                .ok_or("Sign in with a Minecraft account first")?,
        )
    };
    // A previously accepted manifest does not authorize offline launches.
    // Re-check the remote signature, revision floor and the exact expected
    // manifest content before using cached metadata or starting Java.
    require_current_manifest(c, &m).await?;
    if session.needs_refresh() {
        if c.auth_busy.swap(true, Ordering::SeqCst) {
            return Err("Microsoft sign-in is in progress".into());
        }
        let refreshed = auth::refresh(&c.client, &session).await;
        c.auth_busy.store(false, Ordering::SeqCst);
        session = refreshed?;
        {
            let mut i = lock(c);
            if i.session.as_ref().map(|s| &s.account.uuid) != Some(&session.account.uuid) {
                return Err("Account changed during authentication".into());
            }
            i.state.account = Some(session.account.clone());
            i.session = Some(session.clone());
        }
        publish(app, c);
    }
    let r = root(&s);
    let plan = engine::resolve(&c.client, &m).await?;
    engine::verify(&r, &plan).await?;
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
    let vars = BTreeMap::from([
        ("auth_player_name", session.account.username),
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
        ("auth_uuid", session.account.uuid),
        ("auth_access_token", session.token),
        ("clientid", session.client_id),
        ("auth_xuid", session.xuid),
        ("version_type", "release".into()),
        ("natives_directory", natives.to_string_lossy().into_owned()),
        ("launcher_name", "Luminants".into()),
        ("launcher_version", env!("CARGO_PKG_VERSION").into()),
        ("classpath", cp),
        ("resolution_width", s.width.to_string()),
        ("resolution_height", s.height.to_string()),
    ]);
    let redact_token = vars
        .get("auth_access_token")
        .ok_or("Minecraft session token missing")?
        .clone();
    if redact_token.is_empty() {
        return Err("Minecraft session token missing".into());
    }
    let log = prepare_game_log(&r)?;
    let log = Arc::new(tokio::sync::Mutex::new(tokio::fs::File::from_std(log)));
    let mut command = tokio::process::Command::new(java);
    let mut jvm_args = vec![format!("-Xmx{}M", s.memory_mb)];
    jvm_args.extend(s.jvm_args.iter().cloned());
    jvm_args.extend(engine::substitute(&plan.jvm, &vars)?);
    if jvm_args.iter().any(|arg| arg.contains(&redact_token)) {
        return Err("Refusing to write an authentication credential in Java JVM options".into());
    }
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
        .arg(s.height.to_string());
    if s.fullscreen {
        command.arg("--fullscreen");
    }
    command
        .kill_on_drop(true)
        .stdin(std::process::Stdio::null())
        .stdout(std::process::Stdio::piped())
        .stderr(std::process::Stdio::piped());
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
    let mut child = command.spawn().map_err(|_| "Could not start Java")?;
    let stdout = child.stdout.take().ok_or("Could not capture game output")?;
    let stderr = child.stderr.take().ok_or("Could not capture game errors")?;
    let out = tokio::spawn(capture_game_stream(
        stdout,
        log.clone(),
        redact_token.clone(),
        "stdout: ",
    ));
    let err = tokio::spawn(capture_game_stream(
        stderr,
        log.clone(),
        redact_token,
        "stderr: ",
    ));
    update(app, c, "RUNNING", None);
    if s.close_on_launch {
        if let Some(w) = app.get_webview_window("main") {
            let _ = w.hide();
        }
    }
    let status = child.wait().await;
    let logs = out.await;
    let errors = err.await;
    let sync = log.lock().await.sync_all().await;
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
    if !status.success() {
        return Err(format!("Minecraft exited with status {status}"));
    }
    Ok(())
}
#[tauri::command]
fn launch_minecraft(app: AppHandle, c: State<'_, Shared>) -> Res<LauncherState> {
    if lock(&c).session.is_none() {
        return Err("Sign in with a Minecraft account first".into());
    }
    if c.auth_busy.load(Ordering::SeqCst) {
        return Err("Microsoft authentication is in progress".into());
    }
    if c.busy.swap(true, Ordering::SeqCst) {
        return Err("Launcher is busy".into());
    }
    if c.auth_busy.load(Ordering::SeqCst) {
        c.busy.store(false, Ordering::SeqCst);
        return Err("Microsoft authentication is in progress".into());
    }
    let c = c.inner().clone();
    update(&app, &c, "LAUNCHING", None);
    let state = snapshot(&c);
    tauri::async_runtime::spawn(async move {
        match launch(&app, &c).await {
            Ok(()) => update(&app, &c, "READY", None),
            Err(e) => update(&app, &c, "ERROR", Some(e)),
        }
        c.busy.store(false, Ordering::SeqCst);
    });
    Ok(state)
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
fn main() {
    let raw = std::env::var("LUMINANTS_DATA").unwrap_or_else(|_| {
        eprintln!("LUMINANTS_DATA must contain the manifest URL");
        std::process::exit(2);
    });
    let url = manifest::validate_url(&raw, cfg!(debug_assertions)).unwrap_or_else(|error| {
        eprintln!("Invalid LUMINANTS_DATA: {error}");
        std::process::exit(2);
    });
    if !(cfg!(debug_assertions) && manifest::loopback(&url)) && !manifest::has_embedded_keys() {
        eprintln!("Missing embedded manifest verification key");
        std::process::exit(2);
    }
    tauri::Builder::default()
        .plugin(tauri_plugin_dialog::init())
        .plugin(tauri_plugin_opener::init())
        .setup(move |app| {
            let config = app.path().app_config_dir()?.join("settings.json");
            let trust_path = app.path().app_config_dir()?.join("manifest-trust.json");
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
            };
            let settings = read_json::<Settings>(&config)
                .filter(|s| validate_settings(s).is_ok())
                .unwrap_or(defaults);
            let state = LauncherState {
                status: "CHECKING".into(),
                progress: None,
                paused_operation: None,
                settings,
                account: None,
                account_warning: None,
                error: None,
                installed_mods: vec![],
            };
            app.manage(Arc::new(Core {
                inner: Mutex::new(Inner {
                    state,
                    manifest: None,
                    background: None,
                    plan: None,
                    resume_plan: None,
                    checkpoint: None,
                    session: None,
                }),
                client: download::client().map_err(std::io::Error::other)?,
                url,
                config,
                trust_path,
                cancel: AtomicBool::new(false),
                busy: AtomicBool::new(false),
                auth_busy: AtomicBool::new(false),
                checkpoint_io: Mutex::new(None),
                transfer_meter: Mutex::new(TransferMeter::default()),
            }));
            Ok(())
        })
        .invoke_handler(tauri::generate_handler![
            initialize_launcher,
            get_launcher_state,
            get_verified_background,
            start_installation,
            repair_installation,
            pause_download,
            cancel_download,
            launch_minecraft,
            login_microsoft,
            logout_microsoft,
            get_settings,
            save_settings,
            choose_installation_dir,
            import_resource_pack,
            clear_download_cache,
            get_installation_usage,
            open_installation_directory,
            open_game_logs_directory
        ])
        .run(tauri::generate_context!())
        .expect("Launcher failed");
}
#[cfg(test)]
mod settings_tests {
    use super::*;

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
    fn game_log_scrubs_credentials() {
        let token = "secret-game-token-123";
        let log = redact_game_line(b"java --accessToken secret-game-token-123\n", token);
        assert!(!log.contains(token));
        assert!(log.contains("[REDACTED]"));
        assert!(!redact_game_line(b"any content", "").contains("any content"));
    }
    #[test]
    fn java_argfile_preserves_spaces_and_backslashes_without_token() {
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
            "appearance": {"background": {"url": "https://example.invalid/bg", "sha256": "a".repeat(64)}},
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
            },
            account: None,
            account_warning: None,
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
