use crate::{encode_identity_backup, parse_identity_backup};

#[test]
fn identity_backup_external_vector_and_rejections() {
    let vector: serde_json::Value = serde_json::from_str(include_str!(
        "../../../test-vectors/keycard/backup-vectors.json"
    ))
    .unwrap();
    let key_text = vector["public_key"].as_str().unwrap();
    let backup = vector["backup"].as_str().unwrap();
    let key = hex::decode(key_text).unwrap();
    assert_eq!(encode_identity_backup(&key).unwrap(), backup);
    assert_eq!(parse_identity_backup(backup).unwrap().as_slice(), key);
    for invalid in [
        backup.to_uppercase(),
        backup.replace("ece92f9f", "ece92f90"),
        format!("{backup} "),
        backup.replace("PIGEON-KC1", "PIGEON-KC2"),
        format!("PIGEON-KC1:{}:171af68b", "00".repeat(33)),
        format!("PIGEON-KC1:02{}:bde99c8e", "00".repeat(32)),
        backup.replace(key_text, &"00".repeat(33)),
    ] {
        assert!(parse_identity_backup(&invalid).is_err(), "{invalid}");
    }
    assert!(encode_identity_backup(&[0; 33]).is_err());
    assert!(encode_identity_backup(&key[..32]).is_err());
}
