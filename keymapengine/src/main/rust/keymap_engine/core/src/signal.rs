use std::time::Duration;

use crate::{device::DeviceHandle, input::InputRef, tree::KeyMapId};

#[derive(Debug, Clone, PartialEq, PartialOrd, Eq, Ord)]
pub enum SchedulerSignal {
    // Some trigger was advanced to the next key.
    KeyMapAdvanced {
        key_map: KeyMapId,
    },

    ScheduleKeyMap {
        key_map: KeyMapId,
        start_at: StartAt,
        /// The conditions to cancel the key map while it is still pending
        cancel_if: Vec<CancelCondition>,
        /// Once the key map is active, these conditions will stop it.
        stop_when: Vec<StopCondition>,
    },

    InputReleased {
        input: InputRef,
        device: DeviceHandle,
    },
}

impl SchedulerSignal {
    pub fn scheduled_key_map(&self) -> Option<KeyMapId> {
        match self {
            SchedulerSignal::ScheduleKeyMap { key_map, .. } => Some(*key_map),
            _ => None,
        }
    }
}

#[derive(Copy, Clone, Debug, PartialEq, PartialOrd, Eq, Ord)]
pub enum CancelCondition {
    /// A key map was advanced to the next key.
    Advanced {
        key_map: KeyMapId,
    },
    // A key map was performed.
    Performed {
        key_map: KeyMapId,
    },
    /// Cancel the pending key map if this input is released before
    /// `delay` has passed since the key map was scheduled.
    ReleasedBefore {
        input: InputRef,
        device: DeviceHandle,
        delay: Duration,
    },
}

#[derive(Copy, Clone, Debug, PartialEq, PartialOrd, Eq, Ord)]
pub enum StopCondition {
    Released {
        input: InputRef,
        device: DeviceHandle,
    },
}

#[derive(Copy, Clone, Debug, PartialEq, PartialOrd, Eq, Ord)]
pub enum StartAt {
    /// A key map can be scheduled immediately with a delay of 0.
    After { delay: Duration },
    Released {
        input: InputRef,
        device: DeviceHandle,
    },
}

impl StartAt {
    fn immediate() -> Self {
        Self::After {
            delay: Duration::ZERO,
        }
    }

    pub fn is_immediate(&self) -> bool {
        match self {
            StartAt::After { delay } => delay.is_zero(),
            StartAt::Released {
                input: _input,
                device: _device,
            } => false,
        }
    }
}

#[derive(Copy, Clone, Debug, PartialEq, PartialOrd, Eq, Ord)]
pub enum PerformSignal {
    Start { key_map: KeyMapId },
    Stop { key_map: KeyMapId },
}

impl PerformSignal {
    pub fn key_map(&self) -> KeyMapId {
        match self {
            PerformSignal::Start { key_map } => *key_map,
            PerformSignal::Stop { key_map } => *key_map,
        }
    }
}
