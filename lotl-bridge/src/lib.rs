#[cfg(feature = "nostr")]
use lotl::message_history::{self, StoredMessage};
#[cfg(feature = "nostr")]
use nostr::JsonUtil;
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

/// Oldest app version whose bundles we can use
#[cfg(feature = "nostr")]
pub struct NostrVersionRequirement {
    pub tag: String,
    pub minimum: String,
}

#[cfg(feature = "nostr")]
impl From<NostrVersionRequirement> for lotl::NostrVersionRequirement {
    fn from(requirement: NostrVersionRequirement) -> Self {
        Self { tag: requirement.tag, minimum: requirement.minimum }
    }
}

/// Bundle that was published by its owner
#[cfg(feature = "nostr")]
pub struct NostrPublishedBundle {
    pub author: String,
    pub fingerprint: String,
    pub payload: Vec<u8>,
}

#[cfg(feature = "nostr")]
pub enum NostrAnnouncement {
    Published { bundle: NostrPublishedBundle },
    Withdrawn { author: String },
    Incompatible { author: String, version: Option<String> },
    /// Holds nothing to act on: replaced by a later one, our own, or not a bundle at all
    Irrelevant,
}

#[cfg(feature = "nostr")]
impl From<lotl::NostrAnnouncement> for NostrAnnouncement {
    fn from(announcement: lotl::NostrAnnouncement) -> Self {
        use lotl::NostrAnnouncement as Source;
        match announcement {
            Source::Published(bundle) => Self::Published {
                bundle: NostrPublishedBundle {
                    author: bundle.author,
                    fingerprint: bundle.fingerprint,
                    payload: bundle.bytes,
                },
            },
            Source::Withdrawn { author } => Self::Withdrawn { author },
            Source::Incompatible { author, version } => Self::Incompatible { author, version },
            Source::Outdated | Source::Ours | Source::NotLotl => Self::Irrelevant,
        }
    }
}

/// Message in lotl's history, where it stays until [`Lotl::delete_message`]
#[cfg(feature = "nostr")]
pub struct ReceivedMessage {
    pub history_id: i64,
    pub fingerprint: String,
    pub plaintext: Vec<u8>,
    /// Sender's own claim, in milliseconds since the Unix epoch, but never later than its arrival
    pub sent_at_ms: i64,
}

#[cfg(feature = "nostr")]
impl From<StoredMessage> for ReceivedMessage {
    fn from(message: StoredMessage) -> Self {
        Self {
            history_id: message.id,
            fingerprint: message.fingerprint,
            plaintext: message.plaintext,
            sent_at_ms: message.timestamp,
        }
    }
}

#[cfg(feature = "nostr")]
pub enum NostrReceiveResult {
    Message { message: ReceivedMessage, pre_key_consumed: bool },
    AlreadyProcessed,
    NotLotl,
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

    /// Returns the signed event that publishes a new bundle, as JSON
    #[cfg(feature = "nostr")]
    pub fn announce_nostr_bundle(
        &self,
        app_tags: Vec<Vec<String>>,
        config: NostrConfig,
    ) -> Result<String, LotlError> {
        let mut lotl = self.inner.lock().unwrap();
        let announcement =
            self.runtime.block_on(lotl.announce_nostr_bundle(&app_tags, &config.into()))?;
        Ok(announcement.event_json)
    }

    /// Returns the signed event that withdraws our bundle, as JSON
    #[cfg(feature = "nostr")]
    pub fn withdraw_nostr_bundle(
        &self,
        app_tags: Vec<Vec<String>>,
        config: NostrConfig,
    ) -> Result<String, LotlError> {
        let lotl = self.inner.lock().unwrap();
        Ok(lotl.withdraw_nostr_bundle(&app_tags, &config.into())?)
    }

    /// Call for every event that a relay accepts. Other events than our bundles are ignored.
    #[cfg(feature = "nostr")]
    pub fn record_nostr_announcement_accepted(&self, event_id: String) -> Result<(), LotlError> {
        let lotl = self.inner.lock().unwrap();
        Ok(lotl.record_nostr_announcement_accepted(&event_id)?)
    }

    /// Whether a relay has accepted a bundle that holds our newest keys
    #[cfg(feature = "nostr")]
    pub fn is_nostr_bundle_current(&self, config: NostrConfig) -> Result<bool, LotlError> {
        let lotl = self.inner.lock().unwrap();
        Ok(lotl.is_nostr_bundle_current(&config.into())?)
    }

    /// Verifies an announcement and remembers it, so that relays cannot bring back an older one
    #[cfg(feature = "nostr")]
    pub fn read_nostr_announcement(
        &self,
        event_json: String,
        required_version: NostrVersionRequirement,
        config: NostrConfig,
    ) -> Result<NostrAnnouncement, LotlError> {
        let lotl = self.inner.lock().unwrap();
        let announcement =
            lotl.read_nostr_announcement(&event_json, &required_version.into(), &config.into())?;
        Ok(announcement.into())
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

    /// Decrypts an event and stores its message, both or neither
    #[cfg(feature = "nostr")]
    pub fn receive_from_nostr(
        &self,
        event_json: String,
        config: NostrConfig,
    ) -> Result<NostrReceiveResult, LotlError> {
        let mut lotl = self.inner.lock().unwrap();
        let result = self.runtime.block_on(lotl.receive_from_nostr(&event_json, &config.into()))?;
        Ok(match result {
            lotl::NostrReceiveResult::Message { history_id, message } => {
                let connection = lotl.connection();
                let stored = message_history::get_message(&connection.lock().unwrap(), history_id)?;
                NostrReceiveResult::Message {
                    message: stored.into(),
                    pre_key_consumed: message.pre_key_consumed,
                }
            }
            lotl::NostrReceiveResult::AlreadyProcessed => NostrReceiveResult::AlreadyProcessed,
            lotl::NostrReceiveResult::NotLotl => NostrReceiveResult::NotLotl,
        })
    }

    /// Returns the received messages that were not deleted yet, in the order in which they arrived
    #[cfg(feature = "nostr")]
    pub fn received_messages(&self) -> Result<Vec<ReceivedMessage>, LotlError> {
        let connection = self.inner.lock().unwrap().connection();
        let messages = message_history::get_received_messages(&connection.lock().unwrap())?;
        Ok(messages.into_iter().map(ReceivedMessage::from).collect())
    }

    #[cfg(feature = "nostr")]
    pub fn delete_message(&self, history_id: i64) -> Result<(), LotlError> {
        let connection = self.inner.lock().unwrap().connection();
        let result = message_history::delete_message(&connection.lock().unwrap(), history_id);
        Ok(result?)
    }

    /// Records when a subscription was opened whose stored events have all arrived, in seconds
    #[cfg(feature = "nostr")]
    pub fn record_nostr_sync(&self, subscribed_at: u64) -> Result<(), LotlError> {
        Ok(self.inner.lock().unwrap().record_nostr_sync(subscribed_at)?)
    }

    /// `since` for the next message subscription in seconds, or `None` to ask for everything
    #[cfg(feature = "nostr")]
    pub fn nostr_subscription_start(&self) -> Result<Option<u64>, LotlError> {
        Ok(self.inner.lock().unwrap().nostr_subscription_start()?)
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
