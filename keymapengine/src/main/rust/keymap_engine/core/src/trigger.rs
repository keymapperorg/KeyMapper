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

    pub fn clone_with_inputs(&self, inputs: &[TriggerInput]) -> Trigger {
        let mut clone = self.clone();

        clone.inputs = inputs.to_vec();

        clone
    }
}

#[derive(Debug, Copy, Clone, PartialEq, Eq)]
pub struct TriggerInput {
    pub input: InputRef,
    pub device: Option<DeviceHandle>,
    pub hold_duration: Duration,
    pub passthrough: bool,
}

impl TriggerInput {
    pub fn short_with_any_device(input: InputRef) -> Self {
        Self {
            input,
            device: None,
            hold_duration: Duration::ZERO,
            passthrough: false,
        }
    }

    pub fn long_with_any_device(input: InputRef, delay: Duration) -> Self {
        Self {
            input,
            device: None,
            hold_duration: delay,
            passthrough: false,
        }
    }

    pub fn short_with_device(input: InputRef, device: DeviceHandle) -> Self {
        Self {
            input,
            device: Some(device),
            hold_duration: Duration::ZERO,
            passthrough: false,
        }
    }
}

#[derive(Debug, Copy, Clone, PartialEq, Eq)]
pub enum TriggerMode {
    // Theoretically, "any order" isn't a primitive concept and the Rust engine
    // doesn't need to know about it. But this expands a key map into n!
    // branches, so it would be very inefficient to do this in the Java side
    // and send it over the JNI layer.
    Combo { any_order: bool },
    Sequence { timeout: Duration },
}

impl TriggerMode {
    pub fn is_any_order(&self) -> bool {
        match self {
            TriggerMode::Combo { any_order } => *any_order,
            TriggerMode::Sequence { .. } => false,
        }
    }
}
