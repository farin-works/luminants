use ed25519_dalek::{Signature, Verifier, VerifyingKey};
use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};
use std::collections::{BTreeMap, BTreeSet};
use url::Url;

pub type Res<T> = Result<T, String>;
#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
pub struct Manifest {
    pub schema_version: u32,
    pub revision: String,
    /// Monotonically increasing signed release sequence for rollback protection.
    pub revision_number: u64,
    pub channel: String,
    pub min_launcher_version: String,
    pub minecraft: Minecraft,
    pub mods: Vec<Mod>,
    pub resource_packs: Packs,
    pub appearance: Appearance,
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
#[serde(deny_unknown_fields)]
pub struct Appearance {
    pub background: Background,
}
#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct Background {
    pub url: String,
    pub sha256: String,
}
#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
pub struct Security {
    pub unknown_mods: String,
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
fn approved_asset_origin(url: &Url, debug: bool, is_mod: bool) -> Res<()> {
    if debug && loopback(url) {
        return Ok(());
    }
    let hostname = url
        .host_str()
        .ok_or("Artifact download URL requires a hostname")?;
    if is_mod && hostname == "cdn.modrinth.com" {
        return Ok(());
    }
    let configured = option_env!("LUMINANTS_ASSET_HOSTS").unwrap_or("");
    let allowed = configured.split(',').any(|candidate| {
        let candidate = candidate.trim();
        !candidate.is_empty()
            && candidate
                .bytes()
                .all(|b| b.is_ascii_lowercase() || b.is_ascii_digit() || b == b'.' || b == b'-')
            && hostname == candidate
    });
    if !allowed {
        return Err("Artifact download host is not approved by this launcher build".into());
    }
    Ok(())
}
impl Manifest {
    pub fn validate(&self, debug: bool) -> Res<()> {
        if self.schema_version != 1
            || self.revision_number == 0
            || self.revision.is_empty()
            || self.revision.len() > 128
            || !self
                .revision
                .bytes()
                .all(|b| b.is_ascii_alphanumeric() || b"-_.".contains(&b))
            || self.channel != "stable"
            || self.minecraft.version != "26.2"
            || self.minecraft.loader != "fabric"
            || self.minecraft.loader_version != "0.20.1"
            || self.minecraft.java_major != 25
            || self.security.unknown_mods != "quarantine"
        {
            return Err("Unsupported manifest configuration".into());
        }
        let min = semver::Version::parse(&self.min_launcher_version).map_err(|e| e.to_string())?;
        if min > semver::Version::parse(env!("CARGO_PKG_VERSION")).unwrap() {
            return Err("Launcher update required".into());
        }
        let expected: BTreeSet<_> = [
            "fabric-api",
            "sodium",
            "iris",
            "entity-culling",
            "ferritecore",
            "lithium",
            "immediatelyfast",
        ]
        .into_iter()
        .collect();
        let actual: BTreeSet<_> = self.mods.iter().map(|m| m.id.as_str()).collect();
        if actual != expected || self.mods.len() != expected.len() {
            return Err("Invalid approved mod list".into());
        }
        for (list, is_mod) in [(&self.mods, true), (&self.resource_packs.managed, false)] {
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
                let url = validate_url(&m.url, debug)?;
                approved_asset_origin(&url, debug, is_mod)?;
            }
        }
        let background = validate_url(&self.appearance.background.url, debug)?;
        approved_asset_origin(&background, debug, false)?;
        if !hash_ok(&self.appearance.background.sha256, 64) {
            return Err("Invalid background hash".into());
        }
        Ok(())
    }
}
fn trusted_keys() -> Res<BTreeMap<String, VerifyingKey>> {
    let mut keys = BTreeMap::new();
    if let Some(encoded) = option_env!("LUMINANTS_MANIFEST_PUBLIC_KEYS") {
        for pair in encoded.split(',') {
            let (name, value) = pair.split_once('=').ok_or("Invalid trusted key list")?;
            if !safe_id(name) || name.len() > 64 || keys.contains_key(name) {
                return Err("Duplicate or invalid trusted key ID".into());
            }
            let bytes: [u8; 32] = hex::decode(value)
                .map_err(|_| "Invalid embedded key")?
                .try_into()
                .map_err(|_| "Invalid embedded key length")?;
            keys.insert(
                name.to_owned(),
                VerifyingKey::from_bytes(&bytes).map_err(|_| "Invalid embedded key")?,
            );
        }
    }
    if let Some(value) = option_env!("LUMINANTS_MANIFEST_PUBLIC_KEY") {
        let bytes: [u8; 32] = hex::decode(value)
            .map_err(|_| "Invalid legacy embedded key")?
            .try_into()
            .map_err(|_| "Invalid legacy embedded key length")?;
        if keys
            .insert(
                "default".into(),
                VerifyingKey::from_bytes(&bytes).map_err(|_| "Invalid legacy embedded key")?,
            )
            .is_some()
        {
            return Err("Conflicting trusted default key".into());
        }
    }
    if keys.is_empty() {
        return Err("No embedded manifest verification key".into());
    }
    Ok(keys)
}
pub fn has_embedded_keys() -> bool {
    trusted_keys().is_ok()
}
fn verify_detached_signature(
    keys: &BTreeMap<String, VerifyingKey>,
    bytes: &[u8],
    signature: Option<&str>,
    key_id: Option<&str>,
) -> Res<()> {
    let name = key_id.unwrap_or("default");
    let key = keys.get(name).ok_or("Untrusted manifest signing key ID")?;
    let sig = hex::decode(signature.ok_or("Missing manifest signature")?)
        .map_err(|_| "Invalid signature encoding")?;
    let sig = Signature::from_slice(&sig).map_err(|_| "Invalid signature length")?;
    key.verify(bytes, &sig)
        .map_err(|_| "Manifest signature verification failed".into())
}
pub fn parse_with_key(
    bytes: &[u8],
    signature: Option<&str>,
    key_id: Option<&str>,
    url: &Url,
) -> Res<Manifest> {
    let debug = cfg!(debug_assertions) && loopback(url);
    if !debug {
        let keys = trusted_keys()?;
        verify_detached_signature(&keys, bytes, signature, key_id)?;
    }
    let m: Manifest = serde_json::from_slice(bytes).map_err(|e| e.to_string())?;
    m.validate(debug)?;
    Ok(m)
}
#[derive(Clone, Debug, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
pub struct RevisionFloor {
    pub schema_version: u32,
    pub channel: String,
    pub revision_number: u64,
    pub sha256: String,
}
impl RevisionFloor {
    pub fn from_manifest(manifest: &Manifest, verified_body: &[u8]) -> Self {
        Self {
            schema_version: 1,
            channel: manifest.channel.clone(),
            revision_number: manifest.revision_number,
            sha256: hex::encode(Sha256::digest(verified_body)),
        }
    }
    pub fn check(&self, previous: Option<&Self>) -> Res<()> {
        if !self.sha256.bytes().all(|b| b.is_ascii_hexdigit()) || self.sha256.len() != 64 {
            return Err("Invalid release fingerprint".into());
        }
        if let Some(old) = previous {
            if old.schema_version != 1 || old.channel != self.channel || !hash_ok(&old.sha256, 64) {
                return Err("Invalid local manifest revision history".into());
            }
            if self.revision_number < old.revision_number {
                return Err("Manifest rollback rejected: lower signed revision number".into());
            }
            if self.revision_number == old.revision_number && self.sha256 != old.sha256 {
                return Err("Conflicting signed manifest for an existing revision number".into());
            }
        }
        Ok(())
    }
}
#[cfg(test)]
mod tests {
    use super::*;
    use ed25519_dalek::{Signer, SigningKey};
    #[test]
    fn mock_manifest() {
        let m: Manifest = serde_json::from_str(include_str!("../../mock/manifest.json")).unwrap();
        m.validate(true).unwrap();
        assert!(m.validate(false).is_err());
    }
    #[test]
    fn unsafe_url() {
        assert!(validate_url("http://example.org/a", true).is_err());
        assert!(validate_url("https://a:b@example.org", false).is_err());
        assert!(validate_url("http://127.0.0.1:8765/a", true).is_ok());
        let modrinth = Url::parse("https://cdn.modrinth.com/data/test.jar").unwrap();
        assert!(approved_asset_origin(&modrinth, false, true).is_ok());
        let other = Url::parse("https://attacker.example/download.jar").unwrap();
        assert!(approved_asset_origin(&other, false, true).is_err());
    }
    #[test]
    fn revision_floor_rejects_downgrade_and_equivocation() {
        let m: Manifest = serde_json::from_str(include_str!("../../mock/manifest.json")).unwrap();
        let old = RevisionFloor::from_manifest(&m, b"signed-one");
        let next = RevisionFloor {
            revision_number: old.revision_number + 1,
            ..old.clone()
        };
        assert!(next.check(Some(&old)).is_ok());
        assert!(old.check(Some(&next)).is_err());
        let fake = RevisionFloor {
            sha256: hex::encode(Sha256::digest(b"signed-other")),
            ..old.clone()
        };
        assert!(fake.check(Some(&old)).is_err());
    }
    #[test]
    fn signature_rotation_uses_only_pinned_public_keys() {
        let old = SigningKey::from_bytes(&[17u8; 32]);
        let next = SigningKey::from_bytes(&[42u8; 32]);
        let keys = BTreeMap::from([
            ("old".to_string(), old.verifying_key()),
            ("next".to_string(), next.verifying_key()),
        ]);
        let bytes = b"synthetic signed manifest fixture";
        let old_signature = hex::encode(old.sign(bytes).to_bytes());
        let new_signature = hex::encode(next.sign(bytes).to_bytes());
        assert!(verify_detached_signature(&keys, bytes, Some(&old_signature), Some("old")).is_ok());
        assert!(
            verify_detached_signature(&keys, bytes, Some(&new_signature), Some("next")).is_ok()
        );
        assert!(
            verify_detached_signature(&keys, bytes, Some(&old_signature), Some("next")).is_err()
        );
        assert!(
            verify_detached_signature(&keys, bytes, Some(&new_signature), Some("other")).is_err()
        );
        assert!(
            verify_detached_signature(&keys, b"modified", Some(&old_signature), Some("old"))
                .is_err()
        );
    }
}
