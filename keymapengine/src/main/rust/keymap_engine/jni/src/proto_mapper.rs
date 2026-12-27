use std::time::Duration;

use keymap_engine_core::{DeviceHandle, InputRef, KeyMapId, Trigger, TriggerInput, TriggerMode};
use prost::{DecodeError, Message};

use crate::logging::log_warn;

mod proto {
    include!(concat!(
        env!("OUT_DIR"),
        "/io.github.sds100.keymapper.keymapengine.rs"
    ));
}

/// Decode an encoded `KeyMapList`. Invalid triggers are skipped so that they do not stop
/// the other key maps from working.
pub fn decode_triggers(bytes: &[u8]) -> Result<Vec<Trigger>, DecodeError> {
    let list = proto::KeyMapList::decode(bytes)?;
    let mut triggers = Vec::new();

    for key_map in &list.key_maps {
        for trigger in &key_map.triggers {
            match map_trigger(KeyMapId(key_map.id), trigger) {
                Some(trigger) => triggers.push(trigger),
                None => log_warn(&format!(
                    "Skipping trigger with no inputs or mode in key map {}",
                    key_map.id
                )),
            }
        }
    }

    Ok(triggers)
}

fn map_trigger(key_map: KeyMapId, trigger: &proto::Trigger) -> Option<Trigger> {
    if trigger.inputs.is_empty() {
        return None;
    }

    let mode = match trigger.mode.as_ref()? {
        proto::trigger::Mode::Combo(combo) => TriggerMode::Combo {
            any_order: combo.any_order,
        },
        proto::trigger::Mode::Sequence(sequence) => TriggerMode::Sequence {
            timeout: Duration::from_millis(sequence.timeout_ms),
        },
    };

    let inputs: Vec<TriggerInput> = trigger
        .inputs
        .iter()
        .map(|input| TriggerInput {
            input: InputRef(input.input),
            device: input.device.map(DeviceHandle),
            hold_duration: Duration::from_millis(input.hold_duration_ms),
            passthrough: input.passthrough,
        })
        .collect();

    Some(Trigger::new(key_map, &inputs, mode))
}

#[cfg(test)]
mod tests {
    use pretty_assertions::assert_eq;

    use super::*;

    fn proto_input(device: Option<u64>) -> proto::TriggerInput {
        proto::TriggerInput {
            input: 5,
            device,
            hold_duration_ms: 500,
            passthrough: true,
        }
    }

    fn core_input(device: Option<DeviceHandle>) -> TriggerInput {
        TriggerInput {
            input: InputRef(5),
            device,
            hold_duration: Duration::from_millis(500),
            passthrough: true,
        }
    }

    fn combo() -> Option<proto::trigger::Mode> {
        Some(proto::trigger::Mode::Combo(proto::ComboMode {
            any_order: true,
        }))
    }

    fn sequence(timeout_ms: u64) -> Option<proto::trigger::Mode> {
        Some(proto::trigger::Mode::Sequence(proto::SequenceMode {
            timeout_ms,
        }))
    }

    fn decode(id: u64, triggers: Vec<proto::Trigger>) -> Vec<Trigger> {
        let list = proto::KeyMapList {
            key_maps: vec![proto::KeyMap { id, triggers }],
        };

        decode_triggers(&list.encode_to_vec()).unwrap()
    }

    #[test]
    fn distinguish_any_device_from_device_zero() {
        let triggers = decode(
            7,
            vec![proto::Trigger {
                inputs: vec![proto_input(None), proto_input(Some(0))],
                mode: combo(),
            }],
        );

        assert_eq!(
            triggers,
            vec![Trigger::new(
                KeyMapId(7),
                &[core_input(None), core_input(Some(DeviceHandle(0)))],
                TriggerMode::Combo { any_order: true },
            )]
        );
    }

    /// Kotlin sends an infinite duration as Long.MAX_VALUE milliseconds.
    #[test]
    fn map_infinite_sequence_timeout() {
        let triggers = decode(
            7,
            vec![proto::Trigger {
                inputs: vec![proto_input(None)],
                mode: sequence(i64::MAX as u64),
            }],
        );

        assert_eq!(
            triggers[0].mode,
            TriggerMode::Sequence {
                timeout: Duration::from_millis(i64::MAX as u64)
            }
        );
    }

    #[test]
    fn skip_only_invalid_triggers() {
        let triggers = decode(
            7,
            vec![
                proto::Trigger {
                    inputs: vec![],
                    mode: combo(),
                },
                proto::Trigger {
                    inputs: vec![proto_input(None)],
                    mode: None,
                },
                proto::Trigger {
                    inputs: vec![proto_input(None)],
                    mode: sequence(1000),
                },
            ],
        );

        assert_eq!(triggers.len(), 1);
    }

    #[test]
    fn return_error_for_invalid_bytes() {
        assert!(decode_triggers(&[0xff]).is_err());
    }
}
