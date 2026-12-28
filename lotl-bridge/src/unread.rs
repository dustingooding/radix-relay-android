//! Received messages that the user has not read yet
//!
//! They live in lotl's own encrypted database, because only a single database can record that an
//! event was opened and keep its message in the same step.

use crate::LotlError;

pub struct UnreadMessage {
    pub event_id: String,
    pub fingerprint: String,
    pub plaintext: Vec<u8>,
    /// Sender's own claim, in milliseconds since the Unix epoch
    pub sent_at_ms: u64,
}

pub(crate) fn create_table(lotl: &lotl::Lotl) -> Result<(), LotlError> {
    execute(
        lotl,
        "CREATE TABLE IF NOT EXISTS bridge_unread_messages (
            position INTEGER PRIMARY KEY AUTOINCREMENT,
            event_id TEXT NOT NULL UNIQUE,
            fingerprint TEXT NOT NULL,
            plaintext BLOB NOT NULL,
            sent_at_ms INTEGER NOT NULL
        )",
    )
}

/// Runs `work` so that either all of its changes to the database survive, or none
pub(crate) fn in_transaction<T>(
    lotl: &mut lotl::Lotl,
    work: impl FnOnce(&mut lotl::Lotl) -> Result<T, LotlError>,
) -> Result<T, LotlError> {
    execute(lotl, "BEGIN IMMEDIATE")?;
    let result = work(lotl).and_then(|value| execute(lotl, "COMMIT").map(|()| value));
    if result.is_err() {
        execute(lotl, "ROLLBACK")?;
    }
    result
}

pub(crate) fn store(
    lotl: &lotl::Lotl,
    event_id: &str,
    message: &lotl::NostrDecryptResult,
) -> Result<(), LotlError> {
    // SQLite has no unsigned integers, and a sender may claim any time
    let sent_at_ms = i64::try_from(message.sent_at_ms).unwrap_or(i64::MAX);
    let connection = lotl.connection();
    let connection = connection.lock().unwrap();
    connection
        .execute(
            "INSERT INTO bridge_unread_messages (event_id, fingerprint, plaintext, sent_at_ms)
             VALUES (?1, ?2, ?3, ?4)",
            (event_id, &message.fingerprint, &message.plaintext, sent_at_ms),
        )
        .map_err(lotl::Error::from)?;
    Ok(())
}

pub(crate) fn all(lotl: &lotl::Lotl) -> Result<Vec<UnreadMessage>, LotlError> {
    let connection = lotl.connection();
    let connection = connection.lock().unwrap();
    let mut statement = connection
        .prepare(
            "SELECT event_id, fingerprint, plaintext, sent_at_ms
             FROM bridge_unread_messages ORDER BY position",
        )
        .map_err(lotl::Error::from)?;
    let messages = statement
        .query_map((), |row| {
            Ok(UnreadMessage {
                event_id: row.get(0)?,
                fingerprint: row.get(1)?,
                plaintext: row.get(2)?,
                sent_at_ms: row.get(3)?,
            })
        })
        .and_then(Iterator::collect)
        .map_err(lotl::Error::from)?;
    Ok(messages)
}

pub(crate) fn delete(lotl: &lotl::Lotl, event_id: &str) -> Result<(), LotlError> {
    let connection = lotl.connection();
    let connection = connection.lock().unwrap();
    connection
        .execute("DELETE FROM bridge_unread_messages WHERE event_id = ?1", [event_id])
        .map_err(lotl::Error::from)?;
    Ok(())
}

fn execute(lotl: &lotl::Lotl, sql: &str) -> Result<(), LotlError> {
    let connection = lotl.connection();
    let connection = connection.lock().unwrap();
    connection.execute(sql, ()).map_err(lotl::Error::from)?;
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::{event_id, Lotl, LotlConfig, NostrConfig, NostrUnwrapResult};

    fn config() -> NostrConfig {
        NostrConfig { derivation_context: "test".into(), bundle_tag: "test".into() }
    }

    fn open(directory: &std::path::Path, name: &str) -> Lotl {
        Lotl::new(LotlConfig {
            db_path: directory.join(name).to_str().unwrap().into(),
            db_key: vec![7; 32],
            fingerprint_salt: "test".into(),
            fingerprint_prefix: "TEST:".into(),
        })
        .unwrap()
    }

    fn message_for(recipient: &Lotl, sender: &Lotl, text: &str) -> String {
        let bundle = recipient.generate_nostr_bundle(config()).unwrap().payload;
        let fingerprint = sender.process_nostr_bundle(bundle, None, config()).unwrap();
        sender.wrap_for_nostr(fingerprint, text.into(), config()).unwrap()
    }

    fn unwrap_then_die(lotl: &Lotl, event: &str) {
        let mut inner = lotl.inner.lock().unwrap();
        let config = config().into();
        let died = in_transaction(&mut inner, |inner| {
            lotl.runtime.block_on(inner.unwrap_from_nostr(event, &config))?;
            Err::<(), _>(LotlError::Error("died before storing".into()))
        });
        assert!(died.is_err());
    }

    #[test]
    fn a_message_that_was_opened_but_not_stored_can_be_opened_again() {
        let directory = tempfile::tempdir().unwrap();
        let alice = open(directory.path(), "alice");
        let bob = open(directory.path(), "bob");
        let event = message_for(&bob, &alice, "hello");

        unwrap_then_die(&bob, &event);
        assert!(bob.unread_messages().unwrap().is_empty());

        let result = bob.unwrap_from_nostr(event.clone(), config()).unwrap();
        assert!(matches!(result, NostrUnwrapResult::Message { message } if message.plaintext == b"hello"));
        let unread = bob.unread_messages().unwrap();
        assert_eq!(unread[0].event_id, event_id(&event).unwrap());
        assert_eq!(unread[0].plaintext, b"hello");
    }
}
