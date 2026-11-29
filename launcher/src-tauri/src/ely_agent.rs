//! Managed authlib-injector release for Ely.by Minecraft sessions.
//! Version and digest are pinned to the upstream release manifest (build 56).

use crate::manifest::Res;
use sha2::{Digest, Sha256};
use std::{
    io::Write,
    path::{Path, PathBuf},
    time::Duration,
};

const AGENT_VERSION: &str = "1.2.8";
const AGENT_URL: &str = "https://authlib-injector.yushi.moe/artifact/56/authlib-injector-1.2.8.jar";
const AGENT_SHA256: &str = "9c7f4343e6c82034958ffb48c14a2cb0c85928be7283103ce17da00c6d5a7b10";
const MAX_AGENT_SIZE: usize = 8 * 1024 * 1024;
pub const AGENT_REPAIR_REQUIRED: &str = "AUTHLIB_REPAIR_REQUIRED";

fn valid_agent(bytes: &[u8]) -> bool {
    bytes.len() >= 16 * 1024
        && bytes.len() <= MAX_AGENT_SIZE
        && bytes.starts_with(b"PK\x03\x04")
        && hex::encode(Sha256::digest(bytes)) == AGENT_SHA256
}

fn agent_path(game_dir: &Path) -> Res<PathBuf> {
    crate::download::check_root(game_dir)?;
    crate::download::safe_join(
        game_dir,
        &format!("cache/authlib-injector-{AGENT_VERSION}.jar"),
    )
}

fn cached_agent_valid(jar: &Path) -> bool {
    let Ok(metadata) = std::fs::symlink_metadata(jar) else {
        return false;
    };
    // Reject large/malformed files before reading them into memory. The
    // resolved path is also checked against symlinks and Windows reparse points.
    metadata.is_file()
        && (16 * 1024..=MAX_AGENT_SIZE as u64).contains(&metadata.len())
        && std::fs::read(jar).is_ok_and(|bytes| valid_agent(&bytes))
}

/// Offline verification only. Installation and repair are the *only* phases
/// allowed to download this dependency; launching a verified game never does.
pub fn verified_agent_path(game_dir: &Path) -> Res<PathBuf> {
    let jar = agent_path(game_dir)?;
    cached_agent_valid(&jar)
        .then_some(jar)
        .ok_or_else(|| AGENT_REPAIR_REQUIRED.into())
}

/// Return a locally verified jar. Existing corrupt bytes are replaced with an
/// independently downloaded, digest-verified copy; they are never executed.
pub async fn ensure_agent(client: &reqwest::Client, game_dir: &Path) -> Res<PathBuf> {
    crate::download::check_root(game_dir)?;
    let folder = crate::download::safe_join(game_dir, "cache")?;
    std::fs::create_dir_all(&folder).map_err(|_| "Could not create authlib cache")?;
    let jar = agent_path(game_dir)?;
    if cached_agent_valid(&jar) {
        return Ok(jar);
    }

    // The download client only permits same-origin HTTPS redirects. Set a
    // separate small deadline: an unavailable release must not hang installation.
    let mut response = client
        .get(AGENT_URL)
        .timeout(Duration::from_secs(30))
        .send()
        .await
        .map_err(|_| "Cannot download verified authlib-injector")?;
    if !response.status().is_success()
        || response
            .content_length()
            .is_some_and(|size| size > MAX_AGENT_SIZE as u64)
    {
        return Err("Authlib-injector release unavailable".into());
    }
    let mut bytes = Vec::new();
    while let Some(chunk) = response
        .chunk()
        .await
        .map_err(|_| "Authlib-injector download interrupted")?
    {
        if chunk.len() > MAX_AGENT_SIZE.saturating_sub(bytes.len()) {
            return Err("Authlib-injector archive exceeds limit".into());
        }
        bytes.extend_from_slice(&chunk);
    }
    if !valid_agent(&bytes) {
        return Err("Authlib-injector SHA-256 verification failed".into());
    }
    let mut tmp =
        tempfile::NamedTempFile::new_in(&folder).map_err(|_| "Cannot stage authlib-injector")?;
    tmp.write_all(&bytes)
        .map_err(|_| "Cannot write authlib-injector")?;
    tmp.as_file()
        .sync_all()
        .map_err(|_| "Cannot sync authlib-injector")?;
    // Check again in case a concurrent operation changed the cached path.
    crate::download::safe_join(
        game_dir,
        &format!("cache/authlib-injector-{AGENT_VERSION}.jar"),
    )?;
    tmp.persist(&jar)
        .map_err(|_| "Cannot install authlib-injector")?;
    Ok(jar)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn rejects_unverified_agent_and_malformed_jar() {
        assert!(!valid_agent(b""));
        assert!(!valid_agent(&vec![0; 32 * 1024]));
        let mut fake_jar = vec![0; 32 * 1024];
        fake_jar[..4].copy_from_slice(b"PK\x03\x04");
        assert!(!valid_agent(&fake_jar));
    }

    #[test]
    fn release_is_immutable_and_uses_https() {
        assert_eq!(AGENT_VERSION, "1.2.8");
        assert!(AGENT_URL.starts_with("https://authlib-injector.yushi.moe/artifact/56/"));
        assert_eq!(AGENT_SHA256.len(), 64);
    }

    #[test]
    fn offline_launch_verification_rejects_missing_and_corrupt_agent() {
        let game = tempfile::tempdir().unwrap();
        assert_eq!(
            verified_agent_path(game.path()).unwrap_err(),
            AGENT_REPAIR_REQUIRED
        );
        std::fs::create_dir(game.path().join("cache")).unwrap();
        let jar = game.path().join("cache/authlib-injector-1.2.8.jar");
        let mut fake = vec![0; 32 * 1024];
        fake[..4].copy_from_slice(b"PK\x03\x04");
        std::fs::write(&jar, fake).unwrap();
        assert_eq!(
            verified_agent_path(game.path()).unwrap_err(),
            AGENT_REPAIR_REQUIRED
        );
        // A sparse oversized file must be rejected without attempting to
        // allocate and hash its full contents.
        std::fs::File::options()
            .write(true)
            .open(jar)
            .unwrap()
            .set_len(MAX_AGENT_SIZE as u64 + 1)
            .unwrap();
        assert_eq!(
            verified_agent_path(game.path()).unwrap_err(),
            AGENT_REPAIR_REQUIRED
        );
    }
}
