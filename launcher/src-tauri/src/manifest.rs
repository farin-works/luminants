use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha512};
use std::collections::BTreeSet;
use url::Url;

pub type Res<T> = Result<T, String>;
pub(crate) const BUNDLED_URL: &str = "bundled:luminants";
pub(crate) const BUNDLED_PATH: &str = "mods/luminants.jar";
pub(crate) const BUNDLED_JAR: &[u8] = include_bytes!("../resources/luminants-fabric.jar");

/// Validate the actual compile-time payload, never a local or downloaded JAR.
pub(crate) fn verify_embedded_pin(hash: &str, size: Option<u64>) -> Res<()> {
    if size != Some(BUNDLED_JAR.len() as u64)
        || !hex::encode(Sha512::digest(BUNDLED_JAR)).eq_ignore_ascii_case(hash)
    {
        return Err("Embedded Luminants JAR does not match its release pin".into());
    }
    Ok(())
}
#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
pub struct Manifest {
    pub schema_version: u32,
    pub revision: String,
    /// Game build revision; upgraded only with a new launcher release.
    pub revision_number: u64,
    pub channel: String,
    pub min_launcher_version: String,
    pub minecraft: Minecraft,
    pub mods: Vec<Mod>,
    pub resource_packs: Packs,
    pub security: Security,
}
#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
pub struct Minecraft {
    pub version: String,
    pub loader: String,
    pub loader_version: String,
    pub java_major: u32,
}
#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct Mod {
    pub id: String,
    pub version: String,
    pub url: String,
    pub sha512: String,
    pub size: u64,
}
#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
pub struct Packs {
    pub managed: Vec<Mod>,
    pub allow_user_packs: bool,
}
#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
pub struct Security {
    pub unknown_mods: String,
    #[serde(default)]
    pub asset_hosts: Vec<String>,
}
pub fn loopback(url: &Url) -> bool {
    matches!(url.host_str(), Some("127.0.0.1" | "[::1]" | "localhost"))
}
pub fn validate_url(raw: &str, debug: bool) -> Res<Url> {
    let u = Url::parse(raw).map_err(|e| e.to_string())?;
    if !u.username().is_empty()
        || u.password().is_some()
        || u.fragment().is_some()
        || u.host().is_none()
    {
        return Err("Invalid artifact URL".into());
    }
    if u.scheme() != "https" && !(debug && u.scheme() == "http" && loopback(&u)) {
        return Err("HTTPS required".into());
    }
    Ok(u)
}
pub fn hash_ok(s: &str, len: usize) -> bool {
    s.len() == len && s.bytes().all(|b| b.is_ascii_hexdigit())
}
pub fn safe_id(s: &str) -> bool {
    !s.is_empty()
        && s.len() <= 100
        && s.bytes()
            .all(|b| b.is_ascii_lowercase() || b.is_ascii_digit() || b == b'-' || b == b'_')
}
fn safe_version(s: &str) -> bool {
    !s.is_empty()
        && s.len() <= 64
        && s.bytes()
            .all(|b| b.is_ascii_alphanumeric() || b"._+-".contains(&b))
}
fn approved_asset_origin(url: &Url, hosts: &[String]) -> Res<()> {
    let hostname = url
        .host_str()
        .ok_or("Artifact download URL requires a hostname")?;
    if !hosts.iter().any(|allowed| allowed == hostname) {
        return Err("Artifact download host is not approved by this launcher build".into());
    }
    Ok(())
}
impl Manifest {
    pub fn validate(&self) -> Res<()> {
        if self.schema_version != 1
            || self.revision_number == 0
            || self.revision.is_empty()
            || self.revision.len() > 128
            || !self
                .revision
                .bytes()
                .all(|b| b.is_ascii_alphanumeric() || b"-_.".contains(&b))
            || !matches!(self.channel.as_str(), "stable" | "experimental")
            || !safe_version(&self.minecraft.version)
            || self.minecraft.loader != "fabric"
            || !safe_version(&self.minecraft.loader_version)
            // Runtime provisioning currently supports Java 25 only.
            || self.minecraft.java_major != 25
            || self.security.unknown_mods != "quarantine"
        {
            return Err("Unsupported manifest configuration".into());
        }
        let min = semver::Version::parse(&self.min_launcher_version).map_err(|e| e.to_string())?;
        if min > semver::Version::parse(env!("CARGO_PKG_VERSION")).unwrap() {
            return Err("Launcher update required".into());
        }
        if self.mods.is_empty() || self.mods.len() > 64 || self.resource_packs.managed.len() > 64 {
            return Err("Invalid bundled mod or resource pack count".into());
        }
        if self.security.asset_hosts.is_empty()
            || self.security.asset_hosts.iter().any(|host| {
                host.is_empty()
                    || host.len() > 253
                    || host.starts_with('.')
                    || host.ends_with('.')
                    || !host.contains('.')
                    || !host.bytes().all(|b| {
                        b.is_ascii_lowercase() || b.is_ascii_digit() || b == b'.' || b == b'-'
                    })
            })
        {
            return Err("Invalid bundled artifact host list".into());
        }
        for (is_mod, list) in [(true, &self.mods), (false, &self.resource_packs.managed)] {
            let mut seen = BTreeSet::new();
            for m in list {
                if !safe_id(&m.id)
                    || !seen.insert(&m.id)
                    || m.version.is_empty()
                    || m.size == 0
                    || m.size > 1024 * 1024 * 1024
                    || !hash_ok(&m.sha512, 128)
                {
                    return Err("Invalid artifact pin".into());
                }
                if is_mod && m.id == "luminants" {
                    if m.url != BUNDLED_URL || self.revision_number < 1000 {
                        return Err("Invalid Luminants bundled mod source or revision".into());
                    }
                    verify_embedded_pin(&m.sha512, Some(m.size))?;
                    continue;
                }
                let url = validate_url(&m.url, false)?;
                approved_asset_origin(&url, &self.security.asset_hosts)?;
            }
        }
        Ok(())
    }
}
/// The authoritative game build ships inside the launcher binary. Updating
/// src/assets/manifest.json requires building and distributing a new launcher.
pub fn bundled_manifest() -> Res<Manifest> {
    let manifest: Manifest = serde_json::from_str(include_str!("../../src/assets/manifest.json"))
        .map_err(|e| format!("Invalid bundled game manifest: {e}"))?;
    manifest.validate()?;
    if !manifest
        .mods
        .iter()
        .any(|m| m.id == "luminants" && m.url == BUNDLED_URL)
    {
        return Err("Missing bundled Luminants mod".into());
    }
    Ok(manifest)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn bundled_manifest_is_valid_and_pinned() {
        let manifest = bundled_manifest().unwrap();
        assert_eq!(manifest.minecraft.version, "26.2");
        assert_eq!(manifest.minecraft.loader_version, "0.20.1");
        assert_eq!(manifest.minecraft.java_major, 25);
        assert_eq!(manifest.mods.len(), 8);
        assert_eq!(manifest.security.asset_hosts, ["cdn.modrinth.com"]);
    }

    #[test]
    fn only_explicitly_supported_release_channels_are_accepted() {
        let mut manifest = bundled_manifest().unwrap();
        for channel in ["stable", "experimental"] {
            manifest.channel = channel.to_owned();
            assert!(manifest.validate().is_ok(), "channel {channel} rejected");
        }
        for channel in ["", "beta", "Experimental", "experimental/../stable"] {
            manifest.channel = channel.to_owned();
            assert!(manifest.validate().is_err(), "channel {channel} accepted");
        }
    }

    #[test]
    fn unsafe_url_and_untrusted_artifacts() {
        assert!(validate_url("http://example.org/a", true).is_err());
        assert!(validate_url("https://a:b@example.org", false).is_err());
        assert!(validate_url("http://127.0.0.1:8765/a", true).is_ok());
        let modrinth = Url::parse("https://cdn.modrinth.com/data/test.jar").unwrap();
        let hosts = vec!["cdn.modrinth.com".to_string()];
        assert!(approved_asset_origin(&modrinth, &hosts).is_ok());
        let other = Url::parse("https://attacker.example/download.jar").unwrap();
        assert!(approved_asset_origin(&other, &hosts).is_err());
        let mut manifest = bundled_manifest().unwrap();
        manifest.mods[0].url = "https://attacker.example/evil.jar".into();
        assert!(manifest.validate().is_err());
        manifest = bundled_manifest().unwrap();
        manifest.security.asset_hosts.push("*.example.org".into());
        assert!(manifest.validate().is_err());
        manifest = bundled_manifest().unwrap();
        manifest.mods[0].url = "file:///tmp/untrusted.jar".into();
        assert!(manifest.validate().is_err());
    }

    #[test]
    fn embedded_source_is_restricted_and_verified() {
        let manifest = bundled_manifest().unwrap();
        let idx = manifest
            .mods
            .iter()
            .position(|m| m.id == "luminants")
            .unwrap();
        for (url, id) in [
            ("bundled:other", "luminants"),
            ("bundled:luminants", "foreign"),
            ("https://cdn.modrinth.com/fake.jar", "luminants"),
        ] {
            let mut invalid = manifest.clone();
            invalid.mods[idx].url = url.into();
            invalid.mods[idx].id = id.into();
            assert!(invalid.validate().is_err());
        }
        let mut invalid = manifest.clone();
        invalid.mods[idx].sha512 = "0".repeat(128);
        assert!(invalid.validate().is_err());
        let mut invalid = manifest.clone();
        invalid.mods[idx].size += 1;
        assert!(invalid.validate().is_err());
        let mut invalid = manifest.clone();
        invalid.revision_number = 999;
        assert!(invalid.validate().is_err());
        let mut invalid = manifest.clone();
        invalid
            .resource_packs
            .managed
            .push(invalid.mods[idx].clone());
        assert!(invalid.validate().is_err());
    }

    #[test]
    fn changed_bundle_revision_and_mods_are_revalidated() {
        let manifest = bundled_manifest().unwrap();
        let mut modified = manifest.clone();
        modified.revision_number += 1;
        modified.mods.pop();
        assert!(modified.validate().is_ok());
        let mut duplicate = manifest.clone();
        duplicate.mods.push(duplicate.mods[0].clone());
        assert!(duplicate.validate().is_err());
        let mut invalid = manifest.clone();
        invalid.minecraft.version = "../forbidden".into();
        assert!(invalid.validate().is_err());
        invalid = manifest.clone();
        invalid.minecraft.java_major = 21;
        assert!(invalid.validate().is_err());
    }
}
