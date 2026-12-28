#[cfg(feature = "nostr")]
mod unread;

#[cfg(feature = "nostr")]
use nostr::JsonUtil;
use std::sync::{Arc, Mutex};
#[cfg(feature = "nostr")]
use unread::UnreadMessage;
use tokio::runtime::Runtime;

// Wrapper types for FFI boundary
pub struct LotlConfig {
    pub db_path: String,
    /// 32-byte database key, which the app must keep in protected storage
    pub db_key: Vec<u8>,
    pub fingerprint_salt: String,
    pub fingerprint_prefix: String,
}

impl TryFrom<LotlConfig> for lotl::types::LotlConfig {
    type Error = LotlError;

    fn try_from(config: LotlConfig) -> Result<Self, LotlError> {
        let db_key = config
            .db_key
            .try_into()
            .map_err(|_| LotlError::Error("Database key must be 32 bytes".to_string()))?;

        Ok(lotl::types::LotlConfig {
            db_path: config.db_path,
            db_key: Some(db_key),
            fingerprint_salt: config.fingerprint_salt,
            fingerprint_prefix: config.fingerprint_prefix,
        })
    }
}

pub struct ContactInfo {
    pub fingerprint: String,
    pub signal_identity_key: Vec<u8>,
    pub user_alias: Option<String>,
    pub first_seen: i64,
    pub last_updated: i64,
}

impl From<lotl::types::ContactInfo> for ContactInfo {
    fn from(info: lotl::types::ContactInfo) -> Self {
        ContactInfo {
            fingerprint: info.fingerprint,
            signal_identity_key: info.signal_identity_key,
            user_alias: info.user_alias,
            first_seen: info.first_seen,
            last_updated: info.last_updated,
        }
    }
}

pub struct MaintenanceResult {
    pub pre_keys_generated: u32,
    pub signed_pre_key_rotated: bool,
    pub kyber_pre_key_rotated: bool,
}

impl From<lotl::types::MaintenanceResult> for MaintenanceResult {
    fn from(result: lotl::types::MaintenanceResult) -> Self {
        MaintenanceResult {
            pre_keys_generated: result.pre_keys_generated,
            signed_pre_key_rotated: result.signed_pre_key_rotated,
            kyber_pre_key_rotated: result.kyber_pre_key_rotated,
        }
    }
}

// Local error type for FFI boundary
#[derive(Debug, thiserror::Error)]
pub enum LotlError {
    #[error("{0}")]
    Error(String),
}

impl From<lotl::Error> for LotlError {
    fn from(err: lotl::Error) -> Self {
        LotlError::Error(err.to_string())
    }
}

impl From<std::io::Error> for LotlError {
    fn from(err: std::io::Error) -> Self {
        LotlError::Error(err.to_string())
    }
}

// Wrapper types for Nostr integration
#[cfg(feature = "nostr")]
pub struct NostrConfig {
    pub derivation_context: String,
    pub bundle_tag: String,
}

#[cfg(feature = "nostr")]
impl From<NostrConfig> for lotl::integrations::nostr::NostrConfig {
    fn from(config: NostrConfig) -> Self {
        lotl::integrations::nostr::NostrConfig {
            derivation_context: config.derivation_context,
            bundle_tag: config.bundle_tag,
        }
    }
}

#[cfg(feature = "nostr")]
pub struct NostrBundleInfo {
    pub payload: Vec<u8>,
    pub signed_pre_key_id: u32,
    pub kyber_pre_key_id: u32,
}

#[cfg(feature = "nostr")]
impl From<lotl::NostrBundleInfo> for NostrBundleInfo {
    fn from(bundle: lotl::NostrBundleInfo) -> Self {
        NostrBundleInfo {
            payload: bundle.bytes,
            signed_pre_key_id: bundle.signed_pre_key_id,
            kyber_pre_key_id: bundle.kyber_pre_key_id,
        }
    }
}

#[cfg(feature = "nostr")]
pub struct NostrDecryptResult {
    pub fingerprint: String,
    pub plaintext: Vec<u8>,
    pub pre_key_consumed: bool,
    pub is_new_contact: bool,
    /// Sender's own claim, in milliseconds since the Unix epoch
    pub sent_at_ms: u64,
}

#[cfg(feature = "nostr")]
impl From<lotl::NostrDecryptResult> for NostrDecryptResult {
    fn from(result: lotl::NostrDecryptResult) -> Self {
        NostrDecryptResult {
            fingerprint: result.fingerprint,
            plaintext: result.plaintext,
            pre_key_consumed: result.pre_key_consumed,
            is_new_contact: result.is_new_contact,
            sent_at_ms: result.sent_at_ms,
        }
    }
}

#[cfg(feature = "nostr")]
pub enum NostrUnwrapResult {
    Message { message: NostrDecryptResult },
    AlreadyProcessed,
    NotLotl,
}

#[cfg(feature = "nostr")]
impl From<lotl::NostrUnwrapResult> for NostrUnwrapResult {
    fn from(result: lotl::NostrUnwrapResult) -> Self {
        match result {
            lotl::NostrUnwrapResult::Message(message) => {
                NostrUnwrapResult::Message { message: message.into() }
            }
            lotl::NostrUnwrapResult::AlreadyProcessed => NostrUnwrapResult::AlreadyProcessed,
            lotl::NostrUnwrapResult::NotLotl => NostrUnwrapResult::NotLotl,
        }
    }
}

pub struct Lotl {
    inner: Arc<Mutex<lotl::Lotl>>,
    runtime: Arc<Runtime>,
}

impl Lotl {
    pub fn new(config: LotlConfig) -> Result<Self, LotlError> {
        let runtime = Arc::new(
            tokio::runtime::Builder::new_multi_thread()
                .enable_all()
                .build()?,
        );

        let lotl_config = config.try_into()?;
        let inner = runtime.block_on(async { lotl::Lotl::new(lotl_config).await })?;
        #[cfg(feature = "nostr")]
        unread::create_table(&inner)?;

        Ok(Self { inner: Arc::new(Mutex::new(inner)), runtime })
    }

    pub fn get_identity_key(&self) -> Result<Vec<u8>, LotlError> {
        let lotl = self.inner.lock().unwrap();
        Ok(lotl.get_identity_key()?)
    }

    pub fn get_fingerprint(&self) -> Result<String, LotlError> {
        let lotl = self.inner.lock().unwrap();
        Ok(lotl.get_fingerprint()?)
    }

    pub fn generate_prekey_bundle(&self) -> Result<Vec<u8>, LotlError> {
        let mut lotl = self.inner.lock().unwrap();
        Ok(self.runtime.block_on(async { lotl.generate_prekey_bundle().await })?)
    }

    pub fn process_prekey_bundle(
        &self,
        peer_id: String,
        bundle: Vec<u8>,
    ) -> Result<(), LotlError> {
        let mut lotl = self.inner.lock().unwrap();
        Ok(self
            .runtime
            .block_on(async { lotl.process_prekey_bundle(peer_id, &bundle).await })?)
    }

    pub fn encrypt(&self, peer_id: String, plaintext: Vec<u8>) -> Result<Vec<u8>, LotlError> {
        let mut lotl = self.inner.lock().unwrap();
        Ok(self.runtime.block_on(async { lotl.encrypt(peer_id, &plaintext).await })?)
    }

    pub fn decrypt(&self, peer_id: String, ciphertext: Vec<u8>) -> Result<Vec<u8>, LotlError> {
        let mut lotl = self.inner.lock().unwrap();
        Ok(self.runtime.block_on(async { lotl.decrypt(peer_id, &ciphertext).await })?)
    }

    pub fn has_session(&self, peer_id: String) -> bool {
        let lotl = self.inner.lock().unwrap();
        lotl.has_session(peer_id)
    }

    pub fn delete_session(&self, peer_id: String) -> Result<(), LotlError> {
        let mut lotl = self.inner.lock().unwrap();
        Ok(self.runtime.block_on(async { lotl.delete_session(peer_id).await })?)
    }

    pub fn perform_key_maintenance(&self) -> Result<MaintenanceResult, LotlError> {
        let mut lotl = self.inner.lock().unwrap();
        let result = self.runtime.block_on(async { lotl.perform_key_maintenance().await })?;
        Ok(result.into())
    }

    pub fn add_contact(
        &self,
        identity_key: Vec<u8>,
        alias: Option<String>,
    ) -> Result<String, LotlError> {
        let lotl = self.inner.lock().unwrap();
        Ok(lotl.add_contact(&identity_key, alias)?)
    }

    pub fn lookup_contact(&self, fingerprint: String) -> Result<Option<ContactInfo>, LotlError> {
        let lotl = self.inner.lock().unwrap();
        Ok(lotl.lookup_contact(&fingerprint)?.map(|c| c.into()))
    }

    pub fn list_contacts(&self) -> Result<Vec<ContactInfo>, LotlError> {
        let lotl = self.inner.lock().unwrap();
        Ok(lotl.list_contacts()?.into_iter().map(|c| c.into()).collect())
    }

    #[cfg(feature = "nostr")]
    pub fn nostr_public_key(&self, config: NostrConfig) -> Result<String, LotlError> {
        let lotl = self.inner.lock().unwrap();
        Ok(lotl.derive_nostr_keypair(&config.into())?.public_key.to_hex())
    }

    /// Signs an event with the local Nostr key, which never leaves Rust
    #[cfg(feature = "nostr")]
    pub fn sign_nostr_event(
        &self,
        kind: u16,
        tags: Vec<Vec<String>>,
        content: String,
        config: NostrConfig,
    ) -> Result<String, LotlError> {
        let keys = {
            let lotl = self.inner.lock().unwrap();
            nostr::Keys::new(lotl.derive_nostr_keypair(&config.into())?.secret_key)
        };
        let tags = tags
            .iter()
            .map(|tag| nostr::Tag::parse(tag))
            .collect::<Result<Vec<_>, _>>()
            .map_err(|e| LotlError::Error(format!("Invalid Nostr tag: {e}")))?;
        let event = nostr::EventBuilder::new(nostr::Kind::from(kind), content, tags)
            .to_event(&keys)
            .map_err(|e| LotlError::Error(format!("Failed to sign Nostr event: {e}")))?;
        Ok(event.as_json())
    }

    #[cfg(feature = "nostr")]
    pub fn get_peer_nostr_pubkey(
        &self,
        fingerprint: String,
    ) -> Result<Option<String>, LotlError> {
        let lotl = self.inner.lock().unwrap();
        Ok(lotl.get_peer_nostr_pubkey(&fingerprint)?)
    }

    #[cfg(feature = "nostr")]
    pub fn generate_nostr_bundle(&self, config: NostrConfig) -> Result<NostrBundleInfo, LotlError> {
        let mut lotl = self.inner.lock().unwrap();
        let bundle = self.runtime.block_on(lotl.generate_nostr_bundle(&config.into()))?;
        Ok(bundle.into())
    }

    /// Verifies a bundle and returns its owner's fingerprint, without storing anything
    #[cfg(feature = "nostr")]
    pub fn fingerprint_from_nostr_bundle(
        &self,
        bundle: Vec<u8>,
        config: NostrConfig,
    ) -> Result<String, LotlError> {
        let lotl = self.inner.lock().unwrap();
        Ok(lotl.fingerprint_from_nostr_bundle(&bundle, &config.into())?)
    }

    /// Verifies a bundle and stores its owner's keys, without opening a session
    #[cfg(feature = "nostr")]
    pub fn add_contact_from_nostr_bundle(
        &self,
        bundle: Vec<u8>,
        alias: Option<String>,
        config: NostrConfig,
    ) -> Result<String, LotlError> {
        let lotl = self.inner.lock().unwrap();
        Ok(lotl.add_contact_from_nostr_bundle(&bundle, alias, &config.into())?)
    }

    #[cfg(feature = "nostr")]
    pub fn process_nostr_bundle(
        &self,
        bundle: Vec<u8>,
        alias: Option<String>,
        config: NostrConfig,
    ) -> Result<String, LotlError> {
        let mut lotl = self.inner.lock().unwrap();
        Ok(self.runtime.block_on(lotl.process_nostr_bundle(&bundle, alias, &config.into()))?)
    }

    /// Returns a gift-wrap event as JSON, ready to publish
    #[cfg(feature = "nostr")]
    pub fn wrap_for_nostr(
        &self,
        fingerprint: String,
        plaintext: Vec<u8>,
        config: NostrConfig,
    ) -> Result<String, LotlError> {
        let mut lotl = self.inner.lock().unwrap();
        Ok(self
            .runtime
            .block_on(lotl.wrap_for_nostr(&fingerprint, &plaintext, &config.into()))?)
    }

    /// Opens an event and keeps its message in the database until [`Self::delete_unread_message`]
    ///
    /// An event can be opened only once. Both steps therefore happen together or not at all: if the
    /// app dies in between, the event counts as unopened, and a relay can deliver it again.
    #[cfg(feature = "nostr")]
    pub fn unwrap_from_nostr(
        &self,
        event_json: String,
        config: NostrConfig,
    ) -> Result<NostrUnwrapResult, LotlError> {
        let mut lotl = self.inner.lock().unwrap();
        let config = config.into();
        unread::in_transaction(&mut lotl, |lotl| {
            let result = self.runtime.block_on(lotl.unwrap_from_nostr(&event_json, &config))?;
            if let lotl::NostrUnwrapResult::Message(message) = &result {
                unread::store(lotl, &event_id(&event_json)?, message)?;
            }
            Ok(result.into())
        })
    }

    /// Returns the messages that were not deleted yet, oldest first
    #[cfg(feature = "nostr")]
    pub fn unread_messages(&self) -> Result<Vec<UnreadMessage>, LotlError> {
        unread::all(&self.inner.lock().unwrap())
    }

    #[cfg(feature = "nostr")]
    pub fn delete_unread_message(&self, event_id: String) -> Result<(), LotlError> {
        unread::delete(&self.inner.lock().unwrap(), &event_id)
    }
}

#[cfg(feature = "nostr")]
fn event_id(event_json: &str) -> Result<String, LotlError> {
    let event = nostr::Event::from_json(event_json)
        .map_err(|e| LotlError::Error(format!("Invalid Nostr event: {e}")))?;
    Ok(event.id.to_hex())
}

/// How far before the last connection a message subscription must start
#[cfg(feature = "nostr")]
pub fn nostr_timestamp_jitter_seconds() -> u64 {
    lotl::integrations::nostr::NOSTR_TIMESTAMP_JITTER.as_secs()
}

pub fn lib_name() -> String {
    lotl::name().to_string()
}

pub fn lib_version() -> String {
    lotl::version().to_string()
}

pub fn bundle_identity_key(bundle_bytes: Vec<u8>) -> Result<Vec<u8>, LotlError> {
    Ok(lotl::Lotl::identity_key_from_bundle(&bundle_bytes)?)
}

pub fn bundle_format_version(bundle_bytes: Vec<u8>) -> Result<String, LotlError> {
    Ok(lotl::Lotl::bundle_version(&bundle_bytes)?)
}

uniffi::include_scaffolding!("lotl");
