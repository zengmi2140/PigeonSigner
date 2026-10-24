use crate::ProtocolError;

pub(crate) trait RandomSource {
    fn fill_bytes(&mut self, destination: &mut [u8]) -> Result<(), ProtocolError>;
}

pub(crate) struct SystemRandom;

impl RandomSource for SystemRandom {
    fn fill_bytes(&mut self, destination: &mut [u8]) -> Result<(), ProtocolError> {
        getrandom::fill(destination).map_err(|_| ProtocolError::Random)
    }
}
