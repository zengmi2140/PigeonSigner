use crate::{
    CardChannel, CardChannelError, CardModel, SatochipCardInfo, SessionError, identify_satochip,
};
use std::collections::VecDeque;
use std::sync::{Arc, Mutex};

#[derive(Default)]
struct Calls {
    commands: Vec<Vec<u8>>,
    closes: u32,
}

struct Channel {
    calls: Arc<Mutex<Calls>>,
    replies: Mutex<VecDeque<Vec<u8>>>,
}

impl CardChannel for Channel {
    fn transmit(&self, apdu: Vec<u8>) -> Result<Vec<u8>, CardChannelError> {
        self.calls.lock().unwrap().commands.push(apdu);
        self.replies
            .lock()
            .unwrap()
            .pop_front()
            .ok_or(CardChannelError::Timeout)
    }

    fn is_connected(&self) -> bool {
        self.calls.lock().unwrap().closes == 0
    }

    fn set_timeout(&self, _: u32) -> Result<(), CardChannelError> {
        Ok(())
    }

    fn close(&self) {
        self.calls.lock().unwrap().closes += 1;
    }
}

fn channel(replies: Vec<Vec<u8>>) -> (Arc<crate::CardChannelAdapter>, Arc<Mutex<Calls>>) {
    let calls = Arc::new(Mutex::new(Calls::default()));
    (
        crate::CardChannelAdapter::new(Box::new(Channel {
            calls: calls.clone(),
            replies: Mutex::new(replies.into()),
        })),
        calls,
    )
}

fn unhex(value: &str) -> Vec<u8> {
    value
        .as_bytes()
        .chunks(2)
        .map(|pair| {
            let text = std::str::from_utf8(pair).expect("hex");
            u8::from_str_radix(text, 16).expect("hex")
        })
        .collect()
}

fn status_012() -> Vec<u8> {
    let values: serde_json::Value = serde_json::from_str(include_str!(
        "../../../../test-vectors/satochip/signer-vectors.json"
    ))
    .expect("signer vectors");
    unhex(
        values["status"]["response_data_supported_profile"]
            .as_str()
            .expect("0.12 status"),
    )
}

fn status_016() -> Vec<u8> {
    let values: serde_json::Value = serde_json::from_str(include_str!(
        "../../../../test-vectors/satochip/v0.16/signer-vectors.json"
    ))
    .expect("0.16 vectors");
    unhex(values["status_supported"].as_str().expect("0.16 status"))
}

fn with_status(mut data: Vec<u8>, status_word: u16) -> Vec<u8> {
    data.extend_from_slice(&status_word.to_be_bytes());
    data
}

fn identified(info: SatochipCardInfo) -> CardModel {
    info.model
}

#[test]
fn identify_satochip_reads_both_shapes_and_closes_without_sending_pin() {
    let (card, calls) = channel(vec![
        with_status(Vec::new(), 0x9000),
        with_status(status_012(), 0x9000),
    ]);
    assert_eq!(
        identified(identify_satochip(card).expect("0.12 identification")),
        CardModel::SatochipV0_12
    );
    let v012 = calls.lock().unwrap();
    assert_eq!(v012.commands.len(), 2, "SELECT then GET STATUS");
    assert_eq!(
        v012.commands[0][..2],
        [0x00, 0xA4],
        "first command is SELECT"
    );
    assert_eq!(v012.commands[1][..2], [0xB0, 0x3C], "then GET STATUS");
    assert_eq!(v012.closes, 1, "identification closes the channel");
    drop(v012);

    let (card, calls) = channel(vec![with_status(status_016(), 0x9000)]);
    assert_eq!(
        identified(identify_satochip(card).expect("0.16 identification")),
        CardModel::SatochipV0_16
    );
    let v016 = calls.lock().unwrap();
    assert_eq!(v016.commands.len(), 1, "0.16 answers in SELECT");
    assert_eq!(v016.closes, 1);
}

#[test]
fn identify_satochip_reports_rejections_and_closes() {
    let (card, calls) = channel(vec![with_status(Vec::new(), 0x6A82)]);
    assert_eq!(
        identify_satochip(card).unwrap_err(),
        SessionError::CardAppletUnavailable
    );
    assert_eq!(calls.lock().unwrap().closes, 1);

    let mut wrong_protocol = status_012();
    wrong_protocol[1] = 0x0b;
    let (card, calls) = channel(vec![
        with_status(Vec::new(), 0x9000),
        with_status(wrong_protocol, 0x9000),
    ]);
    assert_eq!(
        identify_satochip(card).unwrap_err(),
        SessionError::CardUnsupportedVersion
    );
    assert_eq!(calls.lock().unwrap().closes, 1);

    let (card, calls) = channel(vec![with_status(Vec::new(), 0x9C48)]);
    assert_eq!(
        identify_satochip(card).unwrap_err(),
        SessionError::CardNfcDisabled
    );
    assert_eq!(calls.lock().unwrap().closes, 1);
}
