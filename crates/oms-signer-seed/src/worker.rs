//! Dedicated thread for secret operations (layer 2 of docs/02 section 4).

use std::panic::{AssertUnwindSafe, catch_unwind};

use zeroize::Zeroize;

use crate::SeedError;

const SECRET_THREAD_STACK: usize = 256 * 1024;
/// Leaves headroom below the stack size for the frames that call the scrub itself.
const STACK_SCRUB_BYTES: usize = 192 * 1024;

/// Runs `work` on a fresh thread and overwrites that thread's stack before it exits.
///
/// This reduces compiler-made stack copies of secrets; it is not a guarantee.
pub(crate) fn on_secret_thread<T: Send>(work: impl FnOnce() -> T + Send) -> Result<T, SeedError> {
    std::thread::scope(|scope| {
        std::thread::Builder::new()
            .name("oms-secret".into())
            .stack_size(SECRET_THREAD_STACK)
            .spawn_scoped(scope, || {
                // Catching the panic keeps the scrub on the unwinding path too.
                let out = catch_unwind(AssertUnwindSafe(work));
                scrub_stack();
                out
            })
            .map_err(|_| SeedError::Internal)?
            .join()
            .map_err(|_| SeedError::Internal)?
            .map_err(|_| SeedError::Internal)
    })
}

#[inline(never)]
fn scrub_stack() {
    let mut buf = [0u8; STACK_SCRUB_BYTES];
    buf.zeroize();
    std::hint::black_box(&buf);
}
