use std::sync::{Arc, Mutex};

use tokio::runtime::Handle;

use crate::{
    condition_filter::ConditionFilter, detector::Detector, device::DeviceHandle, input::InputRef,
    input_gate::InputGate, performer::Performer, scheduler_runner::SchedulerRunner,
    tree_builder::TreeBuilder, trigger::Trigger,
};

pub struct Orchestrator {
    state: Mutex<State>,
    condition_filter: Arc<dyn ConditionFilter>,
}

struct State {
    detector: Detector,
    scheduler: SchedulerRunner,
    input_gate: InputGate,
}

impl Orchestrator {
    /// The runtime must have time enabled. The performer must not call back into the
    /// orchestrator.
    pub fn new(
        runtime: &Handle,
        performer: Arc<dyn Performer>,
        condition_filter: Arc<dyn ConditionFilter>,
    ) -> Self {
        Self {
            state: Mutex::new(State {
                detector: Detector::empty(),
                scheduler: SchedulerRunner::new(runtime, performer),
                input_gate: InputGate::new(),
            }),
            condition_filter,
        }
    }

    fn on_device_connected(&self) {
        // TODO
        // Reset the world. Rebuild the tree, stop all actions.
        // Each node gets an opaque device handle so the algorithm doesn't need
        // to care about evdev or inputdevice concepts.
        // Move this method to a separate DeviceManager. Whoever builds the Tree
        // based off the KeyMaps can use the device manager.
    }

    fn on_device_disconnected(&self) {
        // TODO
        // Reset the world like in on_device_connected
    }

    pub fn set_key_maps(&self, triggers: &[Trigger]) {
        let mut state = self.state.lock().unwrap();
        let tree = TreeBuilder::from_key_maps(triggers);

        state.scheduler.reset();
        state.detector = Detector::new(tree, self.condition_filter.clone());
        // Keep the input gate so that the up events of any inputs that are still held down
        // are consumed if their down events were.
    }

    /// Returns whether to consume the event.
    pub fn on_input_down(&self, input: InputRef, device: DeviceHandle) -> bool {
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
    pub fn on_input_up(&self, input: InputRef, device: DeviceHandle) -> bool {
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
        condition_filter::NoopConditionFilter,
        input::InputRef,
        orchestrator::Orchestrator,
        signal::PerformSignal,
        test_utils::{RecordingPerformer, TEST_DEVICE, input},
        tree::KeyMapId,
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
        let orchestrator = Orchestrator::new(
            &Handle::current(),
            performer.clone(),
            Arc::new(NoopConditionFilter::new()),
        );
        orchestrator.set_key_maps(triggers);
        (orchestrator, performer)
    }

    #[track_caller]
    fn assert_down_consumed(orchestrator: &Orchestrator, input: InputRef) {
        assert_eq!(orchestrator.on_input_down(input, TEST_DEVICE), true);
    }

    #[track_caller]
    fn assert_down_not_consumed(orchestrator: &Orchestrator, input: InputRef) {
        assert_eq!(orchestrator.on_input_down(input, TEST_DEVICE), false);
    }

    #[track_caller]
    fn assert_up_consumed(orchestrator: &Orchestrator, input: InputRef) {
        assert_eq!(orchestrator.on_input_up(input, TEST_DEVICE), true);
    }

    #[track_caller]
    fn assert_up_not_consumed(orchestrator: &Orchestrator, input: InputRef) {
        assert_eq!(orchestrator.on_input_up(input, TEST_DEVICE), false);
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
