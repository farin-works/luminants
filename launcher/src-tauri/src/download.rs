use crate::manifest::{validate_url, Res};
use sha1::Sha1;
use sha2::{Digest, Sha256, Sha512};
use std::{
    path::{Component, Path, PathBuf},
    sync::atomic::{AtomicBool, Ordering},
};
use tokio::io::{AsyncReadExt, AsyncWriteExt};
fn is_link(meta: &std::fs::Metadata) -> bool {
    if meta.file_type().is_symlink() {
        return true;
    }
    #[cfg(windows)]
    {
        use std::os::windows::fs::MetadataExt;
        if meta.file_attributes() & 0x400 != 0 {
            return true;
        }
    }
    false
}
fn check_component(path: &Path) -> Res<()> {
    match std::fs::symlink_metadata(path) {
        Ok(m) if is_link(&m) => Err(format!(
            "Symlink or reparse point in managed path: {}",
            path.display()
        )),
        Ok(_) => Ok(()),
        Err(e) if e.kind() == std::io::ErrorKind::NotFound => Ok(()),
        Err(e) => Err(format!(
            "Could not inspect managed path {}: {e}",
            path.display()
        )),
    }
}
pub(crate) fn check_root(root: &Path) -> Res<()> {
    if !root.is_absolute() || root.components().any(|c| matches!(c, Component::ParentDir)) {
        return Err("Installation root must be absolute without traversal".into());
    }
    // Inspect ancestors too: a non-symlink leaf may still be reached through a symlink.
    let mut ancestors: Vec<_> = root.ancestors().collect();
    ancestors.reverse();
    for p in ancestors {
        check_component(p)?;
    }
    if let Ok(m) = std::fs::symlink_metadata(root) {
        if !m.is_dir() {
            return Err("Installation root must be a directory".into());
        }
    }
    Ok(())
}
pub fn safe_join(root: &Path, relative: &str) -> Res<PathBuf> {
    check_component(root)?;
    if relative
        .split('/')
        .any(|p| p.is_empty() || p == "." || p == ".." || p.ends_with('.') || p.ends_with(' '))
        || relative.contains('\\')
        || relative.contains(':')
    {
        return Err("Unsafe relative path".into());
    }
    let mut out = root.to_path_buf();
    for c in Path::new(relative).components() {
        match c {
            Component::Normal(p) => {
                #[cfg(windows)]
                {
                    let base = p
                        .to_string_lossy()
                        .split('.')
                        .next()
                        .unwrap_or("")
                        .to_ascii_uppercase();
                    if matches!(
                        base.as_str(),
                        "CON"
                            | "PRN"
                            | "AUX"
                            | "NUL"
                            | "COM1"
                            | "COM2"
                            | "COM3"
                            | "COM4"
                            | "COM5"
                            | "COM6"
                            | "COM7"
                            | "COM8"
                            | "COM9"
                            | "LPT1"
                            | "LPT2"
                            | "LPT3"
                            | "LPT4"
                            | "LPT5"
                            | "LPT6"
                            | "LPT7"
                            | "LPT8"
                            | "LPT9"
                    ) {
                        return Err("Reserved Windows path".into());
                    }
                }
                out.push(p);
                check_component(&out)?;
            }
            _ => return Err("Unsafe relative path".into()),
        }
    }
    Ok(out)
}
fn redirect_allowed(previous: &[reqwest::Url], target: &reqwest::Url) -> bool {
    if previous.len() >= 8
        || !target.username().is_empty()
        || target.password().is_some()
        || target.fragment().is_some()
    {
        return false;
    }
    let Some(source) = previous.last() else {
        return false;
    };
    let https = target.scheme() == "https";
    let debug_loopback =
        cfg!(debug_assertions) && target.scheme() == "http" && crate::manifest::loopback(target);
    if !https && !debug_loopback {
        return false;
    }
    if source.origin() == target.origin() {
        return true;
    }
    // Temurin packages are served by GitHub release assets. This exception is
    // narrowly scoped to that upstream release path and exact CDN hostnames.
    https
        && source.scheme() == "https"
        && source.host_str() == Some("github.com")
        && source.port_or_known_default() == Some(443)
        && source
            .path()
            .starts_with("/adoptium/temurin25-binaries/releases/download/")
        && matches!(
            target.host_str(),
            Some("release-assets.githubusercontent.com" | "objects.githubusercontent.com")
        )
        && target.port_or_known_default() == Some(443)
}
pub fn client() -> Res<reqwest::Client> {
    reqwest::Client::builder()
        .redirect(reqwest::redirect::Policy::custom(|a| {
            if redirect_allowed(a.previous(), a.url()) {
                a.follow()
            } else {
                a.error("Unapproved download redirect")
            }
        }))
        .connect_timeout(std::time::Duration::from_secs(15))
        .timeout(std::time::Duration::from_secs(180))
        .user_agent("LuminantsLauncher/0.1")
        .build()
        .map_err(|e| e.to_string())
}
enum Hash {
    H1(Sha1),
    H256(Sha256),
    H512(Sha512),
}
impl Hash {
    fn new(s: &str) -> Res<Self> {
        if !s.bytes().all(|b| b.is_ascii_hexdigit()) {
            return Err("Invalid digest".into());
        }
        match s.len() {
            40 => Ok(Self::H1(Sha1::new())),
            64 => Ok(Self::H256(Sha256::new())),
            128 => Ok(Self::H512(Sha512::new())),
            _ => Err("Unsupported digest".into()),
        }
    }
    fn update(&mut self, b: &[u8]) {
        match self {
            Self::H1(h) => h.update(b),
            Self::H256(h) => h.update(b),
            Self::H512(h) => h.update(b),
        }
    }
    fn finish(self) -> String {
        match self {
            Self::H1(h) => hex::encode(h.finalize()),
            Self::H256(h) => hex::encode(h.finalize()),
            Self::H512(h) => hex::encode(h.finalize()),
        }
    }
}
pub async fn verified(path: &Path, expected: &str, size: Option<u64>) -> bool {
    let Ok(meta) = tokio::fs::symlink_metadata(path).await else {
        return false;
    };
    if !meta.is_file() || size.is_some_and(|s| s != meta.len()) {
        return false;
    }
    let Ok(mut file) = tokio::fs::File::open(path).await else {
        return false;
    };
    let Ok(mut h) = Hash::new(expected) else {
        return false;
    };
    let mut buf = vec![0; 65536];
    let mut total = 0;
    loop {
        match file.read(&mut buf).await {
            Ok(0) => break,
            Ok(n) => {
                total += n as u64;
                h.update(&buf[..n])
            }
            Err(_) => return false,
        }
    }
    size.is_none_or(|s| s == total) && h.finish().eq_ignore_ascii_case(expected)
}
async fn get_inner(
    c: &reqwest::Client,
    url: &str,
    debug: bool,
    limit: u64,
    cancel: Option<&AtomicBool>,
) -> Res<Vec<u8>> {
    validate_url(url, debug)?;
    let request = c.get(url).send();
    let mut r = match cancel {
        Some(flag) => cancellable(flag, request).await?,
        None => request.await,
    }
    .map_err(|e| e.to_string())?
    .error_for_status()
    .map_err(|e| e.to_string())?;
    let mut data = Vec::new();
    loop {
        let chunk = match cancel {
            Some(flag) => cancellable(flag, r.chunk()).await?,
            None => r.chunk().await,
        }
        .map_err(|e| e.to_string())?;
        let Some(b) = chunk else { break };
        if data.len() as u64 + b.len() as u64 > limit {
            return Err("Metadata too large".into());
        }
        data.extend_from_slice(&b)
    }
    Ok(data)
}
pub async fn get(c: &reqwest::Client, url: &str, debug: bool, limit: u64) -> Res<Vec<u8>> {
    get_inner(c, url, debug, limit, None).await
}
pub(crate) async fn get_cancellable(
    c: &reqwest::Client,
    url: &str,
    debug: bool,
    limit: u64,
    cancel: &AtomicBool,
) -> Res<Vec<u8>> {
    get_inner(c, url, debug, limit, Some(cancel)).await
}
pub(crate) async fn cancellable<T>(
    cancel: &AtomicBool,
    future: impl std::future::Future<Output = T>,
) -> Res<T> {
    let mut future = std::pin::pin!(future);
    loop {
        if cancel.load(Ordering::Relaxed) {
            return Err("Cancelled".into());
        }
        if let Ok(value) =
            tokio::time::timeout(std::time::Duration::from_millis(50), &mut future).await
        {
            return Ok(value);
        }
    }
}
// Cache identity is content-addressed. Partial identity additionally binds the
// original and final URLs and a strong entity tag, not merely the filename.
#[derive(serde::Serialize, serde::Deserialize)]
struct Partial {
    url: String,
    final_url: String,
    etag: String,
}
fn url_key(url: &str) -> String {
    hex::encode(Sha256::digest(url.as_bytes()))
}
fn strong_etag(value: &str) -> bool {
    value.len() >= 2
        && value.starts_with('"')
        && value.ends_with('"')
        && value.as_bytes()[1..value.len() - 1]
            .iter()
            .all(|b| *b == 0x21 || (0x23..=0x7e).contains(b))
}
fn remove_regular(path: &Path) -> Res<()> {
    match std::fs::symlink_metadata(path) {
        Ok(m) if m.is_file() => std::fs::remove_file(path).map_err(|e| e.to_string()),
        Ok(_) => Err(format!("Unsafe cache entry: {}", path.display())),
        Err(e) if e.kind() == std::io::ErrorKind::NotFound => Ok(()),
        Err(e) => Err(e.to_string()),
    }
}
fn partial_state(part: &Path, meta: &Path, url: &str, size: Option<u64>) -> Option<(u64, Partial)> {
    let length = std::fs::symlink_metadata(part)
        .ok()
        .filter(|m| m.is_file())?
        .len();
    let m = std::fs::symlink_metadata(meta)
        .ok()
        .filter(|m| m.is_file() && m.len() <= 8192)?;
    if length == 0 || length >= size? || m.len() == 0 {
        return None;
    }
    let state: Partial = serde_json::from_slice(&std::fs::read(meta).ok()?).ok()?;
    if state.url == url_key(url) && strong_etag(&state.etag) {
        Some((length, state))
    } else {
        None
    }
}
// An incomplete download is reusable only when it has a saved strong HTTP
// validator, an expected length and a matching content-addressed cache key.
// Resuming still requires an exact Content-Range/ETag response and a full hash.
pub(crate) fn resumable_partial(cache: &Path, url: &str, hash: &str, size: Option<u64>) -> bool {
    let Ok(key) = cache_key(hash, size) else {
        return false;
    };
    let (Ok(part), Ok(meta)) = (
        safe_join(cache, &format!("{key}.part")),
        safe_join(cache, &format!("{key}.json")),
    ) else {
        return false;
    };
    partial_state(&part, &meta, url, size).is_some()
}
fn save_partial(meta: &Path, state: &Partial) -> Res<()> {
    use std::io::Write;
    let mut tmp = tempfile::NamedTempFile::new_in(meta.parent().ok_or("Missing cache parent")?)
        .map_err(|e| e.to_string())?;
    tmp.write_all(&serde_json::to_vec(state).map_err(|e| e.to_string())?)
        .map_err(|e| e.to_string())?;
    tmp.as_file().sync_all().map_err(|e| e.to_string())?;
    tmp.persist(meta).map_err(|e| e.to_string())?;
    Ok(())
}
fn exact_range(raw: &str, offset: u64, size: u64) -> bool {
    size > offset && raw == format!("bytes {offset}-{}/{size}", size - 1)
}
fn retryable_status(status: reqwest::StatusCode) -> bool {
    status.is_server_error() || matches!(status.as_u16(), 408 | 429)
}
pub(crate) fn cache_key(hash: &str, size: Option<u64>) -> Res<String> {
    Hash::new(hash)?;
    Ok(format!(
        "{}-{}",
        hash.to_ascii_lowercase(),
        size.map(|n| n.to_string())
            .unwrap_or_else(|| "unknown".into())
    ))
}
// Copy rather than hard-link: the installed game can modify its own files.
async fn copy_verified(
    source: &Path,
    dest: &Path,
    hash: &str,
    size: Option<u64>,
    cancel: &AtomicBool,
) -> Res<()> {
    let parent = dest.parent().ok_or("Missing parent directory")?;
    tokio::fs::create_dir_all(parent)
        .await
        .map_err(|e| e.to_string())?;
    let tmp = tempfile::NamedTempFile::new_in(parent).map_err(|e| e.to_string())?;
    let mut input = tokio::fs::File::open(source)
        .await
        .map_err(|e| e.to_string())?;
    let mut output = tokio::fs::File::from_std(tmp.reopen().map_err(|e| e.to_string())?);
    let mut h = Hash::new(hash)?;
    let mut buf = vec![0; 65536];
    let mut total = 0u64;
    loop {
        let n = cancellable(cancel, input.read(&mut buf))
            .await?
            .map_err(|e| e.to_string())?;
        if n == 0 {
            break;
        }
        total += n as u64;
        if total > size.unwrap_or(2 * 1024 * 1024 * 1024) {
            return Err("Artifact exceeds declared size".into());
        }
        h.update(&buf[..n]);
        output
            .write_all(&buf[..n])
            .await
            .map_err(|e| e.to_string())?;
    }
    if size.is_some_and(|n| n != total) || !h.finish().eq_ignore_ascii_case(hash) {
        return Err("Cache integrity mismatch".into());
    }
    output.sync_all().await.map_err(|e| e.to_string())?;
    drop(output);
    if cancel.load(Ordering::Relaxed) {
        return Err("Cancelled".into());
    }
    tmp.persist(dest).map_err(|e| e.to_string())?;
    Ok(())
}
// The caller serializes transfers for the same content key.
// Keep the source, integrity pin, destination/cache and cancellation explicit.
#[allow(clippy::too_many_arguments)]
pub(crate) async fn fetch_cached_with_stats(
    c: &reqwest::Client,
    url: &str,
    dest: &Path,
    cache: &Path,
    hash: &str,
    size: Option<u64>,
    debug: bool,
    cancel: &AtomicBool,
    mut progress: impl FnMut(u64, u64),
) -> Res<()> {
    // The processed byte count can jump when an already-verified cache entry
    // is reused. Only bytes actually received in HTTP bodies contribute to
    // the network counter, including retransmissions after a failed attempt.
    let mut network_bytes = 0u64;
    validate_url(url, debug)?;
    let key = cache_key(hash, size)?;
    if cancellable(cancel, verified(dest, hash, size)).await? {
        return Ok(());
    }
    std::fs::create_dir_all(cache).map_err(|e| e.to_string())?;
    let complete = safe_join(cache, &format!("{key}.blob"))?;
    let part = safe_join(cache, &format!("{key}.part"))?;
    let meta = safe_join(cache, &format!("{key}.json"))?;
    if !cancellable(cancel, verified(&complete, hash, size)).await? {
        remove_regular(&complete)?;
        for attempt in 0..3 {
            if cancel.load(Ordering::Relaxed) {
                return Err("Cancelled".into());
            }
            // A completed part may survive interruption just before publication.
            if cancellable(cancel, verified(&part, hash, size)).await? {
                std::fs::rename(&part, &complete).map_err(|e| e.to_string())?;
                remove_regular(&meta)?;
                break;
            }
            let state = partial_state(&part, &meta, url, size);
            let offset = state.as_ref().map_or(0, |s| s.0);
            if state.is_none() {
                remove_regular(&meta)?;
                remove_regular(&part)?;
            }
            progress(offset, network_bytes);
            let mut request = c
                .get(url)
                .header(reqwest::header::ACCEPT_ENCODING, "identity");
            if let Some((n, state)) = &state {
                request = request
                    .header(reqwest::header::RANGE, format!("bytes={n}-"))
                    .header(reqwest::header::IF_RANGE, &state.etag);
            }
            let response = cancellable(cancel, request.send()).await?;
            let result: Res<()> = async {
                let mut r = response.map_err(|e| e.to_string())?;
                let status = r.status();
                let etag = r
                    .headers()
                    .get(reqwest::header::ETAG)
                    .and_then(|v| v.to_str().ok())
                    .filter(|v| strong_etag(v))
                    .map(str::to_owned);
                let final_url = url_key(r.url().as_str());
                let encoding_ok = r
                    .headers()
                    .get(reqwest::header::CONTENT_ENCODING)
                    .is_none_or(|v| v.as_bytes().eq_ignore_ascii_case(b"identity"));
                if !encoding_ok {
                    return Err("Unexpected content encoding".into());
                }
                let append = status == reqwest::StatusCode::PARTIAL_CONTENT;
                if append {
                    let valid = state.as_ref().is_some_and(|(n, s)| {
                        s.final_url == final_url
                            && etag.as_deref() == Some(&s.etag)
                            && size.is_some_and(|size| {
                                r.headers()
                                    .get(reqwest::header::CONTENT_RANGE)
                                    .and_then(|v| v.to_str().ok())
                                    .is_some_and(|v| exact_range(v, *n, size))
                            })
                            && r.content_length()
                                .is_none_or(|length| Some(length) == size.map(|size| size - *n))
                    });
                    if !valid {
                        remove_regular(&meta)?;
                        remove_regular(&part)?;
                        return Err("Invalid resume response".into());
                    }
                } else if status == reqwest::StatusCode::OK {
                    remove_regular(&meta)?;
                    remove_regular(&part)?;
                    if size.zip(r.content_length()).is_some_and(|(a, b)| a != b) {
                        return Err("Artifact content length mismatch".into());
                    }
                } else {
                    if status == reqwest::StatusCode::RANGE_NOT_SATISFIABLE {
                        remove_regular(&meta)?;
                        remove_regular(&part)?;
                    } else if !retryable_status(status) {
                        return Err(format!("Permanent HTTP status {status}"));
                    }
                    return Err(format!("HTTP status {status}"));
                }
                let mut f = tokio::fs::OpenOptions::new()
                    .write(true)
                    .append(append)
                    .create_new(!append)
                    .open(&part)
                    .await
                    .map_err(|e| e.to_string())?;
                if !append {
                    if let (Some(etag), Some(_)) = (etag, size) {
                        save_partial(
                            &meta,
                            &Partial {
                                url: url_key(url),
                                final_url,
                                etag,
                            },
                        )?;
                    }
                    progress(0, network_bytes);
                }
                let mut n = if append { offset } else { 0 };
                let transfer: Res<()> = async {
                    while let Some(b) = cancellable(cancel, r.chunk())
                        .await?
                        .map_err(|e| e.to_string())?
                    {
                        n += b.len() as u64;
                        if n > size.unwrap_or(2 * 1024 * 1024 * 1024) {
                            return Err("Artifact exceeds declared size".into());
                        }
                        f.write_all(&b).await.map_err(|e| e.to_string())?;
                        f.flush().await.map_err(|e| e.to_string())?;
                        network_bytes = network_bytes.saturating_add(b.len() as u64);
                        progress(n, network_bytes);
                    }
                    f.sync_all().await.map_err(|e| e.to_string())?;
                    Ok(())
                }
                .await;
                drop(f);
                if let Err(e) = transfer {
                    if e == "Artifact exceeds declared size"
                        || partial_state(&part, &meta, url, size).is_none()
                    {
                        remove_regular(&meta)?;
                        remove_regular(&part)?;
                    }
                    return Err(e);
                }
                if !cancellable(cancel, verified(&part, hash, size)).await? {
                    // A short body with a valid strong validator can resume; a full
                    // bad digest must never be reused as a prefix.
                    if partial_state(&part, &meta, url, size).is_none() {
                        remove_regular(&meta)?;
                        remove_regular(&part)?;
                    }
                    return Err("Artifact hash or size mismatch".into());
                }
                std::fs::rename(&part, &complete).map_err(|e| e.to_string())?;
                remove_regular(&meta)?;
                Ok(())
            }
            .await;
            match result {
                Ok(()) => break,
                Err(e) => {
                    if cancel.load(Ordering::Relaxed) {
                        return Err("Cancelled".into());
                    }
                    if e.starts_with("Permanent HTTP status") {
                        return Err(e);
                    }
                    if attempt == 2 {
                        return Err(e);
                    }
                }
            }
            cancellable(
                cancel,
                tokio::time::sleep(std::time::Duration::from_millis(400 * (1 << attempt))),
            )
            .await?;
        }
    }
    copy_verified(&complete, dest, hash, size, cancel).await?;
    progress(
        size.unwrap_or_else(|| std::fs::metadata(&complete).map_or(0, |m| m.len())),
        network_bytes,
    );
    Ok(())
}
#[cfg(test)]
#[allow(clippy::too_many_arguments)]
pub(crate) async fn fetch_cached(
    c: &reqwest::Client,
    url: &str,
    dest: &Path,
    cache: &Path,
    hash: &str,
    size: Option<u64>,
    debug: bool,
    cancel: &AtomicBool,
    mut progress: impl FnMut(u64),
) -> Res<()> {
    fetch_cached_with_stats(c, url, dest, cache, hash, size, debug, cancel, |n, _| {
        progress(n);
    })
    .await
}
// Preserve the existing runtime downloader API; forward the explicit pin and cancellation.
#[allow(clippy::too_many_arguments)]
pub async fn fetch(
    c: &reqwest::Client,
    url: &str,
    dest: &Path,
    hash: &str,
    size: Option<u64>,
    debug: bool,
    cancel: &AtomicBool,
    mut progress: impl FnMut(u64, u64),
) -> Res<()> {
    // Java/runtime callers keep the existing API; their cache is local to the destination.
    let parent = dest.parent().ok_or("Missing parent directory")?;
    let cache = safe_join(parent, "artifacts")?;
    let mut last = None::<std::time::Instant>;
    let mut latest = 0;
    let mut total_network = 0;
    let result = fetch_cached_with_stats(
        c,
        url,
        dest,
        &cache,
        hash,
        size,
        debug,
        cancel,
        |n, network| {
            latest = n;
            total_network = network;
            if last.is_none_or(|t| t.elapsed() >= std::time::Duration::from_millis(100)) {
                last = Some(std::time::Instant::now());
                progress(n, network);
            }
        },
    )
    .await;
    if result.is_ok() {
        progress(
            size.unwrap_or_else(|| std::fs::metadata(dest).map_or(latest, |m| m.len())),
            total_network,
        );
    }
    result
}
#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn redirects_stay_on_origin_except_temurin_release_assets() {
        let url = |s: &str| reqwest::Url::parse(s).unwrap();
        let approved = url("https://cdn.modrinth.com/file");
        assert!(redirect_allowed(
            std::slice::from_ref(&approved),
            &url("https://cdn.modrinth.com/new")
        ));
        assert!(!redirect_allowed(
            std::slice::from_ref(&approved),
            &url("https://example.invalid/file")
        ));
        assert!(!redirect_allowed(
            std::slice::from_ref(&approved),
            &url("https://cdn.modrinth.com:444/new")
        ));
        assert!(!redirect_allowed(
            &[approved],
            &url("http://cdn.modrinth.com/new")
        ));
        let release = url(
            "https://github.com/adoptium/temurin25-binaries/releases/download/jdk-25/jre.tar.gz",
        );
        assert!(redirect_allowed(
            &[release],
            &url("https://release-assets.githubusercontent.com/file")
        ));
        assert!(!redirect_allowed(
            &[url(
                "https://github.com/other/project/releases/download/v1/file"
            )],
            &url("https://release-assets.githubusercontent.com/file")
        ));
    }
    #[test]
    fn traversal() {
        assert!(safe_join(Path::new("/tmp"), "a/../../b").is_err());
        assert!(safe_join(Path::new("/tmp"), "C:\\a").is_err());
        assert!(safe_join(Path::new("/tmp"), "a/b").is_ok());
    }
    #[test]
    fn pending_operation_cancels() {
        let cancel = AtomicBool::new(false);
        {
            let flag = &cancel;
            std::thread::scope(|scope| {
                scope.spawn(move || {
                    std::thread::sleep(std::time::Duration::from_millis(100));
                    flag.store(true, Ordering::Relaxed);
                });
                let started = std::time::Instant::now();
                let result = tauri::async_runtime::block_on(cancellable(
                    &cancel,
                    std::future::pending::<()>(),
                ));
                assert_eq!(result.unwrap_err(), "Cancelled");
                assert!(started.elapsed() < std::time::Duration::from_secs(2));
            });
        }
    }
    #[test]
    fn verified_local_fixture() {
        let dir = tempfile::tempdir().unwrap();
        let path = dir.path().join("fixture");
        let bytes = b"synthetic launcher artifact";
        std::fs::write(&path, bytes).unwrap();
        let expected = hex::encode(Sha256::digest(bytes));
        tauri::async_runtime::block_on(async {
            assert!(verified(&path, &expected, Some(bytes.len() as u64)).await);
            assert!(!verified(&path, &expected, Some(0)).await);
            std::fs::write(&path, b"modified").unwrap();
            assert!(!verified(&path, &expected, None).await);
        });
    }

    fn request(listener: &std::net::TcpListener) -> (std::net::TcpStream, String) {
        use std::io::Read;
        let deadline = std::time::Instant::now() + std::time::Duration::from_secs(8);
        let mut conn = loop {
            match listener.accept() {
                Ok((conn, _)) => break conn,
                Err(e)
                    if e.kind() == std::io::ErrorKind::WouldBlock
                        && std::time::Instant::now() < deadline =>
                {
                    std::thread::sleep(std::time::Duration::from_millis(5))
                }
                Err(e) => panic!("Fixture accept failed: {e}"),
            }
        };
        conn.set_nonblocking(false).unwrap();
        conn.set_read_timeout(Some(std::time::Duration::from_secs(5)))
            .unwrap();
        let mut req = Vec::new();
        while !req.ends_with(b"\r\n\r\n") {
            let mut byte = [0];
            conn.read_exact(&mut byte).unwrap();
            req.push(byte[0]);
            assert!(req.len() < 16384);
        }
        (conn, String::from_utf8(req).unwrap().to_ascii_lowercase())
    }
    #[test]
    fn resume_after_interruption_or_cancel_and_reuse_verified_cache() {
        use std::io::Write;
        for cancelled in [false, true] {
            let dir = tempfile::tempdir().unwrap();
            let cache = dir.path().join("cache");
            let dest = dir.path().join("installed");
            std::fs::write(&dest, b"previous").unwrap();
            let data = b"abcdefghij";
            let hash = hex::encode(Sha256::digest(data));
            let listener = std::net::TcpListener::bind("127.0.0.1:0").unwrap();
            listener.set_nonblocking(true).unwrap();
            let url = format!("http://{}/fixture", listener.local_addr().unwrap());
            let server = std::thread::spawn(move || {
                let (mut conn, req) = request(&listener);
                assert!(!req.contains("range:"));
                conn.write_all(b"HTTP/1.1 200 OK\r\nContent-Length: 10\r\nETag: \"v1\"\r\nConnection: close\r\n\r\nabcde").unwrap();
                conn.flush().unwrap();
                // Allow the client to consume the prefix before simulating EOF.
                std::thread::sleep(std::time::Duration::from_millis(180));
                drop(conn);
                let (mut conn, req) = request(&listener);
                assert!(req.contains("range: bytes=5-\r\n"), "{req}");
                assert!(req.contains("if-range: \"v1\"\r\n"), "{req}");
                conn.write_all(b"HTTP/1.1 206 Partial Content\r\nContent-Length: 5\r\nContent-Range: bytes 5-9/10\r\nETag: \"v1\"\r\nConnection: close\r\n\r\nfghij").unwrap();
            });
            let cancel = AtomicBool::new(false);
            tauri::async_runtime::block_on(async {
                let c = client().unwrap();
                let result = fetch_cached(
                    &c,
                    &url,
                    &dest,
                    &cache,
                    &hash,
                    Some(10),
                    true,
                    &cancel,
                    |n| {
                        if cancelled && n == 5 {
                            cancel.store(true, Ordering::Relaxed);
                        }
                    },
                )
                .await;
                if cancelled {
                    assert_eq!(result.unwrap_err(), "Cancelled");
                    assert_eq!(std::fs::read(&dest).unwrap(), b"previous");
                    let key = cache_key(&hash, Some(10)).unwrap();
                    assert_eq!(
                        std::fs::read(cache.join(format!("{key}.part"))).unwrap(),
                        b"abcde"
                    );
                    cancel.store(false, Ordering::Relaxed);
                    fetch_cached(
                        &c,
                        &url,
                        &dest,
                        &cache,
                        &hash,
                        Some(10),
                        true,
                        &cancel,
                        |_| {},
                    )
                    .await
                    .unwrap();
                } else {
                    result.unwrap();
                }
                assert_eq!(std::fs::read(&dest).unwrap(), data);
                // Installed content is not hard-linked to the cache.
                std::fs::write(&dest, b"changed").unwrap();
                let another = dir.path().join("another");
                fetch_cached(
                    &c,
                    &url,
                    &another,
                    &cache,
                    &hash,
                    Some(10),
                    true,
                    &cancel,
                    |_| {},
                )
                .await
                .unwrap();
                assert_eq!(std::fs::read(another).unwrap(), data);
            });
            server.join().unwrap();
        }
    }
    #[test]
    fn rejected_resume_restarts_without_appending() {
        use std::io::Write;
        for invalid in ["changed-etag", "bad-range", "ignored-range"] {
            let dir = tempfile::tempdir().unwrap();
            let cache = dir.path().join("cache");
            std::fs::create_dir(&cache).unwrap();
            let listener = std::net::TcpListener::bind("127.0.0.1:0").unwrap();
            listener.set_nonblocking(true).unwrap();
            let url = format!("http://{}/fixture", listener.local_addr().unwrap());
            let hash = hex::encode(Sha256::digest(b"abcdefghij"));
            let key = cache_key(&hash, Some(10)).unwrap();
            std::fs::write(cache.join(format!("{key}.part")), b"abcde").unwrap();
            save_partial(
                &cache.join(format!("{key}.json")),
                &Partial {
                    url: url_key(&url),
                    final_url: url_key(&url),
                    etag: "\"old\"".into(),
                },
            )
            .unwrap();
            let server = std::thread::spawn(move || {
                let (mut conn, req) = request(&listener);
                assert!(req.contains("range: bytes=5-\r\n"));
                if invalid == "ignored-range" {
                    conn.write_all(b"HTTP/1.1 200 OK\r\nContent-Length: 10\r\nETag: \"new\"\r\nConnection: close\r\n\r\nabcdefghij").unwrap();
                    return;
                }
                let (range, tag) = if invalid == "bad-range" {
                    ("bytes 4-8/10", "old")
                } else {
                    ("bytes 5-9/10", "new")
                };
                write!(conn, "HTTP/1.1 206 Partial Content\r\nContent-Length: 5\r\nContent-Range: {range}\r\nETag: \"{tag}\"\r\nConnection: close\r\n\r\nfghij").unwrap();
                drop(conn);
                let (mut conn, req) = request(&listener);
                assert!(!req.contains("range:"));
                conn.write_all(
                    b"HTTP/1.1 200 OK\r\nContent-Length: 10\r\nConnection: close\r\n\r\nabcdefghij",
                )
                .unwrap();
            });
            let dest = dir.path().join("installed");
            tauri::async_runtime::block_on(fetch_cached(
                &client().unwrap(),
                &url,
                &dest,
                &cache,
                &hash,
                Some(10),
                true,
                &AtomicBool::new(false),
                |_| {},
            ))
            .unwrap();
            server.join().unwrap();
            assert_eq!(std::fs::read(dest).unwrap(), b"abcdefghij");
        }
    }
    #[test]
    fn new_hash_never_resumes_previous_version() {
        use std::io::Write;
        let dir = tempfile::tempdir().unwrap();
        let cache = dir.path().join("cache");
        std::fs::create_dir(&cache).unwrap();
        let listener = std::net::TcpListener::bind("127.0.0.1:0").unwrap();
        listener.set_nonblocking(true).unwrap();
        let url = format!("http://{}/fixture", listener.local_addr().unwrap());
        let old = cache_key(&hex::encode(Sha256::digest(b"old data")), Some(8)).unwrap();
        std::fs::write(cache.join(format!("{old}.part")), b"old").unwrap();
        save_partial(
            &cache.join(format!("{old}.json")),
            &Partial {
                url: url_key(&url),
                final_url: url_key(&url),
                etag: "\"old\"".into(),
            },
        )
        .unwrap();
        let server = std::thread::spawn(move || {
            let (mut conn, req) = request(&listener);
            assert!(!req.contains("range:"));
            conn.write_all(b"HTTP/1.1 200 OK\r\nContent-Length: 8\r\nETag: \"new\"\r\nConnection: close\r\n\r\nnew data").unwrap();
        });
        let dest = dir.path().join("installed");
        let hash = hex::encode(Sha256::digest(b"new data"));
        tauri::async_runtime::block_on(fetch_cached(
            &client().unwrap(),
            &url,
            &dest,
            &cache,
            &hash,
            Some(8),
            true,
            &AtomicBool::new(false),
            |_| {},
        ))
        .unwrap();
        server.join().unwrap();
        assert_eq!(std::fs::read(dest).unwrap(), b"new data");
    }
    #[test]
    fn downloader_local_fixture_cache_and_cancel() {
        if !cfg!(debug_assertions) {
            return;
        }
        use std::io::{Read, Write};
        let payload = b"synthetic test download";
        let listener = std::net::TcpListener::bind("127.0.0.1:0").unwrap();
        let url = format!("http://{}/fixture", listener.local_addr().unwrap());
        let server = std::thread::spawn(move || {
            let (mut conn, _) = listener.accept().unwrap();
            conn.set_read_timeout(Some(std::time::Duration::from_secs(5)))
                .unwrap();
            let mut request = [0u8; 2048];
            let _ = conn.read(&mut request).unwrap();
            write!(
                conn,
                "HTTP/1.1 200 OK\r\nContent-Length: {}\r\nConnection: close\r\n\r\n",
                payload.len()
            )
            .unwrap();
            conn.write_all(payload).unwrap();
        });
        let dir = tempfile::tempdir().unwrap();
        let dest = dir.path().join("fixture");
        let hash = hex::encode(Sha256::digest(payload));
        let cancel = AtomicBool::new(false);
        tauri::async_runtime::block_on(async {
            let c = client().unwrap();
            let mut first_transfer = None;
            fetch(
                &c,
                &url,
                &dest,
                &hash,
                Some(payload.len() as u64),
                true,
                &cancel,
                |processed, network| first_transfer = Some((processed, network)),
            )
            .await
            .unwrap();
            assert_eq!(std::fs::read(&dest).unwrap(), payload);
            assert_eq!(
                first_transfer,
                Some((payload.len() as u64, payload.len() as u64))
            );
            // Reuse a verified file without contacting the now-closed server.
            let mut reused = None;
            fetch(
                &c,
                &url,
                &dest,
                &hash,
                Some(payload.len() as u64),
                true,
                &cancel,
                |processed, network| reused = Some((processed, network)),
            )
            .await
            .unwrap();
            assert_eq!(reused, Some((payload.len() as u64, 0)));
            let missing = dir.path().join("missing");
            cancel.store(true, Ordering::Relaxed);
            assert_eq!(
                fetch(&c, &url, &missing, &hash, None, true, &cancel, |_, _| {})
                    .await
                    .unwrap_err(),
                "Cancelled"
            );
            assert!(!missing.exists());
        });
        server.join().unwrap();
    }
}
