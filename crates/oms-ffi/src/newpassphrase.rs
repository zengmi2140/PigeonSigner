use crate::SessionError;
use crate::secret::{PassphraseInput, PassphraseState, PassphraseStatus};
use std::sync::{Arc, MutexGuard};
use zeroize::{Zeroize, Zeroizing};

impl PassphraseInput {
    fn lock(&self) -> Result<MutexGuard<'_, PassphraseState>, SessionError> {
        self.state.lock().map_err(|_| SessionError::Internal)
    }

    fn lock_for_read(&self) -> MutexGuard<'_, PassphraseState> {
        self.state
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner())
    }

    pub(crate) fn take_confirmed_zeroizing(
        &self,
        revision: u64,
    ) -> Result<Zeroizing<Vec<u8>>, SessionError> {
        let mut state = self.lock()?;
        if state.status != PassphraseStatus::Reviewing
            || state.revision != revision
            || state.length == 0
        {
            return Err(SessionError::InvalidState);
        }

        let capacity = state
            .scalars
            .iter()
            .take(state.length)
            .try_fold(0usize, |total, point| {
                char::from_u32(*point).and_then(|character| total.checked_add(character.len_utf8()))
            })
            .ok_or(SessionError::InvalidPassphrase)?;
        let mut bytes = Zeroizing::new(Vec::with_capacity(capacity));
        for point in state.scalars.iter().take(state.length).copied() {
            let character = char::from_u32(point).ok_or(SessionError::InvalidPassphrase)?;
            let mut encoded = Zeroizing::new([0u8; 4]);
            bytes.extend_from_slice(character.encode_utf8(&mut (*encoded)[..]).as_bytes());
        }

        state.scalars.as_mut_slice().zeroize();
        state.length = 0;
        state.status = PassphraseStatus::Consumed;
        state.bump_revision();
        Ok(bytes)
    }
}

#[uniffi::export]
impl PassphraseInput {
    #[uniffi::constructor]
    pub fn new() -> Arc<Self> {
        Arc::new(Self {
            state: std::sync::Mutex::new(PassphraseState::new()),
        })
    }

    pub fn append_scalar(&self, point: u32) -> Result<u32, SessionError> {
        let mut state = self.lock()?;
        if state.status != PassphraseStatus::Editing {
            return Err(SessionError::InvalidState);
        }
        if char::from_u32(point).is_none() {
            return Err(SessionError::InvalidPassphrase);
        }
        if state.length == u32::MAX as usize {
            return Err(SessionError::InvalidState);
        }
        if state.length == state.scalars.len() {
            let next_size = state
                .scalars
                .len()
                .checked_mul(2)
                .ok_or(SessionError::InvalidState)?;
            let mut next = Zeroizing::new(vec![0; next_size]);
            next[..state.length].copy_from_slice(&state.scalars[..state.length]);
            state.scalars.zeroize();
            state.scalars = next;
        }
        let position = state.length;
        state.scalars[position] = point;
        state.length += 1;
        state.bump_revision();
        Ok(state.length as u32)
    }

    pub fn delete_last(&self) -> Result<u32, SessionError> {
        let mut state = self.lock()?;
        if state.status != PassphraseStatus::Editing {
            return Err(SessionError::InvalidState);
        }
        if state.length > 0 {
            state.length -= 1;
            let position = state.length;
            state.scalars[position].zeroize();
            state.bump_revision();
        }
        Ok(state.length as u32)
    }

    pub fn character_count(&self) -> u32 {
        let state = self.lock_for_read();
        state.length.min(u32::MAX as usize) as u32
    }

    pub fn revision(&self) -> u64 {
        self.lock_for_read().revision
    }

    pub fn read_scalar(&self, position: u32, revision: u64) -> Option<u32> {
        let state = self.lock_for_read();
        if state.status == PassphraseStatus::Closed || state.revision != revision {
            return None;
        }
        if (position as usize) < state.length {
            state.scalars.get(position as usize).copied()
        } else {
            None
        }
    }

    pub fn clear(&self) {
        let mut state = self
            .state
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner());
        if state.status == PassphraseStatus::Closed {
            return;
        }
        state.scalars.as_mut_slice().zeroize();
        state.length = 0;
        state.status = PassphraseStatus::Editing;
        state.bump_revision();
    }

    pub fn begin_review(&self) -> Result<u64, SessionError> {
        let mut state = self.lock()?;
        if state.status != PassphraseStatus::Editing || state.length == 0 {
            return Err(SessionError::InvalidState);
        }
        state.status = PassphraseStatus::Reviewing;
        Ok(state.revision)
    }

    pub fn resume_editing(&self) {
        let mut state = self
            .state
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner());
        if state.status == PassphraseStatus::Reviewing {
            state.status = PassphraseStatus::Editing;
            state.bump_revision();
        }
    }

    pub fn end_input(&self) {
        self.state
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner())
            .close();
    }
}
