use std::time::Duration;

use crate::{device::DeviceHandle, input::InputRef, tree::KeyMapId};

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Edge {
    input: InputRef,
    /// If None then this edge can match any device.
    device: Option<DeviceHandle>,
    /// These are used to check whether constraints are satisfied.
    key_maps: Vec<KeyMapId>,
    /// How long the input needs to be long pressed for this edge
    /// to be followed.
    hold_duration: Duration,
    /// This is used for sequence trigger timeouts. A cursor
    /// can only follow this edge if this amount of time has not passed
    /// since the first input in the cursor went down.
    timeout: Option<Duration>,
}

impl Edge {
    pub fn new(
        input: InputRef,
        device: Option<DeviceHandle>,
        key_maps: &[KeyMapId],
        hold_duration: Duration,
        timeout: Option<Duration>,
    ) -> Self {
        Self {
            input,
            device,
            key_maps: key_maps.to_vec(),
            hold_duration,
            timeout,
        }
    }

    pub fn with_device(input: InputRef, device: DeviceHandle, key_maps: &[KeyMapId]) -> Self {
        if key_maps.is_empty() {
            panic!("An edge must correspond to a key map");
        }

        Self {
            input,
            device: Some(device),
            key_maps: key_maps.to_vec(),
            hold_duration: Duration::ZERO,
            timeout: None,
        }
    }

    pub fn with_any_device(input: InputRef, key_maps: &[KeyMapId]) -> Self {
        if key_maps.is_empty() {
            panic!("An edge must correspond to a key map");
        }

        Self {
            input,
            device: None,
            key_maps: key_maps.to_vec(),
            hold_duration: Duration::ZERO,
            timeout: None,
        }
    }

    pub fn with_long_press(
        input: InputRef,
        hold_duration: Duration,
        key_maps: &[KeyMapId],
    ) -> Self {
        if key_maps.is_empty() {
            panic!("An edge must correspond to a key map");
        }

        Self {
            input,
            device: None,
            key_maps: key_maps.to_vec(),
            hold_duration,
            timeout: None,
        }
    }

    pub fn with_long_press_timeout(
        input: InputRef,
        hold_duration: Duration,
        timeout: Duration,
        key_maps: &[KeyMapId],
    ) -> Self {
        if key_maps.is_empty() {
            panic!("An edge must correspond to a key map");
        }

        Self {
            input,
            device: None,
            key_maps: key_maps.to_vec(),
            hold_duration,
            timeout: Some(timeout),
        }
    }

    pub fn with_timeout(input: InputRef, key_maps: &[KeyMapId], timeout: Duration) -> Self {
        if key_maps.is_empty() {
            panic!("An edge must correspond to a key map");
        }

        Self {
            input,
            device: None,
            key_maps: key_maps.to_vec(),
            hold_duration: Duration::ZERO,
            timeout: Some(timeout),
        }
    }

    pub fn key_maps(&self) -> impl Iterator<Item = &KeyMapId> {
        self.key_maps.iter()
    }

    pub fn hold_duration(&self) -> Duration {
        self.hold_duration
    }

    pub fn timeout(&self) -> Option<Duration> {
        self.timeout
    }

    pub fn input(&self) -> InputRef {
        self.input
    }

    pub fn device(&self) -> Option<DeviceHandle> {
        self.device
    }
}
