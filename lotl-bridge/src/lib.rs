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

/// Whether others can open sessions from the bundle that we announced last
#[cfg(feature = "nostr")]
pub enum NostrBundleState {
    NeverAnnounced,
    Current,
    NeedsReplacing,
    /// Must not be replaced unless the user asks for it
    Withdrawn,
}

#[cfg(feature = "nostr")]
impl From<lotl::NostrBundleState> for NostrBundleState {
    fn from(state: lotl::NostrBundleState) -> Self {
        use lotl::NostrBundleState as Source;
        match state {
            Source::NeverAnnounced => Self::NeverAnnounced,
            Source::Current => Self::Current,
            Source::NeedsReplacing => Self::NeedsReplacing,
            Source::Withdrawn => Self::Withdrawn,
        }
    }
}

/// Finds out whether a relay has more stored messages than it delivered
///
/// `next_until` changes the pager, but Kotlin shares objects between threads. The `Mutex` lets one
/// thread at a time change it.
#[cfg(feature = "nostr")]
pub struct NostrHistoryPager {
    inner: Mutex<lotl::NostrHistoryPager>,
}

#[cfg(feature = "nostr")]
impl NostrHistoryPager {
    pub fn new(since: Option<u64>) -> Self {
        Self { inner: Mutex::new(lotl::NostrHistoryPager::new(since)) }
    }

    /// `until` for the next request, or `None` if the relay has delivered everything
    pub fn next_until(&self, events: Vec<String>) -> Option<u64> {
        self.inner.lock().unwrap().next_until(&events)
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

/// Message that waits until a relay accepts it
#[cfg(feature = "nostr")]
pub struct NostrQueuedMessage {
    pub queue_id: i64,
    pub recipient: String,
    /// ID that the app gave to the message
    pub reference: Option<String>,
    pub event_id: Option<String>,
}

#[cfg(feature = "nostr")]
impl From<lotl::NostrQueuedMessage> for NostrQueuedMessage {
    fn from(message: lotl::NostrQueuedMessage) -> Self {
        Self {
            queue_id: message.queue_id,
            recipient: message.recipient,
            reference: message.reference,
            event_id: message.event_id,
        }
    }
}

#[cfg(feature = "nostr")]
pub struct NostrOutgoingEvent {
    pub queue_id: i64,
    pub event_id: String,
    pub event_json: String,
    /// Older event with the same message, which must not be published anymore
    pub replaces_event_id: Option<String>,
}

/// Message that was removed from the queue because it cannot be encrypted
#[cfg(feature = "nostr")]
pub struct NostrFailedMessage {
    pub queue_id: i64,
    pub reference: Option<String>,
    pub reason: String,
}

#[cfg(feature = "nostr")]
pub struct NostrQueueUpdate {
    /// Events to publish, oldest message first, including those returned before
    pub ready: Vec<NostrOutgoingEvent>,
    pub failed: Vec<NostrFailedMessage>,
}

#[cfg(feature = "nostr")]
impl From<lotl::NostrQueueUpdate> for NostrQueueUpdate {
    fn from(update: lotl::NostrQueueUpdate) -> Self {
        let ready = update.ready.into_iter().map(|event| NostrOutgoingEvent {
            queue_id: event.queue_id,
            event_id: event.event_id,
            event_json: event.event_json,
            replaces_event_id: event.replaces_event_id,
        });
        let failed = update.failed.into_iter().map(|message| NostrFailedMessage {
            queue_id: message.queue_id,
            reference: message.reference,
            reason: message.reason,
        });
        Self { ready: ready.collect(), failed: failed.collect() }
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
    pub fn record_nostr_announcement_accepted(
        &self,
        relay: String,
        event_id: String,
    ) -> Result<(), LotlError> {
        let lotl = self.inner.lock().unwrap();
        Ok(lotl.record_nostr_announcement_accepted(&relay, &event_id)?)
    }

    /// Returns our bundle or withdrawal as JSON, or `None` if the relay does not need it
    #[cfg(feature = "nostr")]
    pub fn nostr_announcement_for_relay(
        &self,
        relay: String,
        config: NostrConfig,
    ) -> Result<Option<String>, LotlError> {
        let lotl = self.inner.lock().unwrap();
        Ok(lotl.nostr_announcement_for_relay(&relay, &config.into())?)
    }

    #[cfg(feature = "nostr")]
    pub fn nostr_bundle_state(&self, config: NostrConfig) -> Result<NostrBundleState, LotlError> {
        let lotl = self.inner.lock().unwrap();
        Ok(lotl.nostr_bundle_state(&config.into())?.into())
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

    /// Stores a message until a relay accepts it, and returns its queue ID
    #[cfg(feature = "nostr")]
    pub fn queue_nostr_message(
        &self,
        recipient: String,
        plaintext: Vec<u8>,
        reference: Option<String>,
    ) -> Result<i64, LotlError> {
        let lotl = self.inner.lock().unwrap();
        Ok(lotl.queue_nostr_message(&recipient, &plaintext, reference.as_deref())?)
    }

    /// Encrypts queued messages where possible, except for recipients in `on_hold`
    #[cfg(feature = "nostr")]
    pub fn prepare_queued_nostr_messages(
        &self,
        on_hold: Vec<String>,
        config: NostrConfig,
    ) -> Result<NostrQueueUpdate, LotlError> {
        let mut lotl = self.inner.lock().unwrap();
        let update = self
            .runtime
            .block_on(lotl.prepare_queued_nostr_messages(&on_hold, &config.into()))?;
        Ok(update.into())
    }

    /// Removes the message in an event from the queue and returns it, or `None` if there is none
    #[cfg(feature = "nostr")]
    pub fn record_nostr_message_accepted(
        &self,
        event_id: String,
    ) -> Result<Option<NostrQueuedMessage>, LotlError> {
        let message = self.inner.lock().unwrap().record_nostr_message_accepted(&event_id)?;
        Ok(message.map(NostrQueuedMessage::from))
    }

    /// Moves messages that are not encrypted yet to another key of the same contact
    #[cfg(feature = "nostr")]
    pub fn redirect_queued_nostr_messages(
        &self,
        from_key: String,
        to_key: String,
    ) -> Result<(), LotlError> {
        self.inner.lock().unwrap().redirect_queued_nostr_messages(&from_key, &to_key)?;
        Ok(())
    }

    /// Removes and returns the queued messages for a recipient, whose events must not be published
    /// anymore
    #[cfg(feature = "nostr")]
    pub fn remove_queued_nostr_messages_for(
        &self,
        recipient: String,
    ) -> Result<Vec<NostrQueuedMessage>, LotlError> {
        let removed = self.inner.lock().unwrap().remove_queued_nostr_messages_for(&recipient)?;
        Ok(removed.into_iter().map(NostrQueuedMessage::from).collect())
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

    /// Deletes the received messages of a contact, and that there was a conversation
    #[cfg(feature = "nostr")]
    pub fn delete_conversation(&self, fingerprint: String) -> Result<(), LotlError> {
        let connection = self.inner.lock().unwrap().connection();
        let result = message_history::delete_conversation(&connection.lock().unwrap(), &fingerprint);
        Ok(result?)
    }

    #[cfg(feature = "nostr")]
    pub fn delete_message(&self, history_id: i64) -> Result<(), LotlError> {
        let connection = self.inner.lock().unwrap().connection();
        let result = message_history::delete_message(&connection.lock().unwrap(), history_id);
        Ok(result?)
    }

    /// Records that a relay has delivered everything it had stored, and when the first request for
    /// it was opened, in seconds
    #[cfg(feature = "nostr")]
    pub fn record_nostr_sync(&self, relay: String, subscribed_at: u64) -> Result<(), LotlError> {
        Ok(self.inner.lock().unwrap().record_nostr_sync(&relay, subscribed_at)?)
    }

    /// `since` for the next message subscription on a relay in seconds, or `None` to ask for everything
    #[cfg(feature = "nostr")]
    pub fn nostr_subscription_start(&self, relay: String) -> Result<Option<u64>, LotlError> {
        Ok(self.inner.lock().unwrap().nostr_subscription_start(&relay)?)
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
