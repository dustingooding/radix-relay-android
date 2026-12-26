use std::sync::{Arc, Mutex};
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
pub struct NostrKeys {
    pub public_key: String,
    pub secret_key: String,
}

#[cfg(feature = "nostr")]
impl From<lotl::integrations::nostr::NostrKeys> for NostrKeys {
    fn from(keys: lotl::integrations::nostr::NostrKeys) -> Self {
        NostrKeys {
            public_key: keys.public_key.to_hex(),
            secret_key: keys.secret_key.to_secret_hex(),
        }
    }
}

#[cfg(feature = "nostr")]
pub struct NostrBundleInfo {
    pub payload: Vec<u8>,
    pub pre_key_id: u32,
    pub signed_pre_key_id: u32,
    pub kyber_pre_key_id: u32,
}

#[cfg(feature = "nostr")]
impl From<lotl::NostrBundleInfo> for NostrBundleInfo {
    fn from(bundle: lotl::NostrBundleInfo) -> Self {
        NostrBundleInfo {
            payload: bundle.bytes,
            pre_key_id: bundle.pre_key_id,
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
}

#[cfg(feature = "nostr")]
impl From<lotl::NostrDecryptResult> for NostrDecryptResult {
    fn from(result: lotl::NostrDecryptResult) -> Self {
        NostrDecryptResult {
            fingerprint: result.fingerprint,
            plaintext: result.plaintext,
            pre_key_consumed: result.pre_key_consumed,
            is_new_contact: result.is_new_contact,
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
    pub fn derive_nostr_keypair(&self, config: NostrConfig) -> Result<NostrKeys, LotlError> {
        let lotl = self.inner.lock().unwrap();
        let lotl_config: lotl::integrations::nostr::NostrConfig = config.into();
        let keys = lotl.derive_nostr_keypair(&lotl_config)?;
        Ok(keys.into())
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

    #[cfg(feature = "nostr")]
    pub fn encrypt_for_nostr(
        &self,
        fingerprint: String,
        plaintext: Vec<u8>,
        config: NostrConfig,
    ) -> Result<Vec<u8>, LotlError> {
        let mut lotl = self.inner.lock().unwrap();
        Ok(self.runtime.block_on(lotl.encrypt_for_nostr(
            &fingerprint,
            &plaintext,
            &config.into(),
        ))?)
    }

    #[cfg(feature = "nostr")]
    pub fn decrypt_from_nostr(
        &self,
        sender_nostr_pubkey: String,
        payload: Vec<u8>,
        config: NostrConfig,
    ) -> Result<NostrDecryptResult, LotlError> {
        let mut lotl = self.inner.lock().unwrap();
        let result = self.runtime.block_on(lotl.decrypt_from_nostr(
            &sender_nostr_pubkey,
            &payload,
            &config.into(),
        ))?;
        Ok(result.into())
    }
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
