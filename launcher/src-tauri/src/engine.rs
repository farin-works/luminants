use crate::{
    download::{fetch, get, get_cancellable, safe_join, verified},
    manifest::{
        hash_ok, verify_embedded_pin, Manifest, Res, BUNDLED_JAR, BUNDLED_PATH, BUNDLED_URL,
    },
};
use serde::{Deserialize, Serialize};
use serde_json::Value;
use sha1::{Digest, Sha1};
use std::{
    collections::BTreeMap,
    path::Path,
    sync::atomic::{AtomicBool, Ordering},
};

// Minecraft and third-party mods may echo either the launch credential or
// another credential with a recognizable field name. Scrub before writing the
// diagnostic file: hiding it in React alone would leave a secret on disk.
pub(crate) fn redact_game_output(line: &str, protected_token: &str) -> String {
    let mut safe = if protected_token.is_empty() {
        line.to_owned()
    } else {
        line.replace(protected_token, "[ELY_TOKEN_REDACTED]")
    };
    for (label, allows_space) in [
        ("--accessToken", true),
        ("--clientToken", true),
        ("access_token", false),
        ("refresh_token", false),
        ("accessToken", false),
        ("clientToken", false),
        ("password", false),
    ] {
        safe = redact_named_log_value(&safe, label, allows_space);
    }
    safe = redact_named_log_value(&safe, "Bearer", true);
    safe
}

fn redact_named_log_value(line: &str, key: &str, allows_space: bool) -> String {
    let lower = line.to_ascii_lowercase();
    let needle = key.to_ascii_lowercase();
    let bytes = line.as_bytes();
    let mut result = String::with_capacity(line.len());
    let mut cursor = 0;
    while let Some(relative) = lower[cursor..].find(&needle) {
        let start = cursor + relative;
        let after_key = start + needle.len();
        if start > 0 && (bytes[start - 1].is_ascii_alphanumeric() || bytes[start - 1] == b'_') {
            result.push_str(&line[cursor..after_key]);
            cursor = after_key;
            continue;
        }
        let mut separator = after_key;
        if bytes.get(separator) == Some(&b'"') || bytes.get(separator) == Some(&b'\'') {
            separator += 1; // JSON key closing quote
        }
        while bytes.get(separator).is_some_and(u8::is_ascii_whitespace) {
            separator += 1;
        }
        let has_delimiter = matches!(bytes.get(separator), Some(b':' | b'='));
        if has_delimiter {
            separator += 1;
        } else if !allows_space || separator == after_key {
            result.push_str(&line[cursor..after_key]);
            cursor = after_key;
            continue;
        }
        while bytes.get(separator).is_some_and(u8::is_ascii_whitespace) {
            separator += 1;
        }
        let quote = match bytes.get(separator) {
            Some(b'"' | b'\'') => {
                let quote = bytes[separator];
                separator += 1;
                Some(quote)
            }
            _ => None,
        };
        let value_start = separator;
        // The exact launch token is scrubbed first; keep its established
        // marker instead of treating the marker as another credential.
        const KNOWN_MARKER: &str = "[ELY_TOKEN_REDACTED]";
        if line[value_start..].starts_with(KNOWN_MARKER) {
            result.push_str(&line[cursor..value_start + KNOWN_MARKER.len()]);
            cursor = value_start + KNOWN_MARKER.len();
            continue;
        }
        while let Some(byte) = bytes.get(separator) {
            if quote == Some(*byte)
                || (quote.is_none()
                    && (byte.is_ascii_whitespace()
                        || matches!(byte, b',' | b'}' | b'<' | b'"' | b'\'')))
            {
                break;
            }
            separator += 1;
        }
        if separator == value_start {
            result.push_str(&line[cursor..after_key]);
            cursor = after_key;
            continue;
        }
        result.push_str(&line[cursor..value_start]);
        result.push_str("[REDACTED]");
        cursor = separator;
    }
    result.push_str(&line[cursor..]);
    result
}
#[derive(Clone, Debug, Serialize, Deserialize)]
pub struct Artifact {
    pub path: String,
    pub url: String,
    pub hash: String,
    pub size: Option<u64>,
}
#[derive(Clone, Debug, Serialize, Deserialize)]
pub struct Plan {
    pub revision: String,
    pub artifacts: Vec<Artifact>,
    pub classpath: Vec<String>,
    pub main_class: String,
    pub jvm: Vec<String>,
    pub game: Vec<String>,
    pub asset_index: String,
    pub java: Option<String>,
}
fn str_at<'a>(v: &'a Value, k: &str) -> Res<&'a str> {
    v[k].as_str()
        .ok_or_else(|| format!("Missing metadata: {k}"))
}
fn json(b: &[u8]) -> Res<Value> {
    serde_json::from_slice(b).map_err(|e| e.to_string())
}
fn valid_hash(h: &str) -> bool {
    [40, 64, 128].iter().any(|n| hash_ok(h, *n))
}
fn digest(b: &[u8]) -> String {
    hex::encode(Sha1::digest(b))
}
fn os() -> &'static str {
    if cfg!(windows) {
        "windows"
    } else if cfg!(target_os = "macos") {
        "osx"
    } else {
        "linux"
    }
}
fn allowed(v: &Value) -> bool {
    allowed_on(v, os(), std::env::consts::ARCH)
}
fn allowed_on(v: &Value, platform: &str, arch: &str) -> bool {
    let Some(rules) = v["rules"].as_array() else {
        return true;
    };
    let mut result = false;
    for r in rules {
        let o = &r["os"];
        if let Some(n) = o["name"].as_str() {
            if n != platform {
                continue;
            }
        }
        if let Some(a) = o["arch"].as_str() {
            if a != arch && !(a == "amd64" && arch == "x86_64") {
                continue;
            }
        }
        if o.get("version").is_some() || o.get("versionRange").is_some() {
            continue;
        }
        if let Some(f) = r["features"].as_object() {
            if f.values().any(|v| v.as_bool() == Some(true)) {
                continue;
            }
        }
        result = r["action"] == "allow";
    }
    result
}
fn args(v: &Value) -> Vec<String> {
    let mut a = vec![];
    if let Some(xs) = v.as_array() {
        for x in xs {
            if let Some(s) = x.as_str() {
                a.push(s.into())
            } else if allowed(x) {
                let v = &x["value"];
                if let Some(s) = v.as_str() {
                    a.push(s.into())
                } else if let Some(l) = v.as_array() {
                    a.extend(l.iter().filter_map(|v| v.as_str()).map(str::to_owned))
                }
            }
        }
    }
    a
}
fn upstream_url<'a>(raw: &'a str, host: &str) -> Res<&'a str> {
    let u = crate::manifest::validate_url(raw, false)?;
    if u.host_str() != Some(host) || u.port_or_known_default() != Some(443) {
        return Err(format!("Unexpected upstream host; expected {host}"));
    }
    Ok(raw)
}
fn artifact(v: &Value, path: String) -> Res<Artifact> {
    let hash = str_at(v, "sha1")?;
    if !hash_ok(hash, 40) {
        return Err("Invalid Mojang checksum".into());
    }
    Ok(Artifact {
        path,
        url: str_at(v, "url")?.into(),
        hash: hash.into(),
        size: v["size"].as_u64(),
    })
}
fn native_arch_allowed(name: &str) -> bool {
    native_arch_on(name, std::env::consts::ARCH)
}
fn native_arch_on(name: &str, arch: &str) -> bool {
    let classifier = name.split(':').nth(3).unwrap_or("");
    if classifier.ends_with("-arm64") || classifier.ends_with("-aarch_64") {
        return arch == "aarch64";
    }
    if classifier.ends_with("-x86") {
        return arch == "x86";
    }
    if classifier.ends_with("-x86_64") {
        return arch == "x86_64";
    }
    if classifier.starts_with("natives-") {
        return arch == "x86_64";
    }
    true
}
fn library_key(name: &str) -> String {
    let p: Vec<_> = name.split(':').collect();
    format!(
        "{}:{}:{}",
        p.first().unwrap_or(&""),
        p.get(1).unwrap_or(&""),
        p.get(3).unwrap_or(&"")
    )
}
fn maven(name: &str) -> Res<String> {
    let p: Vec<_> = name.split(':').collect();
    if p.len() != 3 && p.len() != 4 {
        return Err("Invalid Maven coordinate".into());
    }
    if p.iter().any(|s| {
        s.is_empty() || s.contains("..") || s.contains('/') || s.contains('\\') || s.contains('%')
    }) {
        return Err("Unsafe Maven coordinate".into());
    }
    let classifier = p.get(3).map(|s| format!("-{s}")).unwrap_or_default();
    Ok(format!(
        "{}/{}/{}/{}-{}{}.jar",
        p[0].replace('.', "/"),
        p[1],
        p[2],
        p[1],
        p[2],
        classifier
    ))
}
fn add_logging(vanilla: &Value, artifacts: &mut Vec<Artifact>, jvm: &mut Vec<String>) -> Res<()> {
    let config = &vanilla["logging"]["client"];
    if config["type"] != "log4j2-xml" || config["argument"] != "-Dlog4j.configurationFile=${path}" {
        return Err("Unexpected client logging configuration".into());
    }
    let file = &config["file"];
    let id = str_at(file, "id")?;
    if !id.ends_with(".xml")
        || !id
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || matches!(b, b'.' | b'-' | b'_'))
        || id.contains("..")
    {
        return Err("Invalid logging config filename".into());
    }
    upstream_url(str_at(file, "url")?, "piston-data.mojang.com")?;
    artifacts.push(artifact(file, format!("assets/log_configs/{id}"))?);
    jvm.push(format!(
        "-Dlog4j.configurationFile=${{assets_root}}/log_configs/{id}"
    ));
    Ok(())
}
pub async fn resolve(c: &reqwest::Client, m: &Manifest) -> Res<Plan> {
    m.validate()?;
    if !cfg!(target_arch = "x86_64") || !(cfg!(target_os = "linux") || cfg!(windows)) {
        return Err("This launcher supports Linux and Windows x86_64".into());
    }
    let index = json(
        &get(
            c,
            "https://piston-meta.mojang.com/mc/game/version_manifest_v2.json",
            false,
            8_000_000,
        )
        .await?,
    )?;
    let v = index["versions"]
        .as_array()
        .and_then(|x| x.iter().find(|v| v["id"] == m.minecraft.version))
        .ok_or("Minecraft version not found")?;
    let raw = get(
        c,
        upstream_url(str_at(v, "url")?, "piston-meta.mojang.com")?,
        false,
        4_000_000,
    )
    .await?;
    if digest(&raw) != str_at(v, "sha1")? {
        return Err("Version metadata checksum mismatch".into());
    }
    let vanilla = json(&raw)?;
    if vanilla["id"] != m.minecraft.version || vanilla["javaVersion"]["majorVersion"] != 25 {
        return Err("Unexpected Minecraft metadata".into());
    }
    let profile = json(
        &get(
            c,
            &format!(
                "https://meta.fabricmc.net/v2/versions/loader/{}/{}/profile/json",
                m.minecraft.version, m.minecraft.loader_version
            ),
            false,
            4_000_000,
        )
        .await?,
    )?;
    if profile["id"]
        != format!(
            "fabric-loader-{}-{}",
            m.minecraft.loader_version, m.minecraft.version
        )
        || profile["inheritsFrom"] != m.minecraft.version
        || profile["mainClass"] != "net.fabricmc.loader.impl.launch.knot.KnotClient"
    {
        return Err("Invalid Fabric profile".into());
    }
    let mut libs: BTreeMap<String, Artifact> = BTreeMap::new();
    let mut vanilla_order = Vec::new();
    let mut fabric_order = Vec::new();
    for l in vanilla["libraries"]
        .as_array()
        .ok_or("Missing vanilla libraries")?
    {
        if !allowed(l) || !native_arch_allowed(str_at(l, "name")?) {
            continue;
        }
        let a = &l["downloads"]["artifact"];
        if !a.is_null() {
            let path = format!("libraries/{}", str_at(a, "path")?);
            let name = str_at(l, "name")?;
            if str_at(a, "path")? != maven(name)? {
                return Err("Unexpected vanilla library path".into());
            }
            let key = library_key(name);
            if libs.contains_key(&key) {
                return Err("Duplicate vanilla library coordinate".into());
            }
            vanilla_order.push(key.clone());
            upstream_url(str_at(a, "url")?, "libraries.minecraft.net")?;
            libs.insert(key, artifact(a, path)?);
        }
        // Current 26.2 native jars are normal classpath artifacts with OS rules.
    }
    for l in profile["libraries"]
        .as_array()
        .ok_or("Missing Fabric libraries")?
    {
        let name = str_at(l, "name")?;
        let path = maven(name)?;
        let base = str_at(l, "url")?;
        if base != "https://maven.fabricmc.net/" {
            return Err("Unexpected Fabric repository".into());
        }
        let url = format!("{base}{path}");
        let hash = if let Some(h) = l["sha512"].as_str() {
            h.to_owned()
        } else {
            String::from_utf8(get(c, &format!("{url}.sha1"), false, 1024).await?)
                .map_err(|e| e.to_string())?
                .trim()
                .to_owned()
        };
        if !valid_hash(&hash) {
            return Err("Missing Fabric library checksum".into());
        }
        let key = library_key(name);
        if fabric_order.contains(&key) {
            return Err("Duplicate Fabric library coordinate".into());
        }
        fabric_order.push(key.clone());
        libs.insert(
            key,
            Artifact {
                path: format!("libraries/{path}"),
                url,
                hash,
                size: l["size"].as_u64(),
            },
        );
    }
    let mut artifacts: Vec<_> = fabric_order
        .into_iter()
        .chain(vanilla_order)
        .filter_map(|key| libs.remove(&key))
        .collect();
    let mut classpath: Vec<_> = artifacts.iter().map(|a| a.path.clone()).collect();
    let client_path = format!("versions/{0}/{0}.jar", m.minecraft.version);
    upstream_url(
        str_at(&vanilla["downloads"]["client"], "url")?,
        "piston-data.mojang.com",
    )?;
    artifacts.push(artifact(
        &vanilla["downloads"]["client"],
        client_path.clone(),
    )?);
    classpath.push(client_path);
    let ai = &vanilla["assetIndex"];
    let asset_id = str_at(ai, "id")?.to_owned();
    if asset_id.is_empty()
        || !asset_id
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || b == b'-' || b == b'_')
    {
        return Err("Invalid asset index id".into());
    }
    let ai_path = format!("assets/indexes/{asset_id}.json");
    let ai_raw = get(
        c,
        upstream_url(str_at(ai, "url")?, "piston-meta.mojang.com")?,
        false,
        32_000_000,
    )
    .await?;
    if digest(&ai_raw) != str_at(ai, "sha1")? {
        return Err("Asset index checksum mismatch".into());
    }
    artifacts.push(artifact(ai, ai_path)?);
    let assets = json(&ai_raw)?;
    if assets["virtual"] == true || assets["map_to_resources"] == true {
        return Err("Unsupported legacy asset index layout".into());
    }
    let mut unique = BTreeMap::new();
    for obj in assets["objects"]
        .as_object()
        .ok_or("Missing asset objects")?
        .values()
    {
        let h = str_at(obj, "hash")?;
        if !hash_ok(h, 40) {
            return Err("Invalid asset checksum".into());
        }
        let part = &h[..2];
        unique.insert(
            h.to_owned(),
            Artifact {
                path: format!("assets/objects/{part}/{h}"),
                url: format!("https://resources.download.minecraft.net/{part}/{h}"),
                hash: h.into(),
                size: obj["size"].as_u64(),
            },
        );
    }
    artifacts.extend(unique.into_values());
    for a in &m.mods {
        artifacts.push(Artifact {
            path: format!("mods/{}.jar", a.id),
            url: a.url.clone(),
            hash: a.sha512.clone(),
            size: Some(a.size),
        })
    }
    for a in &m.resource_packs.managed {
        artifacts.push(Artifact {
            path: format!("resourcepacks/{}.zip", a.id),
            url: a.url.clone(),
            hash: a.sha512.clone(),
            size: Some(a.size),
        })
    }
    let mut jvm = args(&vanilla["arguments"]["jvm"]);
    jvm.extend(args(&profile["arguments"]["jvm"]));
    add_logging(&vanilla, &mut artifacts, &mut jvm)?;
    let mut game = args(&vanilla["arguments"]["game"]);
    game.extend(args(&profile["arguments"]["game"]));
    Ok(Plan {
        revision: m.revision.clone(),
        artifacts,
        classpath,
        main_class: str_at(&profile, "mainClass")?.into(),
        jvm,
        game,
        asset_index: asset_id,
        java: None,
    })
}
pub async fn ensure_java(
    c: &reqwest::Client,
    root: &Path,
    custom: Option<&str>,
    cancel: &AtomicBool,
    mut progress: impl FnMut(&str, u64, u64, u64),
    mut on_runtime: impl FnMut(&Artifact) -> Res<()>,
) -> Res<String> {
    if cancel.load(Ordering::Relaxed) {
        return Err("Cancelled".into());
    }
    let _lock = installation_lock(root)?;
    check_pending_commit(root)?;
    if let Some(path) = custom {
        crate::download::cancellable(cancel, check_java(path)).await??;
        return Ok(path.into());
    }
    let exe = if cfg!(windows) { "java.exe" } else { "java" };
    let platform = if cfg!(windows) { "windows" } else { "linux" };
    let arch = if cfg!(target_arch = "x86_64") {
        "x64"
    } else if cfg!(target_arch = "aarch64") {
        "aarch64"
    } else {
        return Err("Unsupported architecture".into());
    };
    let dest = safe_join(root, &format!("runtime/java25/bin/{exe}"))?;
    if let Some(s) = dest.to_str() {
        if crate::download::cancellable(cancel, check_java(s))
            .await?
            .is_ok()
        {
            return Ok(s.into());
        }
    }
    if crate::download::cancellable(cancel, check_java("java"))
        .await?
        .is_ok()
    {
        return Ok("java".into());
    }
    let url=format!("https://api.adoptium.net/v3/assets/latest/25/hotspot?architecture={arch}&image_type=jre&os={platform}&vendor=eclipse");
    let meta = json(&get_cancellable(c, &url, false, 4_000_000, cancel).await?)?;
    let pkg = &meta
        .as_array()
        .and_then(|v| v.first())
        .ok_or("Java 25 runtime unavailable")?["binary"]["package"];
    let hash = str_at(pkg, "checksum")?;
    if !hash_ok(hash, 64) {
        return Err("Invalid Java runtime checksum".into());
    }
    let link = upstream_url(str_at(pkg, "link")?, "github.com")?;
    if !reqwest::Url::parse(link)
        .map_err(|e| e.to_string())?
        .path()
        .starts_with("/adoptium/temurin25-binaries/releases/download/")
    {
        return Err("Unexpected Java package source".into());
    }
    let archive = safe_join(root, &format!("cache/{hash}.runtime"))?;
    let size = pkg["size"].as_u64();
    on_runtime(&Artifact {
        path: format!("cache/{hash}.runtime"),
        url: link.to_owned(),
        hash: hash.to_owned(),
        size,
    })?;
    fetch(
        c,
        link,
        &archive,
        hash,
        size,
        false,
        cancel,
        |bytes, network| progress("Downloading Java 25", bytes, size.unwrap_or(0), network),
    )
    .await?;
    progress("Extracting Java 25", 0, 0, 0);
    let runtime = safe_join(root, "runtime")?;
    std::fs::create_dir_all(&runtime).map_err(|e| e.to_string())?;
    let staging = tempfile::tempdir_in(&runtime).map_err(|e| e.to_string())?;
    let source = archive.clone();
    let out = staging.path().to_owned();
    tokio::task::spawn_blocking(move || extract_runtime(&source, &out))
        .await
        .map_err(|e| e.to_string())??;
    let entry = std::fs::read_dir(staging.path())
        .map_err(|e| e.to_string())?
        .filter_map(Result::ok)
        .find(|e| e.path().join("bin").join(exe).is_file())
        .ok_or("Missing Java binary in archive")?;
    let staged_java = entry.path().join("bin").join(exe);
    progress("Verifying Java 25", 0, 0, 0);
    crate::download::cancellable(
        cancel,
        check_java(staged_java.to_str().ok_or("Invalid Java path")?),
    )
    .await??;
    if cancel.load(Ordering::Relaxed) {
        return Err("Cancelled".into());
    }
    let target = safe_join(root, "runtime/java25")?;
    let backup = tempfile::tempdir_in(&runtime).map_err(|e| e.to_string())?;
    let old = backup.path().join("previous");
    if target.exists() {
        std::fs::rename(&target, &old).map_err(|e| e.to_string())?;
    }
    if let Err(e) = std::fs::rename(entry.path(), &target) {
        if old.exists() {
            if let Err(restore) = std::fs::rename(&old, &target) {
                let kept = backup.keep();
                return Err(format!("Java replacement failed: {e}; restore failed: {restore}; previous runtime at {}", kept.display()));
            }
        }
        return Err(e.to_string());
    }
    let path = dest.to_str().ok_or("Invalid Java path")?;
    Ok(path.into())
}
fn archive_path(out: &Path, rel: &Path) -> Res<std::path::PathBuf> {
    let mut parts = Vec::new();
    for c in rel.components() {
        match c {
            std::path::Component::Normal(p) => {
                parts.push(p.to_str().ok_or("Non-UTF-8 archive entry")?)
            }
            std::path::Component::CurDir => {}
            _ => return Err("Unsafe runtime archive path".into()),
        }
    }
    if parts.is_empty() {
        return Err("Empty runtime archive path".into());
    }
    safe_join(out, &parts.join("/"))
}
fn extract_runtime(source: &Path, out: &Path) -> Res<()> {
    let file = std::fs::File::open(source).map_err(|e| e.to_string())?;
    let mut total = 0u64;
    let mut count = 0usize;
    let mut budget = |size: u64| -> Res<()> {
        count += 1;
        total = total
            .checked_add(size)
            .ok_or("Runtime archive size overflow")?;
        if count > 50_000 || total > 1024 * 1024 * 1024 {
            return Err("Runtime archive exceeds extraction limits".into());
        }
        Ok(())
    };
    if cfg!(windows) {
        let mut zip = zip::ZipArchive::new(file).map_err(|e| e.to_string())?;
        for i in 0..zip.len() {
            let mut e = zip.by_index(i).map_err(|e| e.to_string())?;
            budget(e.size())?;
            let rel = e.enclosed_name().ok_or("Unsafe runtime archive path")?;
            let p = archive_path(out, &rel)?;
            if e.is_dir() {
                std::fs::create_dir_all(&p).map_err(|e| e.to_string())?;
            } else {
                if e.unix_mode()
                    .is_some_and(|m| m & 0o170000 != 0 && m & 0o170000 != 0o100000)
                {
                    return Err("Unsupported runtime archive entry".into());
                }
                std::fs::create_dir_all(p.parent().ok_or("Missing runtime parent")?)
                    .map_err(|e| e.to_string())?;
                let mut dest = std::fs::OpenOptions::new()
                    .write(true)
                    .create_new(true)
                    .open(p)
                    .map_err(|e| e.to_string())?;
                std::io::copy(&mut e, &mut dest).map_err(|e| e.to_string())?;
            }
        }
    } else {
        let mut tar = tar::Archive::new(flate2::read::GzDecoder::new(file));
        for e in tar.entries().map_err(|e| e.to_string())? {
            let mut e = e.map_err(|e| e.to_string())?;
            budget(e.size())?;
            let t = e.header().entry_type();
            if !(t.is_file() || t.is_dir()) {
                continue;
            }
            let p = archive_path(out, &e.path().map_err(|e| e.to_string())?)?;
            if t.is_file() && p.exists() {
                return Err("Duplicate runtime archive file".into());
            }
            if !e.unpack_in(out).map_err(|e| e.to_string())? {
                return Err("Unsafe runtime archive path".into());
            }
        }
    }
    Ok(())
}
fn java25(output: &str) -> bool {
    output.lines().any(|line| {
        let Some(version) = line
            .strip_prefix("openjdk version \"")
            .or_else(|| line.strip_prefix("java version \""))
        else {
            return false;
        };
        let Some(version) = version.split('"').next() else {
            return false;
        };
        version.split(['.', '-', '+']).next() == Some("25")
    })
}
fn java_x64(output: &str) -> bool {
    output.lines().any(|line| {
        line.trim().split_once('=').is_some_and(|(key, value)| {
            key.trim() == "os.arch" && matches!(value.trim(), "amd64" | "x86_64")
        })
    })
}
pub async fn check_java(path: &str) -> Res<()> {
    let out = tokio::time::timeout(
        std::time::Duration::from_secs(10),
        tokio::process::Command::new(path)
            .env_remove("JAVA_TOOL_OPTIONS")
            .env_remove("JDK_JAVA_OPTIONS")
            .env_remove("_JAVA_OPTIONS")
            .args(["-XshowSettings:properties", "-version"])
            .kill_on_drop(true)
            .output(),
    )
    .await
    .map_err(|_| "Java version check timed out")?
    .map_err(|e| e.to_string())?;
    let s = String::from_utf8_lossy(&out.stderr);
    if !out.status.success() || !java25(&s) || !java_x64(&s) {
        return Err("Java 25 x86_64 is required".into());
    }
    Ok(())
}
// The journal is write-ahead: a move intent is synced before the rename.
// Recovery walks the intents backwards, syncing a completion record after each
// inverse. Therefore interruption during recovery is itself recoverable.
#[derive(Serialize, Deserialize, Debug)]
#[serde(tag = "op", rename_all = "snake_case", deny_unknown_fields)]
enum JournalRecord {
    Move {
        from: String,
        to: String,
        sha256: String,
    },
    Undo {
        index: usize,
    },
}
fn managed_artifact(path: &str) -> bool {
    path.split_once('/').is_some_and(|(base, _)| {
        matches!(
            base,
            "libraries" | "versions" | "assets" | "mods" | "resourcepacks"
        )
    })
}
fn relative_path(root: &Path, path: &Path) -> Res<String> {
    let rel = path
        .strip_prefix(root)
        .map_err(|_| "Journal path outside installation")?;
    let parts = rel
        .components()
        .map(|c| match c {
            std::path::Component::Normal(p) => p
                .to_str()
                .ok_or_else(|| "Non-UTF-8 journal path".to_owned()),
            _ => Err("Unsafe journal path".into()),
        })
        .collect::<Res<Vec<_>>>()?;
    Ok(parts.join("/"))
}
fn stage_index(path: &str, stage: &str, prefix: &str) -> Option<usize> {
    let name = path
        .strip_prefix(stage)?
        .strip_prefix('/')?
        .strip_prefix(prefix)?;
    let index: usize = name.parse().ok()?;
    (name == index.to_string()).then_some(index)
}
#[derive(Default)]
struct JournalLayout {
    artifacts: BTreeMap<usize, (String, bool)>,
    targets: std::collections::BTreeSet<String>,
    quarantine_targets: std::collections::BTreeSet<String>,
    quarantining: bool,
}
fn path_key(path: &str) -> String {
    if cfg!(windows) {
        path.to_lowercase()
    } else {
        path.into()
    }
}
impl JournalLayout {
    fn add(&mut self, stage: &str, from: &str, to: &str) -> Res<()> {
        if let Some(i) = stage_index(to, stage, "old-") {
            if self.quarantining
                || !managed_artifact(from)
                || self.artifacts.contains_key(&i)
                || !self.targets.insert(path_key(from))
            {
                return Err("Invalid journal backup".into());
            }
            self.artifacts.insert(i, (from.into(), false));
        } else if let Some(i) = stage_index(from, stage, "new-") {
            if self.quarantining || !managed_artifact(to) {
                return Err("Invalid journal promotion".into());
            }
            if let Some((old, promoted)) = self.artifacts.get_mut(&i) {
                if old != to || *promoted {
                    return Err("Conflicting journal promotion".into());
                }
                *promoted = true;
            } else {
                if !self.targets.insert(path_key(to)) {
                    return Err("Duplicate journal destination".into());
                }
                self.artifacts.insert(i, (to.into(), true));
            }
        } else {
            let filename = from
                .strip_prefix("mods/")
                .filter(|p| !p.contains('/') && p.to_ascii_lowercase().ends_with(".jar"))
                .ok_or("Invalid journal quarantine source")?;
            let (slot, file) = to
                .strip_prefix("quarantine/")
                .and_then(|p| p.split_once('/'))
                .ok_or("Invalid journal quarantine destination")?;
            if !slot.starts_with(".tmp")
                || file != filename
                || !self.targets.insert(path_key(from))
                || !self.quarantine_targets.insert(path_key(to))
            {
                return Err("Conflicting journal quarantine".into());
            }
            self.quarantining = true;
        }
        Ok(())
    }
}
fn regular_exists(path: &Path) -> Res<bool> {
    match std::fs::symlink_metadata(path) {
        Ok(m) if m.is_file() => Ok(true),
        Ok(_) => Err(format!("Not a regular recovery file: {}", path.display())),
        Err(e) if e.kind() == std::io::ErrorKind::NotFound => Ok(false),
        Err(e) => Err(e.to_string()),
    }
}
fn fingerprint(path: &Path, cancel: Option<&AtomicBool>) -> Res<Option<String>> {
    use std::io::Read;
    if !regular_exists(path)? {
        return Ok(None);
    }
    let mut input = std::fs::File::open(path).map_err(|e| e.to_string())?;
    let mut hash = sha2::Sha256::new();
    let mut buf = [0u8; 65536];
    loop {
        if cancel.is_some_and(|c| c.load(Ordering::Relaxed)) {
            return Err("Cancelled".into());
        }
        let n = input.read(&mut buf).map_err(|e| e.to_string())?;
        if n == 0 {
            break;
        }
        hash.update(&buf[..n]);
    }
    Ok(Some(hex::encode(hash.finalize())))
}
fn log_record(journal: &mut std::fs::File, record: &JournalRecord) -> Res<()> {
    use std::io::Write;
    let mut data = serde_json::to_vec(record).map_err(|e| e.to_string())?;
    data.push(b'\n');
    journal.write_all(&data).map_err(|e| e.to_string())?;
    journal.sync_all().map_err(|e| e.to_string())
}
fn stage_name(stage: &Path) -> Res<&str> {
    stage
        .file_name()
        .and_then(|p| p.to_str())
        .ok_or_else(|| "Invalid staging name".into())
}
fn move_recorded(
    root: &Path,
    stage: &Path,
    from: &Path,
    to: &Path,
    layout: &mut JournalLayout,
    journal: &mut std::fs::File,
    cancel: &AtomicBool,
) -> Res<()> {
    let f = relative_path(root, from)?;
    let t = relative_path(root, to)?;
    let from = safe_join(root, &f)?;
    let to = safe_join(root, &t)?;
    if !regular_exists(&from)? || regular_exists(&to)? {
        return Err("Unsafe artifact move: source missing or destination exists".into());
    }
    layout.add(stage_name(stage)?, &f, &t)?;
    let sha256 = fingerprint(&from, Some(cancel))?.ok_or("Artifact source disappeared")?;
    log_record(
        journal,
        &JournalRecord::Move {
            from: f,
            to: t,
            sha256,
        },
    )?;
    std::fs::rename(&from, &to).map_err(|e| format!("Could not move {}: {e}", from.display()))?;
    Ok(())
}
fn finish_commit(stage: &Path) -> Res<()> {
    let file = std::fs::OpenOptions::new()
        .write(true)
        .create_new(true)
        .open(stage.join("finished"))
        .map_err(|e| e.to_string())?;
    file.sync_all().map_err(|e| e.to_string())
}
fn cleanup_finished(root: &Path, stage: &Path) {
    // Rename the entire completed stage out of the recovery namespace first.
    // A crash during recursive cleanup cannot turn a completed transaction
    // into a falsely pending journal.
    if let Ok(name) = stage_name(stage) {
        if let Ok(dest) = safe_join(root, &format!(".install-finished-{name}")) {
            if std::fs::symlink_metadata(&dest)
                .is_err_and(|e| e.kind() == std::io::ErrorKind::NotFound)
                && std::fs::rename(stage, &dest).is_ok()
            {
                let _ = std::fs::remove_dir_all(dest);
            }
        }
    }
}
fn recover_stage(root: &Path, stage: &Path) -> Res<()> {
    let journal_path = stage.join("commit.jsonl");
    let meta = std::fs::symlink_metadata(&journal_path).map_err(|e| e.to_string())?;
    if !meta.is_file() || meta.len() > 64 * 1024 * 1024 {
        return Err("Unsafe recovery journal".into());
    }
    let data = std::fs::read_to_string(&journal_path).map_err(|e| e.to_string())?;
    if !data.is_empty() && !data.ends_with('\n') {
        return Err("Incomplete recovery journal record".into());
    }
    let mut moves = Vec::new();
    let mut undone = 0usize;
    let mut layout = JournalLayout::default();
    for line in data.lines() {
        match serde_json::from_str::<JournalRecord>(line)
            .map_err(|_| "Invalid recovery journal record")?
        {
            JournalRecord::Move { from, to, sha256 } if undone == 0 && hash_ok(&sha256, 64) => {
                layout.add(stage_name(stage)?, &from, &to)?;
                moves.push((safe_join(root, &from)?, safe_join(root, &to)?, sha256));
            }
            JournalRecord::Undo { index } if moves.len().checked_sub(undone + 1) == Some(index) => {
                undone += 1;
            }
            _ => return Err("Inconsistent recovery journal sequence".into()),
        }
    }
    // Verify all recorded file identities and simulate the complete reverse
    // sequence before moving anything. Previously logged Undo entries must
    // also agree with the final restored state; an unrecognized backup is
    // never deleted even if the journal is malformed or incomplete.
    let mut actual = BTreeMap::new();
    let mut expected = BTreeMap::new();
    let remaining = moves.len() - undone;
    for (from, to, _) in &moves {
        for path in [from, to] {
            if !actual.contains_key(path) {
                actual.insert(path.clone(), fingerprint(path, None)?);
            }
        }
        expected.insert(to.clone(), None);
    }
    for (from, _, hash) in &moves {
        expected.insert(from.clone(), Some(hash.clone()));
    }
    for entry in std::fs::read_dir(stage).map_err(|e| e.to_string())? {
        let entry = entry.map_err(|e| e.to_string())?;
        let name = entry.file_name();
        let name = name.to_str().ok_or("Unknown staging entry")?;
        if name == "commit.jsonl" {
            continue;
        }
        if !entry.file_type().map_err(|e| e.to_string())?.is_file() {
            return Err("Unsafe recovery staging entry".into());
        }
        if name.starts_with("old-") {
            if !expected.contains_key(&entry.path()) {
                return Err("Unrecorded recovery backup".into());
            }
        } else if !name.starts_with("new-") {
            return Err("Unknown recovery staging entry".into());
        }
    }
    let mut virtual_files = actual.clone();
    for (from, to, hash) in moves[..remaining].iter().rev() {
        match (&virtual_files[from], &virtual_files[to]) {
            (None, Some(found)) if found == hash => {
                virtual_files.insert(from.clone(), Some(hash.clone()));
                virtual_files.insert(to.clone(), None);
            }
            (Some(found), None) if found == hash => {}
            _ => {
                return Err(format!(
                    "Ambiguous recovery paths or changed contents: {} and {}",
                    from.display(),
                    to.display()
                ))
            }
        }
    }
    if virtual_files != expected {
        return Err("Recovery state does not match the journal".into());
    }
    let mut journal = std::fs::OpenOptions::new()
        .append(true)
        .open(&journal_path)
        .map_err(|e| e.to_string())?;
    for (index, (from, to, hash)) in moves[..remaining].iter().enumerate().rev() {
        match (&actual[from], &actual[to]) {
            (None, Some(found)) if found == hash => {
                if regular_exists(from)? || !regular_exists(to)? {
                    return Err("Recovery paths changed during rollback".into());
                }
                std::fs::rename(to, from).map_err(|e| format!("Recovery move failed: {e}"))?;
                actual.insert(from.clone(), Some(hash.clone()));
                actual.insert(to.clone(), None);
            }
            (Some(found), None) if found == hash => {}
            _ => return Err("Recovery paths changed during rollback".into()),
        }
        log_record(&mut journal, &JournalRecord::Undo { index })?;
    }
    drop(journal);
    finish_commit(stage)?;
    // Empty quarantine slots from an undone transaction are harmless; remove
    // only empty directories, never recursively remove unknown quarantine data.
    for (_, to, _) in moves {
        if to.starts_with(root.join("quarantine")) {
            if let Some(parent) = to.parent() {
                let _ = std::fs::remove_dir(parent);
            }
        }
    }
    cleanup_finished(root, stage);
    Ok(())
}
pub(crate) fn installation_lock(root: &Path) -> Res<std::fs::File> {
    crate::download::check_root(root)?;
    std::fs::create_dir_all(root).map_err(|e| e.to_string())?;
    let path = safe_join(root, ".install.lock")?;
    if std::fs::symlink_metadata(&path).is_ok_and(|m| !m.is_file()) {
        return Err("Invalid installation lock file".into());
    }
    let lock = std::fs::OpenOptions::new()
        .read(true)
        .write(true)
        .create(true)
        .truncate(false)
        .open(path)
        .map_err(|e| e.to_string())?;
    lock.try_lock()
        .map_err(|e| format!("Installation is locked by another process: {e}"))?;
    Ok(lock)
}
fn check_pending_commit(root: &Path) -> Res<()> {
    crate::download::check_root(root)?;
    let entries = match std::fs::read_dir(root) {
        Ok(entries) => entries,
        Err(e) if e.kind() == std::io::ErrorKind::NotFound => return Ok(()),
        Err(e) => return Err(e.to_string()),
    };
    let mut pending = Vec::new();
    for entry in entries {
        let entry = entry.map_err(|e| e.to_string())?;
        if !entry
            .file_name()
            .to_string_lossy()
            .starts_with(".install-stage-")
        {
            continue;
        }
        let dir = safe_join(
            root,
            entry.file_name().to_str().ok_or("Invalid staging name")?,
        )?;
        if !entry.file_type().map_err(|e| e.to_string())?.is_dir() {
            return Err("Unsafe install staging entry".into());
        }
        let journal = safe_join(&dir, "commit.jsonl")?;
        let marker = safe_join(&dir, "finished")?;
        if regular_exists(&marker)? {
            continue;
        }
        if regular_exists(&journal)? {
            pending.push(dir);
        } else {
            // A killed process can leave a staging directory containing only
            // new files, before the first commit journal is created. These
            // have never replaced destination files and can be discarded.
            // Unknown entries and backups without a journal require recovery.
            let mut untouched = Vec::new();
            for file in std::fs::read_dir(&dir).map_err(|e| e.to_string())? {
                let file = file.map_err(|e| e.to_string())?;
                let name = file.file_name().to_string_lossy().into_owned();
                if !name.starts_with("new-")
                    || name[4..]
                        .parse::<usize>()
                        .ok()
                        .is_none_or(|n| n.to_string() != name[4..])
                    || !file.file_type().map_err(|e| e.to_string())?.is_file()
                {
                    return Err(format!("Missing recovery journal: {}", dir.display()));
                }
                untouched.push(file.path());
            }
            for file in untouched {
                std::fs::remove_file(file).map_err(|e| e.to_string())?;
            }
            std::fs::remove_dir(&dir).map_err(|e| e.to_string())?;
        }
    }
    if pending.len() > 1 {
        return Err("Multiple unfinished artifact commits; manual recovery required".into());
    }
    if let Some(stage) = pending.pop() {
        recover_stage(root, &stage).map_err(|e| {
            format!(
                "Interrupted artifact commit; manual recovery required using {}: {e}",
                stage.display()
            )
        })?;
    }
    Ok(())
}
fn promote(
    root: &Path,
    staging: tempfile::TempDir,
    changed: &[(usize, &Artifact)],
    plan: &Plan,
    cancel: &AtomicBool,
) -> Res<()> {
    let mut journal = std::fs::OpenOptions::new()
        .write(true)
        .create_new(true)
        .open(staging.path().join("commit.jsonl"))
        .map_err(|e| e.to_string())?;
    journal.sync_all().map_err(|e| e.to_string())?;
    // Preserve the journal and backups even on panic/unwind.
    let staging = staging.keep();
    let mut layout = JournalLayout::default();
    let result: Res<()> = (|| {
        for (i, a) in changed {
            if cancel.load(Ordering::Relaxed) {
                return Err("Cancelled".into());
            }
            let dest = safe_join(root, &a.path)?;
            let source = staging.join(format!("new-{i}"));
            if !regular_exists(&source)? {
                return Err(format!("Missing staged artifact: {}", a.path));
            }
            std::fs::create_dir_all(dest.parent().ok_or("Missing artifact parent")?)
                .map_err(|e| e.to_string())?;
            if regular_exists(&dest)? {
                let backup = staging.join(format!("old-{i}"));
                move_recorded(
                    root,
                    &staging,
                    &dest,
                    &backup,
                    &mut layout,
                    &mut journal,
                    cancel,
                )?;
            }
            move_recorded(
                root,
                &staging,
                &source,
                &dest,
                &mut layout,
                &mut journal,
                cancel,
            )?;
        }
        let mods = safe_join(root, "mods")?;
        if mods.exists() {
            let dir = safe_join(root, "quarantine")?;
            for e in std::fs::read_dir(&mods).map_err(|e| e.to_string())? {
                if cancel.load(Ordering::Relaxed) {
                    return Err("Cancelled".into());
                }
                let e = e.map_err(|e| e.to_string())?;
                let name = e.file_name().to_string_lossy().into_owned();
                if plan
                    .artifacts
                    .iter()
                    .any(|a| path_key(&a.path) == path_key(&format!("mods/{name}")))
                    || !name.to_ascii_lowercase().ends_with(".jar")
                {
                    continue;
                }
                std::fs::create_dir_all(&dir).map_err(|e| e.to_string())?;
                let slot = tempfile::tempdir_in(&dir)
                    .map_err(|e| e.to_string())?
                    .keep();
                let dest = slot.join(e.file_name());
                move_recorded(
                    root,
                    &staging,
                    &e.path(),
                    &dest,
                    &mut layout,
                    &mut journal,
                    cancel,
                )?;
            }
        }
        if cancel.load(Ordering::Relaxed) {
            return Err("Cancelled".into());
        }
        Ok(())
    })();
    drop(journal);
    if let Err(error) = result {
        return match recover_stage(root, &staging) {
            Ok(()) => Err(error),
            Err(e) => Err(format!(
                "{error}; rollback incomplete; recovery files at {}: {e}",
                staging.display()
            )),
        };
    }
    if let Err(e) = finish_commit(&staging) {
        return Err(format!(
            "Commit completed but marker failed: {e}; recovery files at {}",
            staging.display()
        ));
    }
    cleanup_finished(root, &staging);
    Ok(())
}
fn validate_embedded_artifact(a: &Artifact) -> Res<()> {
    if a.url == BUNDLED_URL || a.path.eq_ignore_ascii_case(BUNDLED_PATH) {
        if a.url != BUNDLED_URL || a.path != BUNDLED_PATH {
            return Err("Invalid bundled Luminants artifact location".into());
        }
        verify_embedded_pin(&a.hash, a.size)?;
    } else if a
        .url
        .get(..8)
        .is_some_and(|prefix| prefix.eq_ignore_ascii_case("bundled:"))
    {
        return Err("Unknown bundled artifact".into());
    }
    Ok(())
}

pub async fn install(
    c: &reqwest::Client,
    root: &Path,
    plan: &Plan,
    debug: bool,
    cancel: &AtomicBool,
    report: impl FnMut(usize, u64, u64, u64),
) -> Res<()> {
    if cancel.load(Ordering::Relaxed) {
        return Err("Cancelled".into());
    }
    let _lock = installation_lock(root)?;
    check_pending_commit(root)?;
    let mut paths = std::collections::BTreeSet::new();
    for a in &plan.artifacts {
        validate_embedded_artifact(a)?;
        if !managed_artifact(&a.path) {
            return Err(format!("Invalid managed artifact path: {}", a.path));
        }
        let dest = safe_join(root, &a.path)?;
        let key = if cfg!(windows) {
            a.path.to_lowercase()
        } else {
            a.path.clone()
        };
        if !paths.insert(key) {
            return Err(format!("Duplicate artifact path: {}", a.path));
        }
        match std::fs::symlink_metadata(&dest) {
            Ok(meta) if !meta.is_file() => {
                return Err(format!("Not a regular artifact file: {}", a.path))
            }
            Err(e) if e.kind() != std::io::ErrorKind::NotFound => return Err(e.to_string()),
            _ => {}
        }
    }
    for path in &paths {
        for (i, _) in path.match_indices('/') {
            if paths.contains(&path[..i]) {
                return Err(format!("Conflicting artifact path: {path}"));
            }
        }
    }
    std::fs::create_dir_all(root).map_err(|e| e.to_string())?;
    let staging = tempfile::Builder::new()
        .prefix(".install-stage-")
        .tempdir_in(root)
        .map_err(|e| e.to_string())?;
    let cache = safe_join(root, "cache/artifacts")?;
    let total: u64 = if plan.artifacts.iter().all(|a| a.size.is_some()) {
        plan.artifacts.iter().map(|a| a.size.unwrap_or(0)).sum()
    } else {
        0
    };
    // Progress is per artifact internally; retries reset that artifact's count
    // rather than adding retransmitted bytes to the total.
    let progress = std::sync::Mutex::new((
        vec![0u64; plan.artifacts.len()],
        0usize,
        0u64,
        report,
        None::<std::time::Instant>,
        vec![0u64; plan.artifacts.len()],
        0u64,
    ));
    let mut changed = Vec::new();
    let mut start = 0;
    const CONCURRENCY: usize = 4;
    while start < plan.artifacts.len() {
        if cancel.load(Ordering::Relaxed) {
            return Err("Cancelled".into());
        }
        let mut keys = std::collections::BTreeSet::new();
        let mut end = start;
        // Never run two transfers against the same cache key simultaneously.
        while end < plan.artifacts.len() && end - start < CONCURRENCY {
            let a = &plan.artifacts[end];
            if !keys.insert(crate::download::cache_key(&a.hash, a.size)?) {
                break;
            }
            end += 1;
        }
        let mut tasks = Vec::new();
        for i in start..end {
            let a = &plan.artifacts[i];
            let dest = safe_join(root, &a.path)?;
            let staged = staging.path().join(format!("new-{i}"));
            let cache = &cache;
            let progress = &progress;
            tasks.push(Some(Box::pin(async move {
                let needs_update =
                    !crate::download::cancellable(cancel, verified(&dest, &a.hash, a.size)).await?;
                if needs_update && a.url == BUNDLED_URL {
                    // Stage the compile-time bytes, then run the same file verification
                    // used for downloaded artifacts before the transactional promotion.
                    use tokio::io::AsyncWriteExt;
                    let mut file = tokio::fs::OpenOptions::new()
                        .write(true)
                        .create_new(true)
                        .open(&staged)
                        .await
                        .map_err(|e| e.to_string())?;
                    file.write_all(BUNDLED_JAR)
                        .await
                        .map_err(|e| e.to_string())?;
                    file.sync_all().await.map_err(|e| e.to_string())?;
                    drop(file);
                    if !crate::download::cancellable(cancel, verified(&staged, &a.hash, a.size))
                        .await?
                    {
                        return Err("Staged Luminants JAR failed verification".into());
                    }
                } else if needs_update {
                    crate::download::fetch_cached_with_stats(
                        c,
                        &a.url,
                        &staged,
                        cache,
                        &a.hash,
                        a.size,
                        debug,
                        cancel,
                        |n, network| {
                            let mut p = progress.lock().unwrap();
                            p.2 = p.2 - p.0[i] + n;
                            p.0[i] = n;
                            p.6 = p.6.saturating_sub(p.5[i]).saturating_add(network);
                            p.5[i] = network;
                            let bytes = p.2;
                            let completed = p.1;
                            if p.4.is_none_or(|t| {
                                t.elapsed() >= std::time::Duration::from_millis(100)
                            }) {
                                p.4 = Some(std::time::Instant::now());
                                let network_total = p.6;
                                (p.3)(completed, bytes, total, network_total);
                            }
                        },
                    )
                    .await?;
                }
                let mut p = progress.lock().unwrap();
                let n = a.size.unwrap_or_else(|| {
                    if needs_update {
                        p.0[i]
                    } else {
                        std::fs::metadata(&dest).map_or(0, |m| m.len())
                    }
                });
                p.2 = p.2 - p.0[i] + n;
                p.0[i] = n;
                p.1 += 1;
                let bytes = p.2;
                let completed = p.1;
                if completed == plan.artifacts.len()
                    || p.4
                        .is_none_or(|t| t.elapsed() >= std::time::Duration::from_millis(100))
                {
                    p.4 = Some(std::time::Instant::now());
                    let network_total = p.6;
                    (p.3)(
                        completed,
                        bytes,
                        if completed == plan.artifacts.len() && total == 0 {
                            bytes
                        } else {
                            total
                        },
                        network_total,
                    );
                }
                Ok::<_, String>((i, needs_update))
            })));
        }
        // Drive the batch on the caller task: no detached workers can outlive
        // staging cleanup. A failed transfer stops subsequent batches.
        let mut first_error = None;
        std::future::poll_fn(|cx| {
            use std::future::Future;
            use std::task::Poll;
            let mut pending = false;
            for task in &mut tasks {
                let Some(future) = task else {
                    continue;
                };
                match future.as_mut().poll(cx) {
                    Poll::Pending => pending = true,
                    Poll::Ready(result) => {
                        *task = None;
                        match result {
                            Ok((i, true)) => changed.push((i, &plan.artifacts[i])),
                            Ok(_) => {}
                            Err(e) => {
                                if first_error.is_none() {
                                    first_error = Some(e);
                                }
                            }
                        }
                    }
                }
            }
            if pending {
                Poll::Pending
            } else {
                Poll::Ready(())
            }
        })
        .await;
        if let Some(error) = first_error {
            return Err(error);
        }
        start = end;
    }
    if cancel.load(Ordering::Relaxed) {
        return Err("Cancelled".into());
    }
    changed.sort_by_key(|(i, _)| *i);
    promote(root, staging, &changed, plan, cancel)
}
// The paused marker alone is never evidence of a resumable installation.
// Check only files named by freshly resolved, pinned metadata; ignore arbitrary
// files in the game directory and stale caches from other signed builds.
fn resumable_candidates(
    root: &Path,
    artifact: &Artifact,
) -> Option<(std::path::PathBuf, std::path::PathBuf)> {
    let key = crate::download::cache_key(&artifact.hash, artifact.size).ok()?;
    let cache = safe_join(root, "cache/artifacts").ok()?;
    let dest = safe_join(root, &artifact.path).ok()?;
    let complete = safe_join(&cache, &format!("{key}.blob")).ok()?;
    Some((dest, complete))
}
fn plausible_regular(path: &Path, size: Option<u64>) -> bool {
    std::fs::symlink_metadata(path)
        .is_ok_and(|meta| meta.is_file() && meta.len() > 0 && size.is_none_or(|n| meta.len() == n))
}
pub(crate) fn has_resumable_data_fast(
    root: &Path,
    plan: &Plan,
    runtime: Option<&Artifact>,
) -> bool {
    if crate::download::check_root(root).is_err() {
        return false;
    }
    let Ok(cache) = safe_join(root, "cache/artifacts") else {
        return false;
    };
    plan.artifacts.iter().chain(runtime).any(|a| {
        let Some((dest, complete)) = resumable_candidates(root, a) else {
            return false;
        };
        plausible_regular(&dest, a.size)
            || (a.url != BUNDLED_URL
                && (plausible_regular(&complete, a.size)
                    || crate::download::resumable_partial(&cache, &a.url, &a.hash, a.size)))
    })
}
pub(crate) async fn has_resumable_data(
    root: &Path,
    plan: &Plan,
    runtime: Option<&Artifact>,
) -> bool {
    if !has_resumable_data_fast(root, plan, runtime) {
        return false;
    }
    let Ok(cache) = safe_join(root, "cache/artifacts") else {
        return false;
    };
    for a in plan.artifacts.iter().chain(runtime) {
        let Some((dest, complete)) = resumable_candidates(root, a) else {
            continue;
        };
        if (plausible_regular(&dest, a.size) && verified(&dest, &a.hash, a.size).await)
            || (a.url != BUNDLED_URL
                && ((plausible_regular(&complete, a.size)
                    && verified(&complete, &a.hash, a.size).await)
                    || crate::download::resumable_partial(&cache, &a.url, &a.hash, a.size)))
        {
            return true;
        }
    }
    false
}
pub fn quarantine(root: &Path, plan: &Plan) -> Res<()> {
    let mods = safe_join(root, "mods")?;
    if !mods.exists() {
        return Ok(());
    }
    let dir = safe_join(root, "quarantine")?;
    for e in std::fs::read_dir(&mods).map_err(|e| e.to_string())? {
        let e = e.map_err(|e| e.to_string())?;
        let name = e.file_name().to_string_lossy().into_owned();
        if plan
            .artifacts
            .iter()
            .any(|a| a.path == format!("mods/{name}"))
        {
            continue;
        }
        if name.to_lowercase().ends_with(".jar") {
            std::fs::create_dir_all(&dir).map_err(|e| e.to_string())?;
            // Use a unique directory for each item to preserve previous quarantine contents.
            let slot = tempfile::tempdir_in(&dir).map_err(|e| e.to_string())?;
            let p = slot.path().join(e.file_name());
            std::fs::rename(e.path(), p).map_err(|e| e.to_string())?;
            let _ = slot.keep();
        }
    }
    Ok(())
}
pub async fn verify(root: &Path, plan: &Plan) -> Res<()> {
    let _lock = installation_lock(root)?;
    check_pending_commit(root)?;
    for a in &plan.artifacts {
        validate_embedded_artifact(a)?;
        if !verified(&safe_join(root, &a.path)?, &a.hash, a.size).await {
            return Err(format!("Missing or corrupted file: {}", a.path));
        }
    }
    quarantine(root, plan)
}
pub fn substitute(args: &[String], vars: &BTreeMap<&str, String>) -> Res<Vec<String>> {
    args.iter()
        .map(|arg| {
            let mut out = String::new();
            let mut rest = arg.as_str();
            while let Some((prefix, suffix)) = rest.split_once("${") {
                out.push_str(prefix);
                let (key, tail) = suffix.split_once('}').ok_or("Malformed launch argument")?;
                out.push_str(vars.get(key).ok_or("Unresolved launch argument")?);
                rest = tail;
            }
            out.push_str(rest);
            Ok(out)
        })
        .collect()
}
/// Extract the verified native artifacts into a fresh per-launch directory.
/// LWJGL and Netty can also extract their own classpath resources.
pub fn extract_natives(root: &Path, plan: &Plan, out: &Path) -> Res<()> {
    let java = out.join("java");
    std::fs::create_dir_all(&java).map_err(|e| e.to_string())?;
    for a in &plan.artifacts {
        let filename = a.path.rsplit('/').next().unwrap_or("");
        if !(a.path.starts_with("libraries/")
            && filename.contains("-natives-")
            && filename.ends_with(".jar"))
        {
            continue;
        }
        let path = safe_join(root, &a.path)?;
        let mut archive =
            zip::ZipArchive::new(std::fs::File::open(path).map_err(|e| e.to_string())?)
                .map_err(|e| e.to_string())?;
        for idx in 0..archive.len() {
            let mut e = archive.by_index(idx).map_err(|e| e.to_string())?;
            let rel = e.enclosed_name().ok_or("Unsafe native archive path")?;
            if e.is_dir() || rel.starts_with("META-INF") {
                continue;
            }
            let file = rel
                .file_name()
                .and_then(|x| x.to_str())
                .ok_or("Invalid native filename")?;
            let is_native = if cfg!(windows) {
                file.ends_with(".dll")
            } else {
                file.ends_with(".so") || file.contains(".so.")
            };
            if !is_native {
                continue;
            }
            if e.size() > 128 * 1024 * 1024 {
                return Err("Native library exceeds size limit".into());
            }
            let dest = safe_join(&java, file)?;
            let mut f = std::fs::OpenOptions::new()
                .write(true)
                .create_new(true)
                .open(dest)
                .map_err(|_| format!("Duplicate native library: {file}"))?;
            std::io::copy(&mut e, &mut f).map_err(|e| e.to_string())?;
        }
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn official_platform_rules_and_classifiers() {
        use serde_json::json;
        let linux = json!({"rules":[{"action":"allow","os":{"name":"linux"}}]});
        let windows = json!({"rules":[{"action":"allow","os":{"name":"windows"}}]});
        assert!(allowed_on(&linux, "linux", "x86_64"));
        assert!(!allowed_on(&linux, "windows", "x86_64"));
        assert!(allowed_on(&windows, "windows", "x86_64"));
        for c in [
            "natives-windows-arm64",
            "natives-windows-x86",
            "linux-aarch_64",
        ] {
            assert!(!native_arch_on(&format!("a:b:1:{c}"), "x86_64"));
        }
        for c in ["natives-windows", "natives-linux", "linux-x86_64"] {
            assert!(native_arch_on(&format!("a:b:1:{c}"), "x86_64"));
        }
        assert!(java_x64("    os.arch = amd64"));
        assert!(!java_x64("    os.arch = aarch64"));
    }
    #[test]
    fn logging_artifact_and_literal_substitution() {
        let v = serde_json::json!({"logging":{"client":{"type":"log4j2-xml","argument":"-Dlog4j.configurationFile=${path}","file":{"id":"client-1.21.2.xml","sha1":"39384bd14c0606d812afec88d8aff595b2587dd9","size":1073,"url":"https://piston-data.mojang.com/v1/objects/39384bd14c0606d812afec88d8aff595b2587dd9/client-1.21.2.xml"}}}});
        let mut artifacts = vec![];
        let mut jvm = vec![];
        add_logging(&v, &mut artifacts, &mut jvm).unwrap();
        assert_eq!(artifacts[0].path, "assets/log_configs/client-1.21.2.xml");
        let vars = BTreeMap::from([
            ("assets_root", "/test/${secret}".into()),
            ("secret", "not-expanded".into()),
        ]);
        assert_eq!(
            substitute(&jvm, &vars).unwrap()[0],
            "-Dlog4j.configurationFile=/test/${secret}/log_configs/client-1.21.2.xml"
        );
        assert!(substitute(&["${missing}".into()], &vars).is_err());
        assert!(upstream_url(
            "https://libraries.minecraft.net.evil.test/a",
            "libraries.minecraft.net"
        )
        .is_err());
    }
    #[test]
    fn runtime_archive_paths() {
        let root = tempfile::tempdir().unwrap();
        assert!(archive_path(root.path(), Path::new("jdk/bin/java")).is_ok());
        assert!(archive_path(root.path(), Path::new("../outside")).is_err());
        assert!(archive_path(root.path(), Path::new("/outside")).is_err());
    }
    #[test]
    fn maven_path() {
        assert_eq!(
            maven("net.fabricmc:fabric-loader:0.20.1").unwrap(),
            "net/fabricmc/fabric-loader/0.20.1/fabric-loader-0.20.1.jar"
        );
        assert!(maven("a:../b:1").is_err());
    }
    #[test]
    fn java_version_exact() {
        assert!(java25("openjdk version \"25.0.1\""));
        assert!(!java25("openjdk version \"250.1\""));
        assert!(!java25("openjdk version \"24\""));
    }
    #[test]
    fn quarantine_preserves_repeated_names() {
        let root = tempfile::tempdir().unwrap();
        let mods = root.path().join("mods");
        std::fs::create_dir(&mods).unwrap();
        let plan = Plan {
            revision: String::new(),
            artifacts: vec![],
            classpath: vec![],
            main_class: String::new(),
            jvm: vec![],
            game: vec![],
            asset_index: String::new(),
            java: None,
        };
        for data in [b"first".as_slice(), b"second".as_slice()] {
            std::fs::write(mods.join("extra.jar"), data).unwrap();
            quarantine(root.path(), &plan).unwrap();
        }
        let mut data = std::fs::read_dir(root.path().join("quarantine"))
            .unwrap()
            .map(|e| std::fs::read(e.unwrap().path().join("extra.jar")).unwrap())
            .collect::<Vec<_>>();
        data.sort();
        assert_eq!(data, vec![b"first".to_vec(), b"second".to_vec()]);
    }
    fn fixture_plan(artifacts: Vec<Artifact>) -> Plan {
        Plan {
            revision: "fixture".into(),
            artifacts,
            classpath: vec![],
            main_class: String::new(),
            jvm: vec![],
            game: vec![],
            asset_index: String::new(),
            java: None,
        }
    }
    fn fixture_artifact(path: &str, url: &str, data: &[u8]) -> Artifact {
        Artifact {
            path: path.into(),
            url: url.into(),
            hash: digest(data),
            size: Some(data.len() as u64),
        }
    }
    #[test]
    fn embedded_mod_installs_repairs_and_rejects_tampered_pin() {
        tauri::async_runtime::block_on(async {
            let root = tempfile::tempdir().unwrap();
            let mod_pin = crate::manifest::bundled_manifest()
                .unwrap()
                .mods
                .into_iter()
                .find(|m| m.id == "luminants")
                .unwrap();
            let artifact = Artifact {
                path: BUNDLED_PATH.into(),
                url: BUNDLED_URL.into(),
                hash: mod_pin.sha512,
                size: Some(mod_pin.size),
            };
            let plan = fixture_plan(vec![artifact.clone()]);
            let client = crate::download::client().unwrap();
            let cancel = AtomicBool::new(false);
            let dest = root.path().join(BUNDLED_PATH);
            std::fs::create_dir_all(dest.parent().unwrap()).unwrap();
            std::fs::write(root.path().join("mods/foreign.jar"), b"foreign").unwrap();
            install(
                &client,
                root.path(),
                &plan,
                false,
                &cancel,
                |_, _, _, network| {
                    assert_eq!(network, 0);
                },
            )
            .await
            .unwrap();
            assert_eq!(std::fs::read(&dest).unwrap(), BUNDLED_JAR);
            assert!(!root.path().join("mods/foreign.jar").exists());
            std::fs::write(&dest, b"corrupt").unwrap();
            assert!(verify(root.path(), &plan).await.is_err());
            install(&client, root.path(), &plan, false, &cancel, |_, _, _, _| {})
                .await
                .unwrap();
            verify(root.path(), &plan).await.unwrap();
            let mut invalid = artifact.clone();
            invalid.hash = "0".repeat(128);
            assert!(install(
                &client,
                root.path(),
                &fixture_plan(vec![invalid]),
                false,
                &cancel,
                |_, _, _, _| {}
            )
            .await
            .is_err());
            assert_eq!(std::fs::read(&dest).unwrap(), BUNDLED_JAR);
            let mut invalid = artifact.clone();
            invalid.path = "resourcepacks/luminants.zip".into();
            assert!(install(
                &client,
                root.path(),
                &fixture_plan(vec![invalid]),
                false,
                &cancel,
                |_, _, _, _| {}
            )
            .await
            .is_err());
            let mut invalid = artifact;
            invalid.path = "mods/foreign.jar".into();
            assert!(install(
                &client,
                root.path(),
                &fixture_plan(vec![invalid]),
                false,
                &cancel,
                |_, _, _, _| {}
            )
            .await
            .is_err());
        });
    }

    #[test]
    fn paused_data_requires_pinned_contents_or_valid_partial_metadata() {
        use sha2::Sha256;
        let root = tempfile::tempdir().unwrap();
        let artifact =
            fixture_artifact("mods/example.jar", "https://cdn.modrinth.com/file", b"game");
        let plan = fixture_plan(vec![artifact.clone()]);
        let dest = root.path().join(&artifact.path);
        std::fs::create_dir_all(dest.parent().unwrap()).unwrap();
        std::fs::write(&dest, b"fake").unwrap();
        assert!(has_resumable_data_fast(root.path(), &plan, None));
        assert!(!tauri::async_runtime::block_on(has_resumable_data(
            root.path(),
            &plan,
            None
        )));
        std::fs::write(&dest, b"game").unwrap();
        assert!(tauri::async_runtime::block_on(has_resumable_data(
            root.path(),
            &plan,
            None
        )));
        std::fs::remove_file(&dest).unwrap();
        let cache = root.path().join("cache/artifacts");
        std::fs::create_dir_all(&cache).unwrap();
        let key = crate::download::cache_key(&artifact.hash, artifact.size).unwrap();
        let blob = cache.join(format!("{key}.blob"));
        std::fs::write(&blob, b"game").unwrap();
        assert!(tauri::async_runtime::block_on(has_resumable_data(
            root.path(),
            &plan,
            None
        )));
        std::fs::remove_file(&blob).unwrap();
        std::fs::write(cache.join(format!("{key}.part")), b"ga").unwrap();
        let url_hash = hex::encode(Sha256::digest(artifact.url.as_bytes()));
        std::fs::write(
            cache.join(format!("{key}.json")),
            serde_json::json!({"url": url_hash, "final_url": url_hash, "etag": "W/\"weak\""})
                .to_string(),
        )
        .unwrap();
        assert!(!has_resumable_data_fast(root.path(), &plan, None));
        std::fs::write(
            cache.join(format!("{key}.json")),
            serde_json::json!({"url": url_hash, "final_url": url_hash, "etag": "\"v1\""})
                .to_string(),
        )
        .unwrap();
        assert!(tauri::async_runtime::block_on(has_resumable_data(
            root.path(),
            &plan,
            None
        )));
        std::fs::remove_file(cache.join(format!("{key}.part"))).unwrap();
        assert!(!has_resumable_data_fast(root.path(), &plan, None));
    }
    #[test]
    fn crash_before_commit_removes_only_uncommitted_staging_files() {
        let root = tempfile::tempdir().unwrap();
        let stage = root.path().join(".install-stage-abandoned");
        std::fs::create_dir(&stage).unwrap();
        std::fs::write(stage.join("new-0"), b"verified in cache").unwrap();
        let _lock = installation_lock(root.path()).unwrap();
        check_pending_commit(root.path()).unwrap();
        assert!(!stage.exists());
        std::fs::create_dir(&stage).unwrap();
        std::fs::write(stage.join("old-0"), b"important previous version").unwrap();
        assert!(check_pending_commit(root.path()).is_err());
        assert_eq!(
            std::fs::read(stage.join("old-0")).unwrap(),
            b"important previous version"
        );
    }
    #[test]
    fn staged_update_fixture() {
        if !cfg!(debug_assertions) {
            return;
        }
        use std::io::{Read, Write};
        for mode in ["failure", "cancel", "success"] {
            let root = tempfile::tempdir().unwrap();
            let dest = root.path().join("mods/one.jar");
            std::fs::create_dir(dest.parent().unwrap()).unwrap();
            std::fs::write(&dest, b"old verified version").unwrap();
            let listener = std::net::TcpListener::bind("127.0.0.1:0").unwrap();
            let url = format!("http://{}/fixture", listener.local_addr().unwrap());
            let server = std::thread::spawn(move || {
                let (mut conn, _) = listener.accept().unwrap();
                conn.set_read_timeout(Some(std::time::Duration::from_secs(5)))
                    .unwrap();
                let mut req = [0; 2048];
                let _ = conn.read(&mut req).unwrap();
                conn.write_all(
                    b"HTTP/1.1 200 OK\r\nContent-Length: 3\r\nConnection: close\r\n\r\nnew",
                )
                .unwrap();
            });
            let mut artifacts = vec![fixture_artifact("mods/one.jar", &url, b"new")];
            if mode == "failure" {
                artifacts.push(fixture_artifact(
                    "mods/two.jar",
                    "http://example.invalid/fixture",
                    b"other",
                ));
            }
            let cancel = AtomicBool::new(false);
            let result = tauri::async_runtime::block_on(install(
                &crate::download::client().unwrap(),
                root.path(),
                &fixture_plan(artifacts),
                true,
                &cancel,
                |i, _, _, _| {
                    // The first download has completed, but its final path must still be untouched.
                    if i == 1 {
                        assert_eq!(std::fs::read(&dest).unwrap(), b"old verified version");
                        if mode == "cancel" {
                            cancel.store(true, Ordering::Relaxed);
                        }
                    }
                },
            ));
            server.join().unwrap();
            if mode == "success" {
                result.unwrap();
                assert_eq!(std::fs::read(&dest).unwrap(), b"new");
            } else {
                assert!(result.is_err());
                assert_eq!(std::fs::read(&dest).unwrap(), b"old verified version");
                assert!(!root.path().join("mods/two.jar").exists());
            }
            assert!(!std::fs::read_dir(root.path()).unwrap().any(|e| e
                .unwrap()
                .file_name()
                .to_string_lossy()
                .starts_with(".install-stage-")));
        }
    }
    #[test]
    fn interrupted_commit_blocks_verify_and_install() {
        let root = tempfile::tempdir().unwrap();
        let stage = root.path().join(".install-stage-fixture");
        std::fs::create_dir(&stage).unwrap();
        std::fs::write(stage.join("old-0"), b"old data").unwrap();
        std::fs::write(stage.join("commit.jsonl"), b"[]\n").unwrap();
        let plan = fixture_plan(vec![]);
        assert!(tauri::async_runtime::block_on(verify(root.path(), &plan))
            .unwrap_err()
            .contains("manual recovery"));
        assert!(tauri::async_runtime::block_on(install(
            &crate::download::client().unwrap(),
            root.path(),
            &plan,
            true,
            &AtomicBool::new(false),
            |_, _, _, _| {}
        ))
        .unwrap_err()
        .contains("manual recovery"));
        assert_eq!(std::fs::read(stage.join("old-0")).unwrap(), b"old data");
        finish_commit(&stage).unwrap();
        assert!(check_pending_commit(root.path()).is_ok());
    }
    #[test]
    fn recovery_replays_interrupted_promotion_and_rollback() {
        for mode in [
            "before-promotion",
            "after-promotion",
            "during-undo",
            "tampered",
        ] {
            let root = tempfile::tempdir().unwrap();
            let root = root.path();
            let stage = tempfile::Builder::new()
                .prefix(".install-stage-")
                .tempdir_in(root)
                .unwrap()
                .keep();
            let dest = root.join("mods/one.jar");
            let extra = root.join("mods/extra.jar");
            std::fs::create_dir(dest.parent().unwrap()).unwrap();
            std::fs::write(&dest, b"previous verified artifact").unwrap();
            std::fs::write(&extra, b"unknown mod").unwrap();
            let new = stage.join("new-0");
            let old = stage.join("old-0");
            std::fs::write(&new, b"updated artifact").unwrap();
            let mut journal = std::fs::OpenOptions::new()
                .create_new(true)
                .write(true)
                .open(stage.join("commit.jsonl"))
                .unwrap();
            let cancel = AtomicBool::new(false);
            let mut layout = JournalLayout::default();
            move_recorded(
                root,
                &stage,
                &dest,
                &old,
                &mut layout,
                &mut journal,
                &cancel,
            )
            .unwrap();
            if mode == "before-promotion" {
                // Simulate termination between the synced intent and rename.
                log_record(
                    &mut journal,
                    &JournalRecord::Move {
                        from: relative_path(root, &new).unwrap(),
                        to: relative_path(root, &dest).unwrap(),
                        sha256: fingerprint(&new, None).unwrap().unwrap(),
                    },
                )
                .unwrap();
            } else {
                move_recorded(
                    root,
                    &stage,
                    &new,
                    &dest,
                    &mut layout,
                    &mut journal,
                    &cancel,
                )
                .unwrap();
                let slot = root.join("quarantine/.tmp-fixture");
                std::fs::create_dir_all(&slot).unwrap();
                let quarantined = slot.join("extra.jar");
                move_recorded(
                    root,
                    &stage,
                    &extra,
                    &quarantined,
                    &mut layout,
                    &mut journal,
                    &cancel,
                )
                .unwrap();
                if mode == "during-undo" {
                    std::fs::rename(&quarantined, &extra).unwrap();
                    log_record(&mut journal, &JournalRecord::Undo { index: 2 }).unwrap();
                    // Interrupted after inverse rename but before its Undo marker.
                    std::fs::rename(&dest, &new).unwrap();
                } else if mode == "tampered" {
                    std::fs::write(&old, b"tampered backup").unwrap();
                }
            }
            drop(journal);
            let result = check_pending_commit(root);
            if mode == "tampered" {
                assert!(result.unwrap_err().contains("manual recovery"));
                assert_eq!(std::fs::read(&dest).unwrap(), b"updated artifact");
                assert_eq!(std::fs::read(&old).unwrap(), b"tampered backup");
                assert!(stage.exists());
            } else {
                result.unwrap();
                assert_eq!(std::fs::read(&dest).unwrap(), b"previous verified artifact");
                assert_eq!(std::fs::read(&extra).unwrap(), b"unknown mod");
                assert!(!stage.exists());
                assert!(check_pending_commit(root).is_ok());
            }
        }
    }
    #[test]
    fn installation_lock_prevents_parallel_recovery() {
        let root = tempfile::tempdir().unwrap();
        let first = installation_lock(root.path()).unwrap();
        assert!(installation_lock(root.path()).is_err());
        drop(first);
        assert!(installation_lock(root.path()).is_ok());
    }
    #[cfg(unix)]
    #[test]
    fn installation_root_rejects_symlink_ancestors() {
        let parent = tempfile::tempdir().unwrap();
        let real = parent.path().join("real");
        std::fs::create_dir(&real).unwrap();
        let alias = parent.path().join("alias");
        std::os::unix::fs::symlink(&real, &alias).unwrap();
        assert!(installation_lock(&alias).is_err());
        assert!(installation_lock(&alias.join("child")).is_err());
        assert!(!real.join(".install.lock").exists());
        assert!(!real.join("child").exists());
    }
    #[test]
    fn downloads_overlap_but_remain_bounded() {
        use std::io::{Read, Write};
        let root = tempfile::tempdir().unwrap();
        let listener = std::net::TcpListener::bind("127.0.0.1:0").unwrap();
        listener.set_nonblocking(true).unwrap();
        let url = format!("http://{}/fixture", listener.local_addr().unwrap());
        let server = std::thread::spawn(move || {
            // The client must open four connections before receiving any body.
            // A fifth must not be opened until at least one batch completes.
            let mut connections = Vec::new();
            let deadline = std::time::Instant::now() + std::time::Duration::from_secs(5);
            for _ in 0..4 {
                loop {
                    match listener.accept() {
                        Ok((mut conn, _)) => {
                            conn.set_nonblocking(false).unwrap();
                            conn.set_read_timeout(Some(std::time::Duration::from_secs(2)))
                                .unwrap();
                            let mut req = Vec::new();
                            while !req.ends_with(b"\r\n\r\n") {
                                let mut byte = [0];
                                conn.read_exact(&mut byte).unwrap();
                                req.push(byte[0]);
                            }
                            let index: usize = std::str::from_utf8(&req)
                                .unwrap()
                                .lines()
                                .next()
                                .unwrap()
                                .split_whitespace()
                                .nth(1)
                                .unwrap()
                                .rsplit('/')
                                .next()
                                .unwrap()
                                .parse()
                                .unwrap();
                            connections.push((conn, index));
                            break;
                        }
                        Err(e)
                            if e.kind() == std::io::ErrorKind::WouldBlock
                                && std::time::Instant::now() < deadline =>
                        {
                            std::thread::sleep(std::time::Duration::from_millis(5))
                        }
                        Err(e) => panic!("{e}"),
                    }
                }
            }
            assert!(listener.accept().is_err());
            for (mut conn, index) in connections {
                write!(
                    conn,
                    "HTTP/1.1 200 OK\r\nContent-Length: 1\r\nConnection: close\r\n\r\n{index}"
                )
                .unwrap();
            }
            loop {
                match listener.accept() {
                    Ok((mut conn, _)) => {
                        conn.set_nonblocking(false).unwrap();
                        conn.set_read_timeout(Some(std::time::Duration::from_secs(2)))
                            .unwrap();
                        let mut req = [0; 2048];
                        let _ = conn.read(&mut req).unwrap();
                        conn.write_all(
                            b"HTTP/1.1 200 OK\r\nContent-Length: 1\r\nConnection: close\r\n\r\n4",
                        )
                        .unwrap();
                        break;
                    }
                    Err(e)
                        if e.kind() == std::io::ErrorKind::WouldBlock
                            && std::time::Instant::now() < deadline =>
                    {
                        std::thread::sleep(std::time::Duration::from_millis(5))
                    }
                    Err(e) => panic!("{e}"),
                }
            }
        });
        let plan = fixture_plan(
            (0..5)
                .map(|i| {
                    fixture_artifact(
                        &format!("libraries/fixture/{i}"),
                        &format!("{url}/{i}"),
                        i.to_string().as_bytes(),
                    )
                })
                .collect(),
        );
        let mut final_progress = (0, 0, 0);
        tauri::async_runtime::block_on(install(
            &crate::download::client().unwrap(),
            root.path(),
            &plan,
            true,
            &AtomicBool::new(false),
            |i, n, total, _| {
                assert!(i <= 5 && n <= total);
                final_progress = (i, n, total);
            },
        ))
        .unwrap();
        server.join().unwrap();
        assert_eq!(final_progress, (5, 5, 5));
        for i in 0..5 {
            assert_eq!(
                std::fs::read(root.path().join(format!("libraries/fixture/{i}"))).unwrap(),
                i.to_string().as_bytes()
            );
        }
    }
    #[test]
    fn promotion_failure_restores_original_and_removes_new_files() {
        let root = tempfile::tempdir().unwrap();
        let stage = tempfile::tempdir_in(root.path()).unwrap();
        std::fs::create_dir(root.path().join("libraries")).unwrap();
        std::fs::write(root.path().join("libraries/old.jar"), b"old").unwrap();
        std::fs::write(stage.path().join("new-0"), b"updated").unwrap();
        std::fs::write(stage.path().join("new-1"), b"added").unwrap();
        let plan = fixture_plan(vec![
            fixture_artifact("libraries/old.jar", "", b"updated"),
            fixture_artifact("libraries/added.jar", "", b"added"),
            fixture_artifact("libraries/missing.jar", "", b"missing"),
        ]);
        let changed: Vec<_> = plan.artifacts.iter().enumerate().collect();
        assert!(promote(root.path(), stage, &changed, &plan, &AtomicBool::new(false)).is_err());
        assert_eq!(
            std::fs::read(root.path().join("libraries/old.jar")).unwrap(),
            b"old"
        );
        assert!(!root.path().join("libraries/added.jar").exists());
        assert!(!root.path().join("libraries/missing.jar").exists());
    }
    #[test]
    fn rules() {
        assert!(!allowed(
            &serde_json::json!({"rules":[{"action":"allow","features":{"is_demo_user":true}}]})
        ));
    }

    #[test]
    fn game_diagnostics_hide_known_and_named_credentials_without_dropping_normal_output() {
        let input = "[INFO] --accessToken secret-42 access_token=other-token Authorization: Bearer another-token password=hidden text=ready";
        let safe = redact_game_output(input, "secret-42");
        for secret in ["secret-42", "other-token", "another-token", "hidden"] {
            assert!(!safe.contains(secret), "secret leaked in diagnostic output");
        }
        assert!(safe.contains("[INFO]"));
        assert!(safe.contains("text=ready"));
        assert_eq!(
            redact_game_output("ordinary game log", ""),
            "ordinary game log"
        );
        assert_eq!(
            redact_game_output("{\"refresh_token\":\"private\"}", ""),
            "{\"refresh_token\":\"[REDACTED]\"}"
        );
    }
}
