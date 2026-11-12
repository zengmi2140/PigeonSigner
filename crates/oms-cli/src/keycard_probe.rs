use std::sync::Arc;

use bitcoin::secp256k1::PublicKey;
use clap::{Arg, ArgMatches, Command};
use oms_pcsc::PcscChannel;
use oms_signer_api::CardChannel;
use oms_signer_keycard::{
    COMPRESSED_PUBLIC_KEY_LEN, CardIssuer, Identification, SecureChannel, TEST_CA_ANCHOR,
    TrustAnchors, identify,
};

pub(super) fn command() -> Command {
    Command::new("keycard-probe")
        .about("Read-only Keycard 4.0 probe: SELECT, v2 handshake and encrypted status; no PIN")
        .arg(
            Arg::new("reader")
                .long("reader")
                .help("Exact PC/SC reader name"),
        )
        .arg(
            Arg::new("production-ca")
                .long("production-ca")
                .value_name("COMPRESSED_HEX")
                .help("Explicit production CA candidate for classification only"),
        )
}

pub(super) fn run(args: &ArgMatches) -> Result<(), String> {
    let anchors = match args.get_one::<String>("production-ca") {
        None => TrustAnchors::test_cards_only(),
        Some(value) => {
            let key: [u8; COMPRESSED_PUBLIC_KEY_LEN] = hex::decode(value)
                .ok()
                .and_then(|bytes| bytes.try_into().ok())
                .filter(|bytes: &[u8; COMPRESSED_PUBLIC_KEY_LEN]| {
                    matches!(bytes[0], 2 | 3) && PublicKey::from_slice(bytes).is_ok()
                })
                .ok_or("production CA must be a compressed secp256k1 public key in hex")?;
            if key == TEST_CA_ANCHOR {
                return Err("the test CA cannot be classified as production".into());
            }
            TrustAnchors::new(vec![key], vec![TEST_CA_ANCHOR])
        }
    };
    let reader = super::resolve_reader(args.get_one::<String>("reader").map(String::as_str))?;
    let channel =
        Arc::new(PcscChannel::connect(&reader).map_err(|e| format!("PC/SC connect: {e}"))?);
    println!("reader: {reader}");
    probe(channel, &anchors).map(|_| ())
}

fn probe(
    transport: Arc<dyn CardChannel>,
    anchors: &TrustAnchors,
) -> Result<Identification, String> {
    let selected = identify(transport.as_ref(), anchors).map_err(|e| format!("SELECT: {e}"))?;
    let identity = selected.identity();
    let issuer = match identity.issuer() {
        CardIssuer::Production => "production CA candidate",
        CardIssuer::Test => "test CA",
        CardIssuer::Other => "other issuer",
    };
    println!("applet version: 0x{:04X}", selected.application().version());
    println!("declared issuer: {issuer}");
    println!("CA public key: {}", hex::encode(identity.ca_public_key()));
    println!(
        "identity public key: {}",
        hex::encode(identity.identity_public_key())
    );
    println!("certificate: {}", hex::encode(identity.certificate()));
    let mut session = SecureChannel::open(transport, &selected)
        .map_err(|e| format!("Secure Channel v2 handshake failed: {e}"))?;
    println!("Secure Channel v2 handshake: identity-key possession verified");
    if selected.application().initialized() {
        session
            .read_status()
            .map_err(|e| format!("encrypted GET STATUS failed: {e}"))?;
        println!("encrypted GET STATUS: authenticated");
    } else {
        println!("encrypted GET STATUS: skipped (applet not initialized)");
    }
    Ok(selected)
}

#[cfg(test)]
mod tests {
    use std::sync::Mutex;
    use std::time::Duration;

    use oms_signer_api::ChannelError;

    use super::*;

    struct ReadOnlyAudit {
        card: PcscChannel,
        instructions: Mutex<Vec<(u8, u8)>>,
    }

    impl CardChannel for ReadOnlyAudit {
        fn transmit(&self, apdu: &[u8]) -> Result<Vec<u8>, ChannelError> {
            let mut instructions = self.instructions.lock().expect("APDU audit");
            let header = (apdu[0], apdu[1]);
            match (instructions.last().copied(), header, apdu.len()) {
                (None, (0, 0xA4), 15)
                | (Some((0, 0xA4)), (0x80, 0x10), 102)
                | (Some((0x80, 0x10) | (0, 0xC0)), (0x80, 0x18), 18)
                | (Some((0x80, 0x10) | (0x80, 0x18)), (0, 0xC0), 5) => {}
                _ => panic!("unexpected probe command: {header:02X?}"),
            }
            instructions.push(header);
            self.card.transmit(apdu)
        }

        fn is_connected(&self) -> bool {
            self.card.is_connected()
        }

        fn set_timeout(&self, _: Duration) -> Result<(), ChannelError> {
            panic!("probe must not request a PC/SC timeout")
        }

        fn close(&self) {
            self.card.close();
        }
    }

    #[test]
    #[ignore = "requires the authorized initialized Keycard 4.0 test card in a PC/SC reader"]
    fn keycard_read_only_hardware_probe() {
        let reader = crate::resolve_reader(None).expect("PC/SC reader");
        println!("reader: {reader}");
        let transport = Arc::new(ReadOnlyAudit {
            card: PcscChannel::connect(&reader).expect("authorized card"),
            instructions: Mutex::new(Vec::new()),
        });
        let result = probe(transport.clone(), &TrustAnchors::test_cards_only());
        let instructions = transport.instructions.lock().expect("APDU audit").clone();
        println!("observed (CLA, INS) in hex: {instructions:02X?}");
        let selected = result.expect("successful v2 handshake and read-only probe");
        assert_eq!(selected.identity().issuer(), CardIssuer::Test);
        assert!(selected.application().initialized());
        assert!(instructions.contains(&(0x80, 0x18)));
    }
}
