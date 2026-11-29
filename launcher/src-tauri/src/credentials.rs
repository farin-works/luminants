//! Native credential storage. No file, environment, or mock fallback.
use crate::manifest::Res;
use serde::{Deserialize, Serialize};

const SERVICE: &str = "cc.luminants.launcher.microsoft";
const USER: &str = "active-account-v1";
// Windows Credential Manager generic credential blob limit. Use UTF-8 bytes
// rather than the keyring password API (which uses UTF-16 on Windows).
const MAX_BLOB: usize = 2560;

#[derive(Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
pub(crate) struct SavedRefresh {
    pub(crate) client_id: String,
    pub(crate) uuid: String,
    pub(crate) refresh_token: String,
}

trait Store {
    fn read(&self) -> Res<Option<Vec<u8>>>;
    fn write(&self, bytes: &[u8]) -> Res<()>;
    fn delete(&self) -> Res<()>;
}

#[cfg(any(target_os = "linux", target_os = "windows"))]
struct NativeStore(keyring::Entry);

#[cfg(any(target_os = "linux", target_os = "windows"))]
impl NativeStore {
    fn open() -> Res<Self> {
        keyring::Entry::new(SERVICE, USER)
            .map(Self)
            .map_err(|_| "Could not open the system credential store".into())
    }
}

#[cfg(any(target_os = "linux", target_os = "windows"))]
impl Store for NativeStore {
    fn read(&self) -> Res<Option<Vec<u8>>> {
        match self.0.get_secret() {
            Ok(bytes) => Ok(Some(bytes)),
            Err(keyring::Error::NoEntry) => Ok(None),
            Err(_) => Err("Could not read the system credential store".into()),
        }
    }

    fn write(&self, bytes: &[u8]) -> Res<()> {
        self.0
            .set_secret(bytes)
            .map_err(|_| "Could not save credentials in the system credential store".into())
    }

    fn delete(&self) -> Res<()> {
        match self.0.delete_credential() {
            Ok(()) | Err(keyring::Error::NoEntry) => Ok(()),
            Err(_) => Err("Could not remove credentials from the system credential store".into()),
        }
    }
}

fn validate(value: &SavedRefresh) -> Res<()> {
    let id = value.client_id.as_bytes();
    if id.len() != 36
        || !id.iter().enumerate().all(|(index, b)| match index {
            8 | 13 | 18 | 23 => *b == b'-',
            _ => b.is_ascii_hexdigit(),
        })
        || value.uuid.len() != 32
        || !value.uuid.bytes().all(|b| b.is_ascii_hexdigit())
        || value.refresh_token.trim().is_empty()
        || value.refresh_token.len() > MAX_BLOB
    {
        return Err("Invalid saved Microsoft credentials; sign in again".into());
    }
    Ok(())
}

fn load_from(store: &impl Store) -> Res<Option<SavedRefresh>> {
    let Some(bytes) = store.read()? else {
        return Ok(None);
    };
    if bytes.len() > MAX_BLOB {
        return Err("Saved Microsoft credentials are too large".into());
    }
    let value = serde_json::from_slice(&bytes)
        .map_err(|_| "Invalid saved Microsoft credentials; sign in again")?;
    validate(&value)?;
    Ok(Some(value))
}

fn save_to(store: &impl Store, value: &SavedRefresh) -> Res<()> {
    validate(value)?;
    let bytes = serde_json::to_vec(value).map_err(|_| "Could not encode Microsoft credentials")?;
    if bytes.len() > MAX_BLOB {
        return Err("Microsoft credentials exceed the supported system credential size".into());
    }
    store.write(&bytes)
}

#[cfg(any(target_os = "linux", target_os = "windows"))]
pub(crate) async fn load() -> Res<Option<SavedRefresh>> {
    tokio::task::spawn_blocking(|| load_from(&NativeStore::open()?))
        .await
        .map_err(|_| "System credential read failed")?
}

#[cfg(any(target_os = "linux", target_os = "windows"))]
pub(crate) async fn save(value: SavedRefresh) -> Res<()> {
    tokio::task::spawn_blocking(move || save_to(&NativeStore::open()?, &value))
        .await
        .map_err(|_| "System credential write failed")?
}

#[cfg(any(target_os = "linux", target_os = "windows"))]
pub(crate) async fn forget() -> Res<()> {
    tokio::task::spawn_blocking(|| NativeStore::open()?.delete())
        .await
        .map_err(|_| "System credential deletion failed")?
}

#[cfg(not(any(target_os = "linux", target_os = "windows")))]
pub(crate) async fn load() -> Res<Option<SavedRefresh>> {
    Err("System credential storage is unsupported on this platform".into())
}
#[cfg(not(any(target_os = "linux", target_os = "windows")))]
pub(crate) async fn save(_: SavedRefresh) -> Res<()> {
    Err("System credential storage is unsupported on this platform".into())
}
#[cfg(not(any(target_os = "linux", target_os = "windows")))]
pub(crate) async fn forget() -> Res<()> {
    Err("System credential storage is unsupported on this platform".into())
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::cell::{Cell, RefCell};

    #[derive(Default)]
    struct FakeStore {
        bytes: RefCell<Option<Vec<u8>>>,
        fail: Cell<bool>,
    }
    impl Store for FakeStore {
        fn read(&self) -> Res<Option<Vec<u8>>> {
            if self.fail.get() {
                return Err("locked".into());
            }
            Ok(self.bytes.borrow().clone())
        }
        fn write(&self, bytes: &[u8]) -> Res<()> {
            if self.fail.get() {
                return Err("locked".into());
            }
            *self.bytes.borrow_mut() = Some(bytes.to_vec());
            Ok(())
        }
        fn delete(&self) -> Res<()> {
            if self.fail.get() {
                return Err("locked".into());
            }
            *self.bytes.borrow_mut() = None;
            Ok(())
        }
    }

    fn fixture(token: &str) -> SavedRefresh {
        SavedRefresh {
            client_id: "12345678-1234-1234-1234-123456789abc".into(),
            uuid: "0123456789abcdef0123456789abcdef".into(),
            refresh_token: token.into(),
        }
    }

    #[test]
    fn saved_refresh_rotates_and_deletes() {
        let store = FakeStore::default();
        assert!(load_from(&store).unwrap().is_none());
        save_to(&store, &fixture("fixture-old")).unwrap();
        save_to(&store, &fixture("fixture-new")).unwrap();
        let loaded = load_from(&store).unwrap().unwrap();
        assert!(loaded.refresh_token == "fixture-new");
        let raw = store.bytes.borrow();
        let value: serde_json::Value = serde_json::from_slice(raw.as_ref().unwrap()).unwrap();
        assert_eq!(value.as_object().unwrap().len(), 3);
        drop(raw);
        store.delete().unwrap();
        store.delete().unwrap();
        assert!(load_from(&store).unwrap().is_none());
    }

    #[test]
    fn store_failure_and_invalid_payload_fail_closed() {
        let store = FakeStore::default();
        save_to(&store, &fixture("fixture-old")).unwrap();
        store.fail.set(true);
        assert!(load_from(&store).is_err());
        assert!(save_to(&store, &fixture("fixture-new")).is_err());
        assert!(store.delete().is_err());
        store.fail.set(false);
        assert!(load_from(&store).unwrap().unwrap().refresh_token == "fixture-old");
        assert!(save_to(&store, &fixture(&"x".repeat(MAX_BLOB))).is_err());
        assert!(save_to(&store, &fixture("")).is_err());
        *store.bytes.borrow_mut() = Some(b"{\"refresh_token\":\"fixture\"}".to_vec());
        assert!(load_from(&store).is_err());
    }
}
