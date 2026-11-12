use std::collections::VecDeque;
use std::sync::{Arc, Mutex};
use std::time::Duration;

use oms_signer_api::{CardChannel, ChannelError};
use serde_json::Value;

use super::SecureChannel;
use crate::{CardIssuer, KeycardError, RandomError, RandomSource, TrustAnchors, identify};

struct Vectors(Value);

impl Vectors {
    fn new() -> Self {
        Self(
            serde_json::from_str(include_str!(
                "../../../test-vectors/keycard/v2-vectors.json"
            ))
            .expect("v2 vectors parse"),
        )
    }

    fn bytes(&self, name: &str) -> Vec<u8> {
        hex::decode(self.0[name].as_str().expect("named vector")).expect("hex")
    }

    fn select(&self, capabilities: u8) -> Vec<u8> {
        let mut response = vec![
            0xA4,
            111,
            2,
            2,
            4,
            0,
            0x8C,
            1,
            0x13,
            0x8E,
            0,
            0x8D,
            1,
            capabilities,
            0x8A,
            98,
        ];
        response.extend_from_slice(&self.bytes("certificate"));
        response.extend_from_slice(&[0x90, 0]);
        response
    }

    fn rng(&self) -> FixedRandom {
        FixedRandom(VecDeque::from([
            self.bytes("salt"),
            self.bytes("host_private_key"),
        ]))
    }

    fn anchors(&self) -> TrustAnchors {
        TrustAnchors::new(
            vec![self.bytes("ca_public_key").try_into().expect("anchor")],
            vec![],
        )
    }
}

struct FixedRandom(VecDeque<Vec<u8>>);

impl RandomSource for FixedRandom {
    fn fill_bytes(&mut self, destination: &mut [u8]) -> Result<(), RandomError> {
        destination.copy_from_slice(&self.0.pop_front().ok_or(RandomError)?);
        Ok(())
    }
}

type Step = (Vec<u8>, Result<Vec<u8>, ChannelError>);
type CardState = (VecDeque<Step>, bool);

struct ScriptCard(Mutex<CardState>);

impl ScriptCard {
    fn new(steps: impl IntoIterator<Item = Step>) -> Self {
        Self(Mutex::new((steps.into_iter().collect(), true)))
    }

    fn assert_closed(&self) {
        let state = self.0.lock().expect("script");
        assert!(state.0.is_empty(), "commands left in script");
        assert!(!state.1, "connection still open");
    }
}

impl CardChannel for ScriptCard {
    fn transmit(&self, apdu: &[u8]) -> Result<Vec<u8>, ChannelError> {
        let mut state = self.0.lock().expect("script");
        assert!(state.1, "APDU sent after closing");
        let (expected, reply) = state.0.pop_front().expect("unexpected APDU");
        assert_eq!(apdu, expected);
        reply
    }

    fn is_connected(&self) -> bool {
        self.0.lock().expect("script").1
    }

    fn set_timeout(&self, _: Duration) -> Result<(), ChannelError> {
        panic!("PC/SC probe must not claim a timeout")
    }

    fn close(&self) {
        self.0.lock().expect("script").1 = false;
    }
}

fn script(
    v: &Vectors,
    handshake: Vec<u8>,
    extra: impl IntoIterator<Item = Step>,
) -> Arc<ScriptCard> {
    Arc::new(ScriptCard::new(
        [
            (crate::apdu::select_command().to_vec(), Ok(v.select(1))),
            (v.bytes("handshake_request"), Ok(handshake)),
        ]
        .into_iter()
        .chain(extra),
    ))
}

fn open(v: &Vectors, card: &Arc<ScriptCard>) -> Result<SecureChannel, KeycardError> {
    let identification = identify(card.as_ref(), &v.anchors())?;
    assert_eq!(identification.identity().issuer(), CardIssuer::Production);
    let channel: Arc<dyn CardChannel> = card.clone();
    SecureChannel::open_with_random(channel, &identification, &mut v.rng())
}

#[test]
fn fixed_handshake_keys_and_two_consecutive_exchanges() {
    let v = Vectors::new();
    for response in ["handshake_response", "handshake_high_s_response"] {
        let card = script(
            &v,
            v.bytes(response),
            [
                (v.bytes("first_request"), Ok(v.bytes("first_response"))),
                (v.bytes("second_request"), Ok(v.bytes("second_response"))),
            ],
        );
        {
            let mut channel = open(&v, &card).expect("handshake");
            let keys = channel.keys.as_ref().expect("open keys");
            assert_eq!(keys.host_to_card().as_slice(), v.bytes("host_to_card"));
            assert_eq!(keys.card_to_host().as_slice(), v.bytes("card_to_host"));
            channel.read_status().expect("first response");
            channel.read_status().expect("second response");
        }
        card.assert_closed();
    }
}

#[test]
fn handshake_rejects_wrong_signature_point_transcript_and_trailing_bytes() {
    let v = Vectors::new();
    for (index, mask) in [(65, 1), (100, 1), (0, 2), (20, 1)] {
        let mut response = v.bytes("handshake_response");
        response[index] ^= mask;
        let card = script(&v, response, []);
        assert!(open(&v, &card).is_err());
        card.assert_closed();
    }
    let mut response = v.bytes("handshake_response");
    response.insert(response.len() - 2, 0);
    let card = script(&v, response, []);
    assert!(open(&v, &card).is_err());
    card.assert_closed();

    let card = Arc::new(ScriptCard::new([(
        crate::apdu::select_command().to_vec(),
        Ok(v.select(0)),
    )]));
    let identification = identify(card.as_ref(), &v.anchors()).expect("SELECT");
    assert!(matches!(
        SecureChannel::open_with_random(
            {
                let channel: Arc<dyn CardChannel> = card.clone();
                channel
            },
            &identification,
            &mut v.rng()
        ),
        Err(KeycardError::SecureChannelUnavailable)
    ));
    card.assert_closed();
}

#[test]
fn invalid_exchange_never_sends_again() {
    let v = Vectors::new();
    let mut bad_tag = v.bytes("first_response");
    let tag_end = bad_tag.len() - 3;
    bad_tag[tag_end] ^= 1;
    let mut outer_rejection = v.bytes("first_response");
    let sw = outer_rejection.len() - 2;
    outer_rejection[sw..].copy_from_slice(&[0x69, 0x82]);
    for (response, expected) in [
        (Ok(bad_tag), KeycardError::AuthenticationFailed),
        (Ok(outer_rejection), KeycardError::OuterStatus(0x6982)),
        (Ok(vec![0x90, 0x00]), KeycardError::InvalidResponse),
        (
            Ok(v.bytes("inner_rejection")),
            KeycardError::CardRejected(0x6A86),
        ),
        (
            Ok(v.bytes("short_inner_response")),
            KeycardError::InvalidResponse,
        ),
        (
            Err(ChannelError::Disconnected),
            KeycardError::Channel(ChannelError::Disconnected),
        ),
        (
            Err(ChannelError::Timeout),
            KeycardError::Channel(ChannelError::Timeout),
        ),
    ] {
        let card = script(
            &v,
            v.bytes("handshake_response"),
            [(v.bytes("first_request"), response)],
        );
        {
            let mut channel = open(&v, &card).expect("handshake");
            assert_eq!(channel.read_status(), Err(expected));
            assert!(channel.keys.is_none());
            assert_eq!(
                channel.read_status(),
                Err(KeycardError::SecureChannelClosed)
            );
        }
        card.assert_closed();
    }
}

#[test]
fn replay_duplicate_and_exhaustion_close_the_session() {
    let v = Vectors::new();
    let card = script(
        &v,
        v.bytes("handshake_response"),
        [
            (v.bytes("first_request"), Ok(v.bytes("first_response"))),
            (v.bytes("second_request"), Ok(v.bytes("first_response"))),
        ],
    );
    {
        let mut channel = open(&v, &card).expect("handshake");
        channel.read_status().expect("first response");
        assert_eq!(
            channel.read_status(),
            Err(KeycardError::AuthenticationFailed)
        );
        assert_eq!(
            channel.read_status(),
            Err(KeycardError::SecureChannelClosed)
        );
    }
    card.assert_closed();

    let card = script(&v, v.bytes("handshake_response"), []);
    {
        let mut channel = open(&v, &card).expect("handshake");
        let header = [0x80, 0xF2, 0, 0];
        assert_eq!(
            channel.begin(header, &[]).expect("first command"),
            v.bytes("first_request")
        );
        assert_eq!(
            channel.begin(header, &[]),
            Err(KeycardError::ExchangeInProgress)
        );
        assert!(channel.keys.is_none());
    }
    card.assert_closed();

    let card = script(&v, v.bytes("handshake_response"), []);
    {
        let mut channel = open(&v, &card).expect("handshake");
        assert!(matches!(
            channel.finish(&v.bytes("first_response")),
            Err(KeycardError::UnexpectedResponse)
        ));
        assert!(channel.keys.is_none());
    }
    card.assert_closed();

    let card = script(&v, v.bytes("handshake_response"), []);
    {
        let mut channel = open(&v, &card).expect("handshake");
        channel.counter = [0xFF; 13];
        assert_eq!(channel.read_status(), Err(KeycardError::CounterExhausted));
        assert!(channel.keys.is_none());
    }
    card.assert_closed();

    let card = script(
        &v,
        v.bytes("handshake_response"),
        [(v.bytes("last_request"), Ok(v.bytes("last_response")))],
    );
    {
        let mut channel = open(&v, &card).expect("handshake");
        channel.counter = [0xFF; 13];
        channel.counter[12] = 0xFE;
        channel.read_status().expect("last usable response");
        assert!(channel.keys.is_none());
        assert_eq!(
            channel.read_status(),
            Err(KeycardError::SecureChannelClosed)
        );
    }
    card.assert_closed();
}

#[test]
fn t0_continuation_is_bounded_and_does_not_bypass_authentication() {
    let v = Vectors::new();
    for final_response in [v.bytes("first_response"), vec![0x61, 0x15]] {
        let valid = final_response.len() > 2;
        let card = script(
            &v,
            v.bytes("handshake_response"),
            [
                (v.bytes("first_request"), Ok(vec![0x61, 0x15])),
                (vec![0, 0xC0, 0, 0, 0x15], Ok(final_response)),
            ],
        );
        {
            let mut channel = open(&v, &card).expect("handshake");
            assert_eq!(
                channel.read_status().map(|_| ()),
                if valid {
                    Ok(())
                } else {
                    Err(KeycardError::OuterStatus(0x6115))
                }
            );
        }
        card.assert_closed();
    }
}
