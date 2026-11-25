use crate::{PassphraseInput, SessionError};

fn append_ascii(input: &PassphraseInput, text: &[u32]) {
    for (index, point) in text.iter().copied().enumerate() {
        assert_eq!(input.append_scalar(point), Ok(index as u32 + 1));
    }
}

#[test]
fn unicode_utf8_preserves_spaces_case_and_scalar_boundaries() {
    let input = PassphraseInput::new();
    append_ascii(&input, &[0x20, 0x41, 0x7a, 0x20, 0x00e9, 0x4e2d, 0x1f642]);
    assert_eq!(input.character_count(), 7);

    let revision = input.revision();
    assert_eq!(input.read_scalar(0, revision), Some(0x20));
    assert_eq!(input.read_scalar(1, revision), Some(0x41));
    assert_eq!(input.read_scalar(2, revision), Some(0x7a));
    assert_eq!(input.read_scalar(3, revision), Some(0x20));
    assert_eq!(input.read_scalar(4, revision), Some(0x00e9));
    assert_eq!(input.read_scalar(5, revision), Some(0x4e2d));
    assert_eq!(input.read_scalar(6, revision), Some(0x1f642));
    assert_eq!(input.read_scalar(7, revision), None);

    let review = input.begin_review().unwrap();
    assert_eq!(review, revision);
    assert_eq!(
        input.take_confirmed_zeroizing(review).map(|z| z.to_vec()),
        Ok(vec![
            0x20, 0x41, 0x7a, 0x20, 0xc3, 0xa9, 0xe4, 0xb8, 0xad, 0xf0, 0x9f, 0x99, 0x82
        ])
    );
    assert_eq!(input.character_count(), 0);
}

#[test]
fn invalid_unicode_is_rejected_without_editing() {
    let input = PassphraseInput::new();
    assert_eq!(
        input.append_scalar(0xd800),
        Err(SessionError::InvalidPassphrase)
    );
    assert_eq!(
        input.append_scalar(0x11_0000),
        Err(SessionError::InvalidPassphrase)
    );
    assert_eq!(input.character_count(), 0);
    assert_eq!(input.delete_last(), Ok(0));
}

#[test]
fn editing_and_delete_are_scalar_based() {
    let input = PassphraseInput::new();
    append_ascii(&input, &[0x41, 0x00e9, 0x1f642]);
    assert_eq!(input.delete_last(), Ok(2));
    assert_eq!(input.delete_last(), Ok(1));
    assert_eq!(input.read_scalar(0, input.revision()), Some(0x41));
    assert_eq!(input.delete_last(), Ok(0));
    assert_eq!(input.delete_last(), Ok(0));
    assert_eq!(input.character_count(), 0);

    append_ascii(&input, &[0x20, 0x42, 0x7a]);
    input.clear();
    assert_eq!(input.character_count(), 0);
    assert_eq!(input.begin_review(), Err(SessionError::InvalidState));
}

#[test]
fn review_freezes_editing_and_resume_invalidates_old_token() {
    let input = PassphraseInput::new();
    append_ascii(&input, &[0x41, 0x20, 0x7a]);
    let old_revision = input.revision();
    let review = input.begin_review().unwrap();
    assert_eq!(review, old_revision);
    assert_eq!(input.append_scalar(0x42), Err(SessionError::InvalidState));
    assert_eq!(input.delete_last(), Err(SessionError::InvalidState));
    assert_eq!(input.read_scalar(0, review), Some(0x41));

    input.resume_editing();
    let resumed_revision = input.revision();
    assert_ne!(resumed_revision, review);
    assert_eq!(input.read_scalar(0, review), None);
    assert_eq!(input.append_scalar(0x42), Ok(4));

    let second_review = input.begin_review().unwrap();
    assert_eq!(
        input
            .take_confirmed_zeroizing(second_review)
            .map(|z| z.to_vec()),
        Ok(vec![0x41, 0x20, 0x7a, 0x42])
    );
    assert_eq!(
        input
            .take_confirmed_zeroizing(second_review)
            .map(|z| z.to_vec()),
        Err(SessionError::InvalidState)
    );
    assert_eq!(input.read_scalar(0, second_review), None);
    assert_eq!(input.character_count(), 0);
}

#[test]
fn clear_invalidates_a_locked_review_but_does_not_need_resume() {
    let input = PassphraseInput::new();
    append_ascii(&input, &[0x70, 0x61, 0x73, 0x73]);
    let review = input.begin_review().unwrap();
    input.clear();
    assert_eq!(input.character_count(), 0);
    assert_eq!(input.read_scalar(0, review), None);
    assert_eq!(
        input.take_confirmed_zeroizing(review).map(|z| z.to_vec()),
        Err(SessionError::InvalidState)
    );
    input.resume_editing();
    assert_eq!(input.append_scalar(0x58), Ok(1));
}

#[test]
fn empty_review_close_and_debug_are_redacted() {
    let input = PassphraseInput::new();
    assert_eq!(format!("{input:?}"), "<redacted>");
    assert_eq!(input.begin_review(), Err(SessionError::InvalidState));

    append_ascii(&input, &[0x73, 0x65, 0x63, 0x72, 0x65, 0x74]);
    assert_eq!(format!("{input:?}"), "<redacted>");
    input.end_input();
    assert_eq!(format!("{input:?}"), "<redacted>");
    assert_eq!(input.character_count(), 0);
    assert_eq!(input.append_scalar(0x41), Err(SessionError::InvalidState));
    assert_eq!(input.delete_last(), Err(SessionError::InvalidState));
    assert_eq!(input.begin_review(), Err(SessionError::InvalidState));
    assert_eq!(input.read_scalar(0, 0), None);
    assert_eq!(
        input.take_confirmed_zeroizing(0).map(|z| z.to_vec()),
        Err(SessionError::InvalidState)
    );
    input.clear();
    input.resume_editing();
}

#[test]
fn drop_path_is_safe_after_edit_review_and_clear() {
    {
        let input = PassphraseInput::new();
        append_ascii(&input, &[0x00e9, 0x1f642, 0x20]);
        let _ = input.begin_review();
        input.clear();
    }
    {
        let input = PassphraseInput::new();
        append_ascii(&input, &[0x41, 0x42, 0x43]);
    }
}

#[test]
fn owned_storage_is_wiped_on_delete_clear_consume_and_close() {
    let input = PassphraseInput::new();
    for _ in 0..80 {
        input.append_scalar(0x41).unwrap();
    }
    input.delete_last().unwrap();
    assert_eq!(input.state.lock().unwrap().scalars[79], 0);
    input.clear();
    assert!(
        input
            .state
            .lock()
            .unwrap()
            .scalars
            .iter()
            .all(|point| *point == 0)
    );
    input.append_scalar(0x42).unwrap();
    let token = input.begin_review().unwrap();
    input.take_confirmed_zeroizing(token).unwrap();
    assert!(
        input
            .state
            .lock()
            .unwrap()
            .scalars
            .iter()
            .all(|point| *point == 0)
    );
    input.clear();
    input.append_scalar(0x43).unwrap();
    input.end_input();
    assert!(
        input
            .state
            .lock()
            .unwrap()
            .scalars
            .iter()
            .all(|point| *point == 0)
    );
}
