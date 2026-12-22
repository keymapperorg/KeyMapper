use std::collections::HashMap;

use crate::{detector::Detector, device::DeviceHandle, input::InputRef, signal::SchedulerSignal};

/// The default is an ignored event: not consumed and nothing to schedule.
#[derive(Debug, Default, PartialEq, Eq)]
pub struct InputResult {
    /// Whether to consume the input event.
    pub consumed: bool,
    pub scheduler_signals: Vec<SchedulerSignal>,
}

impl InputResult {
    pub fn consumed(signals: &[SchedulerSignal]) -> Self {
        Self {
            consumed: true,
            scheduler_signals: signals.to_vec(),
        }
    }

    pub fn passthrough(signals: &[SchedulerSignal]) -> Self {
        Self {
            consumed: false,
            scheduler_signals: signals.to_vec(),
        }
    }
}

pub struct InputGate {
    /// Stores which inputs are being held down, and whether that down
    /// event was consumed.
    active_inputs: HashMap<(InputRef, DeviceHandle), bool>,
}

impl InputGate {
    pub fn new() -> Self {
        Self {
            active_inputs: HashMap::new(),
        }
    }

    /// Track a down input.
    pub fn on_input_down(
        &mut self,
        input: InputRef,
        device: DeviceHandle,
        detector: &mut Detector,
    ) -> InputResult {
        // Do not process an input that is already held down. This would
        // be an inconsistent event stream.
        if self.active_inputs.contains_key(&(input, device)) {
            return InputResult::default();
        }

        let input_result = detector.on_input_down(input, device);

        self.active_inputs
            .insert((input, device), input_result.consumed);

        input_result
    }

    pub fn on_input_up(
        &mut self,
        input: InputRef,
        device: DeviceHandle,
        detector: &mut Detector,
    ) -> InputResult {
        // Only consume the up event if the down was also consumed.
        let Some(consumed) = self.active_inputs.remove(&(input, device)) else {
            return InputResult::passthrough(&[]);
        };

        InputResult {
            consumed,
            scheduler_signals: detector.on_input_up(input, device),
        }
    }
}

#[cfg(test)]
mod tests {
    use pretty_assertions::assert_eq;

    use crate::{
        detector::Detector,
        input_gate::{InputGate, InputResult},
        test_utils::{
            TEST_DEVICE, input, signal_input_released, signal_key_map_advanced,
            signal_schedule_until_released, single_key_tree,
        },
        tree::KeyMapId,
    };

    fn consumed_down_result() -> InputResult {
        InputResult {
            consumed: true,
            scheduler_signals: vec![
                signal_key_map_advanced(KeyMapId(0)),
                signal_schedule_until_released(KeyMapId(0), input('A')),
            ],
        }
    }

    #[test]
    fn ignore_duplicate_down_event() {
        let mut detector = Detector::with_tree(single_key_tree());
        let mut gate = InputGate::new();

        assert_eq!(
            gate.on_input_down(input('A'), TEST_DEVICE, &mut detector),
            consumed_down_result()
        );
        assert_eq!(
            gate.on_input_down(input('A'), TEST_DEVICE, &mut detector),
            InputResult::passthrough(&[])
        );
    }

    #[test]
    fn consume_up_event_if_down_consumed() {
        let mut detector = Detector::with_tree(single_key_tree());
        let mut gate = InputGate::new();

        assert_eq!(
            gate.on_input_down(input('A'), TEST_DEVICE, &mut detector),
            consumed_down_result()
        );
        assert_eq!(
            gate.on_input_up(input('A'), TEST_DEVICE, &mut detector),
            InputResult {
                consumed: true,
                scheduler_signals: vec![signal_input_released(input('A'), TEST_DEVICE)],
            }
        );
    }

    #[test]
    fn do_not_consume_up_event_if_down_not_consumed() {
        let mut detector = Detector::empty();
        let mut gate = InputGate::new();

        assert_eq!(
            gate.on_input_down(input('A'), TEST_DEVICE, &mut detector),
            InputResult::passthrough(&[])
        );
        assert_eq!(
            gate.on_input_up(input('A'), TEST_DEVICE, &mut detector)
                .consumed,
            false
        );
    }

    #[test]
    fn ignore_up_event_with_no_down_event() {
        let mut detector = Detector::empty();
        let mut gate = InputGate::new();

        assert_eq!(
            gate.on_input_up(input('A'), TEST_DEVICE, &mut detector),
            InputResult::passthrough(&[])
        );
    }
}
