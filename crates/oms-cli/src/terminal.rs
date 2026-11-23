use std::io::{self, IsTerminal, Read, Write};
use std::process::{Child, ChildStdin, Command as ProcessCommand, Stdio};

use oms_pcsc::list_readers;
use oms_signer_satochip::SecretPin;
use zeroize::Zeroizing;

pub(crate) fn resolve_reader(requested: Option<&str>) -> Result<String, String> {
    let readers = list_readers().map_err(|error| format!("PC/SC reader lookup failed: {error}"))?;
    select_reader_name(&readers, requested)
}

pub(crate) fn select_reader_name(
    readers: &[String],
    requested: Option<&str>,
) -> Result<String, String> {
    if let Some(requested) = requested {
        return readers
            .iter()
            .find(|name| name.as_str() == requested)
            .cloned()
            .ok_or_else(|| "requested PC/SC reader was not found".to_owned());
    }
    if readers.len() == 1 {
        return Ok(readers[0].clone());
    }
    let acr39u: Vec<&String> = readers
        .iter()
        .filter(|name| name.contains("ACR39U"))
        .collect();
    match acr39u.as_slice() {
        [reader] => Ok((*reader).clone()),
        [] if readers.is_empty() => Err("no PC/SC readers were found".to_owned()),
        _ => {
            Err("multiple PC/SC readers found; pass --reader with the full reader name".to_owned())
        }
    }
}

pub(crate) fn read_pin_from_reader<R: Read>(
    interactive: bool,
    reader: &mut R,
) -> Result<SecretPin, String> {
    if !interactive {
        return Err("PIN input requires an interactive terminal".to_owned());
    }
    let mut bytes = Zeroizing::new([0u8; 17]);
    let mut length = 0usize;
    let mut too_long = false;
    loop {
        let mut byte = Zeroizing::new([0u8; 1]);
        let read = reader
            .read(&mut byte[..])
            .map_err(|_| "failed to read PIN input".to_owned())?;
        if read == 0 {
            return Err("PIN input ended before the line was complete".to_owned());
        }
        if byte[0] == b'\n' {
            break;
        }
        if length < bytes.len() {
            bytes[length] = byte[0];
            length += 1;
        } else {
            too_long = true;
        }
    }
    if length > 0 && bytes[length - 1] == b'\r' {
        length -= 1;
    }
    if too_long || !(4..=16).contains(&length) {
        return Err("PIN must contain between 4 and 16 digits".to_owned());
    }
    if bytes[..length].iter().any(|byte| !byte.is_ascii_digit()) {
        return Err("PIN must contain only ASCII digits".to_owned());
    }
    SecretPin::new(bytes[..length].to_vec())
        .map_err(|_| "PIN must contain between 4 and 16 digits".to_owned())
}

pub(crate) struct TerminalEchoGuard {
    child: Child,
    control: Option<ChildStdin>,
}

impl TerminalEchoGuard {
    pub(crate) fn disable() -> Result<Self, String> {
        const ECHO_HELPER: &str = "trap 'stty echo </dev/tty' EXIT; trap 'exit 130' INT; trap 'exit 143' TERM; trap 'exit 129' HUP; stty -echo </dev/tty || exit 1; printf 'READY\\n'; IFS= read -r done || exit 0";
        let mut child = ProcessCommand::new("/bin/sh")
            .args(["-c", ECHO_HELPER])
            .stdin(Stdio::piped())
            .stdout(Stdio::piped())
            .stderr(Stdio::null())
            .spawn()
            .map_err(|_| "cannot start terminal echo guard for PIN input".to_owned())?;
        let mut ready = [0u8; 6];
        let ready_result = child
            .stdout
            .as_mut()
            .ok_or_else(|| "cannot start terminal echo guard for PIN input".to_owned())?
            .read_exact(&mut ready);
        if ready_result.is_err() || ready != *b"READY\n" {
            drop(child.stdin.take());
            let _ = child.wait();
            return Err("cannot disable terminal echo for PIN input".to_owned());
        }
        let control = child
            .stdin
            .take()
            .ok_or_else(|| "cannot start terminal echo guard for PIN input".to_owned())?;
        Ok(Self {
            child,
            control: Some(control),
        })
    }

    pub(crate) fn restore(&mut self) -> Result<(), String> {
        let write_succeeded = self
            .control
            .as_mut()
            .is_some_and(|control| control.write_all(b"END\n").is_ok());
        drop(self.control.take());
        let wait_succeeded = self.child.wait().is_ok_and(|status| status.success());
        if write_succeeded && wait_succeeded {
            Ok(())
        } else {
            Err("failed to restore terminal echo after PIN input".to_owned())
        }
    }
}

impl Drop for TerminalEchoGuard {
    fn drop(&mut self) {
        if self.control.take().is_some() {
            let _ = self.child.wait();
        }
    }
}

pub(crate) fn prompt_pin() -> Result<SecretPin, String> {
    if !io::stdin().is_terminal() || !io::stderr().is_terminal() {
        return Err("PIN input requires an interactive terminal".to_owned());
    }
    let mut echo = TerminalEchoGuard::disable()?;
    eprint!("PIN (input hidden): ");
    io::stderr()
        .flush()
        .map_err(|_| "failed to display PIN prompt".to_owned())?;
    let result = read_pin_from_reader(true, &mut io::stdin().lock());
    let restore_result = echo.restore();
    eprintln!();
    restore_result?;
    result
}

pub(crate) fn wait_for_card_reauthorization() -> Result<(), String> {
    if !io::stdin().is_terminal() || !io::stderr().is_terminal() {
        return Err("card reauthorization requires an interactive terminal".to_owned());
    }
    eprint!("Place the same card in the reader, then press Enter to reauthorize: ");
    io::stderr()
        .flush()
        .map_err(|_| "failed to display reauthorization prompt".to_owned())?;
    let mut input = io::stdin().lock();
    loop {
        let mut byte = [0u8; 1];
        let read = input
            .read(&mut byte)
            .map_err(|_| "failed to read reauthorization prompt".to_owned())?;
        if read == 0 {
            return Err("reauthorization input ended before confirmation".to_owned());
        }
        if byte[0] == b'\n' {
            break;
        }
    }
    Ok(())
}
