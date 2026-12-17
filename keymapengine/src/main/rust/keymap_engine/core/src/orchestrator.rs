use std::sync::{Arc, Mutex};

use tokio::runtime::Handle;

use crate::{
    detector::Detector, device::DeviceHandle, input::InputRef, input_gate::InputGate,
    performer::Performer, scheduler_runner::SchedulerRunner, tree::Tree, tree_builder::TreeBuilder,
    trigger::Trigger,
};

pub struct Orchestrator {
    state: Mutex<State>,
}

struct State {
    detector: Detector,
    scheduler: SchedulerRunner,
    input_gate: InputGate,
}

impl Orchestrator {
    /// The runtime must have time enabled. The performer must not call back into the
    /// orchestrator.
    pub fn new(runtime: &Handle, performer: Arc<dyn Performer>) -> Self {
        Self {
            state: Mutex::new(State {
                detector: Detector::empty(),
                scheduler: SchedulerRunner::new(runtime, performer),
                input_gate: InputGate::new(),
            }),
        }
    }

    pub fn set_key_maps(&self, triggers: &[Trigger]) {
        let mut state = self.state.lock().unwrap();
        let tree = TreeBuilder::from_key_maps(triggers);

        state.scheduler.reset();
        state.detector = Detector::new(tree);
        // Keep the input gate so that the up events of any inputs that are still held down
        // are consumed if their down events were.
    }

    /// Returns whether to consume the event.
    pub fn on_down(&self, input: InputRef, device: DeviceHandle) -> bool {
        let mut guard = self.state.lock().unwrap();
        // Reborrow once so that the fields can be mutably borrowed separately.
        let state = &mut *guard;

        let result = state
            .input_gate
            .on_input_down(input, device, &mut state.detector);

        state.scheduler.process_signals(&result.scheduler_signals);

        result.consumed
    }

    /// Returns whether to consume the event.
    pub fn on_up(&self, input: InputRef, device: DeviceHandle) -> bool {
        let mut guard = self.state.lock().unwrap();
        let state = &mut *guard;

        let result = state
            .input_gate
            .on_input_up(input, device, &mut state.detector);

        state.scheduler.process_signals(&result.scheduler_signals);

        result.consumed
    }
}

#[cfg(test)]
mod tests {
    use std::{sync::Arc, time::Duration};

    use pretty_assertions::assert_eq;
    use tokio::{runtime::Handle, time::sleep};

    use crate::{
        input::InputRef,
        orchestrator::Orchestrator,
        signal::PerformSignal,
        test_utils::{RecordingPerformer, TEST_DEVICE, edge_long_press, input, single_key_tree},
        tree::{KeyMapId, Tree},
        trigger::{Trigger, TriggerInput, TriggerMode},
    };

    const START: PerformSignal = PerformSignal::Start {
        key_map: KeyMapId(0),
    };
    const STOP: PerformSignal = PerformSignal::Stop {
        key_map: KeyMapId(0),
    };

    const DELAY_500: Duration = Duration::from_millis(500);

    fn create_orchestrator(triggers: &[Trigger]) -> (Orchestrator, Arc<RecordingPerformer>) {
        let performer = Arc::new(RecordingPerformer::default());
        let orchestrator = Orchestrator::new(&Handle::current(), performer.clone());
        orchestrator.set_key_maps(triggers);
        (orchestrator, performer)
    }

    #[track_caller]
    fn assert_down_consumed(orchestrator: &Orchestrator, input: InputRef) {
        assert_eq!(orchestrator.on_down(input, TEST_DEVICE), true);
    }

    #[track_caller]
    fn assert_down_not_consumed(orchestrator: &Orchestrator, input: InputRef) {
        assert_eq!(orchestrator.on_down(input, TEST_DEVICE), false);
    }

    #[track_caller]
    fn assert_up_consumed(orchestrator: &Orchestrator, input: InputRef) {
        assert_eq!(orchestrator.on_up(input, TEST_DEVICE), true);
    }

    #[track_caller]
    fn assert_up_not_consumed(orchestrator: &Orchestrator, input: InputRef) {
        assert_eq!(orchestrator.on_up(input, TEST_DEVICE), false);
    }

    #[tokio::test(start_paused = true)]
    async fn perform_long_press_key_map_until_released() {
        let trigger = Trigger::new(
            KeyMapId(0),
            &[TriggerInput::long_with_any_device(input('A'), DELAY_500)],
            TriggerMode::Sequence {
                timeout: Duration::from_secs(2),
            },
        );

        let (orchestrator, performer) = create_orchestrator(&[trigger]);

        assert_down_consumed(&orchestrator, input('A'));

        sleep(Duration::from_millis(490)).await;
        assert_eq!(performer.calls(), &[]);

        sleep(Duration::from_millis(20)).await;
        assert_eq!(performer.calls(), &[START]);

        assert_up_consumed(&orchestrator, input('A'));
        assert_eq!(performer.calls(), &[START, STOP]);
    }

    #[tokio::test(start_paused = true)]
    async fn changing_key_maps_stops_active_key_map_and_still_consumes_up_event() {
        let trigger = Trigger::new(
            KeyMapId(0),
            &[TriggerInput::short_with_any_device(input('A'))],
            TriggerMode::Sequence {
                timeout: Duration::from_secs(2),
            },
        );

        let (orchestrator, performer) = create_orchestrator(&[trigger]);

        assert_down_consumed(&orchestrator, input('A'));
        assert_eq!(performer.calls(), &[START]);

        orchestrator.set_key_maps(&[]);
        assert_eq!(performer.calls(), &[START, STOP]);

        assert_up_consumed(&orchestrator, input('A'));
        assert_eq!(performer.calls(), &[START, STOP]);
    }
}
