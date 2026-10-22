//! UniFFI bindings and backend assembly for the platform shells.

uniffi::setup_scaffolding!();

use zeroizing_alloc::ZeroAlloc;

// Zeroes every Rust heap block on free, covering copies left by upstream crates and FFI buffers.
#[global_allocator]
static ALLOC: ZeroAlloc<std::alloc::System> = ZeroAlloc(std::alloc::System);
