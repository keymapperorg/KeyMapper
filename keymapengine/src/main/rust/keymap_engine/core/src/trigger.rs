use std::time::Duration;

use crate::{device::DeviceHandle, input::InputRef, tree::KeyMapId};

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Trigger {
    pub key_map: KeyMapId,
    pub inputs: Vec<TriggerInput>,
    pub mode: TriggerMode,
}

impl Trigger {
    pub fn new(key_map: KeyMapId, inputs: &[TriggerInput], mode: TriggerMode) -> Self {
        Self {
            key_map,
            inputs: inputs.to_vec(),
            mode,
        }
    }
}

#[derive(Debug, Copy, Clone, PartialEq, Eq)]
pub struct TriggerInput {
    pub input: InputRef,
    pub device: Option<DeviceHandle>,
    pub hold_duration: Duration,
}

impl TriggerInput {
    pub fn short_with_any_device(input: InputRef) -> Self {
        Self {
            input,
            device: None,
            hold_duration: Duration::ZERO,
        }
    }

    pub fn long_with_any_device(input: InputRef, delay: Duration) -> Self {
        Self {
            input,
            device: None,
            hold_duration: delay,
        }
    }

    pub fn short_with_device(input: InputRef, device: DeviceHandle) -> Self {
        Self {
            input,
            device: Some(device),
            hold_duration: Duration::ZERO,
        }
    }
}

#[derive(Debug, Copy, Clone, PartialEq, Eq)]
pub enum TriggerMode {
    Combo,
    Sequence { timeout: Duration },
}
