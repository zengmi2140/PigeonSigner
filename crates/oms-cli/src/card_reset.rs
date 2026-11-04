//! Desktop 0.16 reset: the locked Authentikey identifies subsequent taps.
use crate::card_init::{CardSource, Console};
use oms_signer_satochip::{CardProfile, FactoryResetSession, FactoryResetStep};

pub(crate) fn run(console: &mut dyn Console, cards: &mut dyn CardSource) -> Result<(), String> {
    let session = FactoryResetSession::new_for_profile(CardProfile::V0_16);
    console.line("Insert the 0.16 test card to identify, then press Enter: ")?;
    let step = session
        .inspect(cards.present()?)
        .map_err(|error| format!("reset identification failed ({error}); nothing erased"))?;
    if step == FactoryResetStep::AlreadyBlank {
        console.show("Card is already blank; no reset sent.");
        return Ok(());
    }
    console.show("Factory reset permanently erases this card's wallet and PIN. Save your mnemonic AND any passphrase first. No PIN or PUK is needed. Test cards without funds only.");
    let answer = console
        .line("Type erase to confirm the backup is safe and permanently reset this card: ")?;
    session
        .confirm(answer.trim() == "erase")
        .map_err(|error| error.to_string())?;
    console.line("Present the same card once, then press Enter: ")?;
    let result = session.reset_tap(cards.present()?);
    match result {
        Ok(FactoryResetStep::Completed) => {
            console.show("Reset reported; blank state read back in the same tap.");
            Ok(())
        }
        result if session.progress() == Ok(FactoryResetStep::AwaitingVerification) => {
            console
                .show("Reset result is unknown; the command will not be resent. Keep your backup.");
            loop {
                let answer = console.line(
                    "Reinsert the same card; type check for a read-only status check, or cancel: ",
                )?;
                if answer.trim() != "check" {
                    session.cancel();
                    return Err("reset result unknown; keep the backup".to_owned());
                }
                let channel = match cards.present() {
                    Ok(channel) => channel,
                    Err(error) => {
                        console.show(&format!("Card connection failed ({error}); result remains unknown. Reinsert and check again."));
                        continue;
                    }
                };
                match session.verify(channel) {
                    Ok(FactoryResetStep::Completed) => {
                        console.show("Read-only check reports blank state.");
                        return Ok(());
                    }
                    Err(_) if session.progress() == Ok(FactoryResetStep::AwaitingVerification) => {
                        console.show(
                            "Read-only check failed; result remains unknown. No reset was resent.",
                        );
                    }
                    _ => {
                        session.cancel();
                        return Err(format!(
                            "blank state not confirmed; keep the backup ({result:?})"
                        ));
                    }
                }
            }
        }
        other => {
            session.cancel();
            Err(format!("reset failed ({other:?}); keep the backup"))
        }
    }
}
