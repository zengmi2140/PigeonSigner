//! Opt-in jCardSim bridge for M7 task 7.7 (ci/satochip-sim). Development only:
//! the simulator runs the pinned SatochipApplet outside this repository and its
//! results never replace real-card evidence.

use std::io::{BufRead, BufReader, Write};
use std::process::{Child, ChildStdin, ChildStdout, Command, Stdio};
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::{Arc, Mutex};

use oms_ffi::{CardChannel, CardChannelError};
use zeroize::Zeroizing;

pub(crate) const CLASSPATH_ENV: &str = "OMS_SATOCHIP_SIM_CLASSPATH";

struct Bridge {
    child: Child,
    input: ChildStdin,
    output: BufReader<ChildStdout>,
}

/// One simulated card. Card state persists across taps; each tap resets the
/// simulated power-on state, like removing and presenting a physical card.
pub(crate) struct Simulator {
    bridge: Mutex<Bridge>,
    current_tap: AtomicU64,
}

impl Simulator {
    fn start_for_profile(
        classpath: &str,
        profile: oms_ffi::CardModel,
    ) -> Result<Arc<Self>, String> {
        let mut command = Command::new("java");
        command.args(["-cp", classpath, "SatochipSimBridge"]);
        if profile == oms_ffi::CardModel::SatochipV0_16 {
            command.args(["org.satochip.applet.Satochip", "5361746F4368697000"]);
        }
        let mut child = command
            .stdin(Stdio::piped())
            .stdout(Stdio::piped())
            .stderr(Stdio::null())
            .spawn()
            .map_err(|_| "cannot start the Satochip simulator (java)".to_owned())?;
        let input = child.stdin.take().ok_or("simulator stdin unavailable")?;
        let output = BufReader::new(child.stdout.take().ok_or("simulator stdout unavailable")?);
        let mut bridge = Bridge {
            child,
            input,
            output,
        };
        let mut ready = String::new();
        bridge
            .output
            .read_line(&mut ready)
            .map_err(|_| "simulator did not start".to_owned())?;
        if ready.trim_end() != "READY" {
            let _ = bridge.child.kill();
            let _ = bridge.child.wait();
            return Err("simulator did not report READY; run ci/satochip-sim/build.sh".to_owned());
        }
        Ok(Arc::new(Self {
            bridge: Mutex::new(bridge),
            current_tap: AtomicU64::new(0),
        }))
    }

    #[cfg(test)]
    pub(crate) fn from_environment() -> Result<Arc<Self>, String> {
        Self::from_environment_for_profile(oms_ffi::CardModel::SatochipV0_12)
    }

    pub(crate) fn from_environment_for_profile(
        profile: oms_ffi::CardModel,
    ) -> Result<Arc<Self>, String> {
        let classpath = std::env::var(CLASSPATH_ENV).map_err(|_| {
            format!("{CLASSPATH_ENV} is not set; run ci/satochip-sim/build.sh first")
        })?;
        Self::start_for_profile(&classpath, profile)
    }

    /// Presents the card again; earlier taps stop working.
    pub(crate) fn tap(self: &Arc<Self>) -> Result<SimulatorTap, String> {
        let tap = self.current_tap.fetch_add(1, Ordering::SeqCst) + 1;
        let reply = self
            .request("RESET")
            .map_err(|_| "simulator reset failed".to_owned())?;
        if reply.as_str() != "OK" {
            return Err("simulator reset failed".to_owned());
        }
        Ok(SimulatorTap {
            simulator: Arc::clone(self),
            tap,
            closed: AtomicBool::new(false),
        })
    }

    fn request(&self, line: &str) -> Result<Zeroizing<String>, CardChannelError> {
        let mut bridge = self
            .bridge
            .lock()
            .map_err(|_| CardChannelError::Transport)?;
        bridge
            .input
            .write_all(line.as_bytes())
            .and_then(|()| bridge.input.write_all(b"\n"))
            .and_then(|()| bridge.input.flush())
            .map_err(|_| CardChannelError::Disconnected)?;
        let mut reply = Zeroizing::new(String::new());
        match bridge.output.read_line(&mut reply) {
            Ok(0) | Err(_) => return Err(CardChannelError::Disconnected),
            Ok(_) => {}
        }
        let trimmed = Zeroizing::new(reply.trim_end().to_owned());
        Ok(trimmed)
    }
}

impl Drop for Simulator {
    fn drop(&mut self) {
        let bridge = self.bridge.get_mut().unwrap_or_else(|e| e.into_inner());
        let _ = bridge.input.write_all(b"QUIT\n");
        let _ = bridge.input.flush();
        if bridge.child.wait().is_err() {
            let _ = bridge.child.kill();
        }
    }
}

pub(crate) struct SimulatorTap {
    simulator: Arc<Simulator>,
    tap: u64,
    closed: AtomicBool,
}

impl SimulatorTap {
    fn live(&self) -> bool {
        !self.closed.load(Ordering::SeqCst)
            && self.simulator.current_tap.load(Ordering::SeqCst) == self.tap
    }
}

impl CardChannel for SimulatorTap {
    fn transmit(&self, apdu: Vec<u8>) -> Result<Vec<u8>, CardChannelError> {
        let apdu = Zeroizing::new(apdu);
        if !self.live() {
            return Err(CardChannelError::NotConnected);
        }
        let mut line = Zeroizing::new(String::with_capacity(5 + apdu.len() * 2));
        line.push_str("APDU ");
        line.push_str(&Zeroizing::new(hex::encode(apdu.as_slice())));
        let reply = self.simulator.request(&line)?;
        let data = reply
            .strip_prefix("OK ")
            .ok_or(CardChannelError::Transport)?;
        if !self.live() {
            return Err(CardChannelError::Disconnected);
        }
        hex::decode(data).map_err(|_| CardChannelError::Transport)
    }

    fn is_connected(&self) -> bool {
        self.live()
    }

    fn set_timeout(&self, _: u32) -> Result<(), CardChannelError> {
        Ok(())
    }

    fn close(&self) {
        self.closed.store(true, Ordering::SeqCst);
    }
}
