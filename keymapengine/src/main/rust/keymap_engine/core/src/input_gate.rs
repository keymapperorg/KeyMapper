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

    /// Track a down event. The inputs are all the refs for a single physical event.
    pub fn on_input_down(
        &mut self,
        inputs: &[InputRef],
        device: DeviceHandle,
        detector: &mut Detector,
    ) -> InputResult {
        // Do not process an input that is already held down. This would
        // be an inconsistent event stream.
        let new_inputs: Vec<InputRef> = inputs
            .iter()
            .copied()
            .filter(|input| !self.active_inputs.contains_key(&(*input, device)))
            .collect();

        if new_inputs.is_empty() {
            return InputResult::default();
        }

        let input_result = detector.on_input_down(&new_inputs, device);

        for input in new_inputs {
            self.active_inputs
                .insert((input, device), input_result.consumed);
        }

        input_result
    }

    pub fn on_input_up(
        &mut self,
        inputs: &[InputRef],
        device: DeviceHandle,
        detector: &mut Detector,
    ) -> InputResult {
        let mut consumed = false;
        let mut released_inputs: Vec<InputRef> = Vec::new();

        for input in inputs {
            // Only consume the up event if the down was also consumed.
            if let Some(down_consumed) = self.active_inputs.remove(&(*input, device)) {
                consumed |= down_consumed;
                released_inputs.push(*input);
            }
        }

        if released_inputs.is_empty() {
            return InputResult::passthrough(&[]);
        }

        InputResult {
            consumed,
            scheduler_signals: detector.on_input_up(&released_inputs, device),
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
            gate.on_input_down(&[input('A')], TEST_DEVICE, &mut detector),
            consumed_down_result()
        );
        assert_eq!(
            gate.on_input_down(&[input('A')], TEST_DEVICE, &mut detector),
            InputResult::passthrough(&[])
        );
    }

    #[test]
    fn consume_up_event_if_down_consumed() {
        let mut detector = Detector::with_tree(single_key_tree());
        let mut gate = InputGate::new();

        assert_eq!(
            gate.on_input_down(&[input('A')], TEST_DEVICE, &mut detector),
            consumed_down_result()
        );
        assert_eq!(
            gate.on_input_up(&[input('A')], TEST_DEVICE, &mut detector),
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
            gate.on_input_down(&[input('A')], TEST_DEVICE, &mut detector),
            InputResult::passthrough(&[])
        );
        assert_eq!(
            gate.on_input_up(&[input('A')], TEST_DEVICE, &mut detector)
                .consumed,
            false
        );
    }

    #[test]
    fn ignore_up_event_with_no_down_event() {
        let mut detector = Detector::empty();
        let mut gate = InputGate::new();

        assert_eq!(
            gate.on_input_up(&[input('A')], TEST_DEVICE, &mut detector),
            InputResult::passthrough(&[])
        );
    }

    #[test]
    fn ignore_event_with_no_inputs() {
        let mut detector = Detector::with_tree(single_key_tree());
        let mut gate = InputGate::new();

        assert_eq!(
            gate.on_input_down(&[], TEST_DEVICE, &mut detector),
            InputResult::passthrough(&[])
        );
        assert_eq!(
            gate.on_input_up(&[], TEST_DEVICE, &mut detector),
            InputResult::passthrough(&[])
        );
    }

    #[test]
    fn ignore_duplicate_down_event_with_multiple_inputs() {
        let mut detector = Detector::with_tree(single_key_tree());
        let mut gate = InputGate::new();
        let inputs = [input('A'), input('B')];

        assert!(
            gate.on_input_down(&inputs, TEST_DEVICE, &mut detector)
                .consumed
        );
        assert_eq!(
            gate.on_input_down(&inputs, TEST_DEVICE, &mut detector),
            InputResult::passthrough(&[])
        );
    }

    #[test]
    fn release_all_inputs_of_an_event_together() {
        let mut detector = Detector::with_tree(single_key_tree());
        let mut gate = InputGate::new();
        let inputs = [input('A'), input('B')];

        assert!(
            gate.on_input_down(&inputs, TEST_DEVICE, &mut detector)
                .consumed
        );
        assert_eq!(
            gate.on_input_up(&inputs, TEST_DEVICE, &mut detector),
            InputResult {
                consumed: true,
                scheduler_signals: vec![
                    signal_input_released(input('A'), TEST_DEVICE),
                    signal_input_released(input('B'), TEST_DEVICE),
                ],
            }
        );
    }

    /// Two physical keys can have the same key code but different scan codes.
    #[test]
    fn only_process_inputs_that_are_not_already_held() {
        let mut detector = Detector::with_tree(single_key_tree());
        let mut gate = InputGate::new();

        assert!(
            gate.on_input_down(&[input('A'), input('B')], TEST_DEVICE, &mut detector)
                .consumed
        );
        // Only C is new, and it isn't in the tree.
        assert_eq!(
            gate.on_input_down(&[input('A'), input('C')], TEST_DEVICE, &mut detector),
            InputResult::passthrough(&[])
        );
        assert!(
            gate.on_input_up(&[input('A'), input('B')], TEST_DEVICE, &mut detector)
                .consumed
        );
        assert_eq!(
            gate.on_input_up(&[input('A'), input('C')], TEST_DEVICE, &mut detector),
            InputResult::passthrough(&[signal_input_released(input('C'), TEST_DEVICE)])
        );
    }
}
