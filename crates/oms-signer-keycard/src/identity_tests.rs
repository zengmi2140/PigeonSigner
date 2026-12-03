use crate::{KeycardError, validate_identity_public_key};

#[test]
fn identity_key_validation_accepts_fixed_vector_and_rejects_invalid_keys() {
    let vector: serde_json::Value = serde_json::from_str(include_str!(
        "../../../test-vectors/keycard/init-vectors.json"
    ))
    .unwrap();
    let key: [u8; 33] = hex::decode(vector["identity_public"].as_str().unwrap())
        .unwrap()
        .try_into()
        .expect("compressed identity key");
    assert_eq!(validate_identity_public_key(&key), Ok(()));

    let mut wrong_prefix = key;
    wrong_prefix[0] = 0x04;
    let short_key = &key[..32];
    let mut off_curve = [0xff; 33];
    off_curve[0] = 0x02;

    for invalid in [&wrong_prefix[..], short_key, &off_curve] {
        assert_eq!(
            validate_identity_public_key(invalid),
            Err(KeycardError::InvalidCertificate)
        );
    }
}
