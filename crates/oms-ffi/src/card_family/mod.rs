//! Card-family dispatch. Card-specific logic lives in its family module; the
//! generic layer reaches it through the re-exports below.

pub(crate) mod satochip;

pub(crate) use satochip::{
    authorize_card, authorize_card_first_use, card_identity, map_card_error,
};
