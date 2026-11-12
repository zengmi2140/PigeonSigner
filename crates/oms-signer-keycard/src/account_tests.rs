//! Authorization and account reading against the simulated card.

use std::sync::Arc;

use oms_signer_api::{CardChannel, ChannelError};

use crate::card_double::{Vectors, authorized, path};
use crate::{CardTrust, KeycardError, TrustAnchors};

fn untrusted(vectors: &Vectors) -> TrustAnchors {
    // No production anchor and no trusted card: the test-CA card is not enough.
    let _ = vectors;
    TrustAnchors::test_cards_only()
}

#[test]
fn a_card_that_is_neither_production_nor_trusted_gets_no_pin_and_no_handshake() {
    let vectors = Vectors::load();
    let card = vectors.card();
    let anchors = untrusted(&vectors);
    let trust = CardTrust::new(&anchors, &[]);
    let channel: Arc<dyn CardChannel> = card.clone();
    assert_eq!(
        crate::authorize(channel, &trust).map(|_| ()),
        Err(KeycardError::UntrustedCard)
    );
    assert!(
        card.commands().is_empty(),
        "no secure exchange may follow an untrusted card"
    );
    assert!(!card.is_connected(), "the session must end");
}

#[test]
fn a_broken_handshake_never_reaches_the_pin() {
    let mut vectors = Vectors::load();
    let mut response = vectors.bytes(&vectors.v2["handshake_response"]);
    response[70] ^= 0x01;
    vectors.v2["handshake_response"] = serde_json::Value::String(hex::encode(response));
    let card = vectors.card().with_pin("246810");
    let channel: Arc<dyn CardChannel> = card.clone();
    assert_eq!(
        crate::authorize(channel, &vectors.trust()).map(|_| ()),
        Err(KeycardError::AuthenticationFailed)
    );
    assert!(
        card.commands().is_empty(),
        "a failed handshake must not send a PIN"
    );
}

#[test]
fn an_explicitly_trusted_card_authorizes_and_sends_one_pin() {
    let vectors = Vectors::load();
    let card = vectors.card().with_pin("246810");
    {
        let mut session = authorized(&vectors, &card).expect("authorized");
        session
            .verify_pin(&vectors.pin())
            .expect("the card accepts the PIN");
    }
    let commands = card.commands();
    assert_eq!(commands.len(), 1);
    assert_eq!(
        commands[0][1], 0x20,
        "the first secure command is VERIFY PIN"
    );
    assert_eq!(commands[0][2..4], [0, 0]);
    assert_eq!(
        hex::encode(&commands[0][5..]),
        vectors.account["commands"]["verify_pin"]["data"]
            .as_str()
            .expect("PIN bytes")
    );
}

#[test]
fn a_wrong_pin_reports_the_authenticated_tries_and_ends_the_channel() {
    let vectors = Vectors::load();
    let card = vectors.card().with_pin("999999");
    {
        let mut session = authorized(&vectors, &card).expect("authorized");
        assert_eq!(
            session.verify_pin(&vectors.pin()),
            Err(KeycardError::WrongPin { remaining: 2 })
        );
        // The rejection came inside the authenticated envelope, so the host counter and
        // the card counter no longer agree: the channel must not be reused.
        assert_eq!(
            session.read_status().map(|_| ()),
            Err(KeycardError::SecureChannelClosed)
        );
    }
    let commands = card.commands();
    assert_eq!(commands.len(), 1, "the PIN was sent exactly once");
    assert_eq!(commands[0][1], 0x20);
}

#[test]
fn the_authenticated_status_reports_the_remaining_tries() {
    let vectors = Vectors::load();
    let card = vectors.card();
    {
        let mut session = authorized(&vectors, &card).expect("authorized");
        let status = session.read_status().expect("authenticated status");
        assert_eq!(status.pin_tries(), 3);
        assert_eq!(status.puk_tries(), 5);
        assert!(status.keys_initialized());
    }
    let commands = card.commands();
    assert_eq!(
        commands.len(),
        1,
        "the status read is the only secure command"
    );
    assert_eq!(commands[0][1], 0xF2);
}

#[test]
fn a_pin_timeout_is_not_resent_and_ends_the_session() {
    let vectors = Vectors::load();
    let card = vectors.card().with_pin("246810").timing_out_on_pin();
    {
        let mut session = authorized(&vectors, &card).expect("authorized");
        assert_eq!(
            session.verify_pin(&vectors.pin()),
            Err(KeycardError::Channel(ChannelError::Timeout))
        );
        assert!(session.read_status().is_err());
    }
    let commands = card.commands();
    assert_eq!(commands.len(), 1, "the PIN was sent exactly once");
    assert_eq!(commands[0][1], 0x20);
}

#[test]
fn the_account_matches_the_official_bip32_vector() {
    let vectors = Vectors::load();
    let card = vectors.card().with_pin("246810");
    let mut session = authorized(&vectors, &card).expect("authorized");
    session.verify_pin(&vectors.pin()).expect("PIN");

    let requested = path(&[0x8000_0000, 1]);
    let account_info = session.read_account(&requested).expect("account");
    drop(session);

    let account_node = card.node("m/0h/1");
    let parent_node = card.node("m/0h");
    assert_eq!(account_info.path, requested);
    assert_eq!(account_info.chain_code, account_node.chain_code.to_bytes());
    assert_eq!(account_info.public_key, account_node.public_key.serialize());
    assert_eq!(
        account_info.parent_fingerprint,
        parent_node.fingerprint().to_bytes()
    );
    assert_eq!(
        account_info.parent_fingerprint,
        account_node.parent_fingerprint.to_bytes()
    );
    // BIP32 test vector 1 master fingerprint, published with the vector.
    assert_eq!(account_info.master_fingerprint, [0x34, 0x42, 0x19, 0x3e]);
}

#[test]
fn reading_the_master_path_never_asks_for_the_master_chain_code() {
    let vectors = Vectors::load();
    let card = vectors.card().with_pin("246810");
    {
        let mut session = authorized(&vectors, &card).expect("authorized");
        session.verify_pin(&vectors.pin()).expect("PIN");
        assert_eq!(
            session.read_account(&path(&[])),
            Err(KeycardError::ChainCodeUnavailable)
        );
    }
    let commands = card.commands();
    assert_eq!(commands.len(), 1, "only the PIN was sent");
}

#[test]
fn account_reads_use_the_pinned_command_shapes_and_never_ask_for_private_keys() {
    let vectors = Vectors::load();
    let card = vectors.card().with_pin("246810");
    {
        let mut session = authorized(&vectors, &card).expect("authorized");
        session.verify_pin(&vectors.pin()).expect("PIN");
        session
            .read_account(&path(&[0x8000_0000, 1]))
            .expect("account");
    }

    let commands = card.commands();
    assert_eq!(
        commands.len(),
        4,
        "PIN, master public, parent public, account extended"
    );
    for (index, name) in [
        "verify_pin",
        "export_master_public",
        "export_parent_public",
        "export_account_extended",
    ]
    .iter()
    .enumerate()
    {
        let expected = &vectors.account["commands"][name];
        assert_eq!(
            hex::encode(&commands[index][..4]),
            expected["header"].as_str().expect("header"),
            "{name} header"
        );
        assert_eq!(
            hex::encode(&commands[index][5..]),
            expected["data"].as_str().expect("data"),
            "{name} data"
        );
    }
    for command in &commands {
        if command[1] == 0xC2 {
            assert_ne!(
                command[3], 0x00,
                "a private-key export would use P2 = 0x00 and must never be sent"
            );
        }
    }
}
