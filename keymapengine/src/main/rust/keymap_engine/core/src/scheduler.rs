use std::{
    collections::{HashMap, HashSet},
    sync::mpsc::Sender,
    time::Duration,
};

use tokio::time::{Instant, advance};

use crate::{
    device::DeviceHandle,
    input::{Input, InputRef},
    signal::{self, CancelCondition, PerformSignal, SchedulerSignal, StartAt, StopCondition},
    tree::KeyMapId,
};

pub struct KeyMapScheduler {
    pending: Vec<Pending>,
    /// Which key maps are currently performing actions.
    active_key_maps: HashMap<KeyMapId, Vec<StopCondition>>,
}

struct Pending {
    key_map: KeyMapId,
    deadline: Instant,
    cancel_if: Vec<CancelCondition>,
    stop_when: Vec<StopCondition>,
    /// Whether one of the stop conditions was met while it was pending. In this case,
    /// if it is still pending when the deadline is reached, then emit a down-up immediately.
    stopped_early: bool,
}

impl KeyMapScheduler {
    pub fn new() -> Self {
        Self {
            pending: Vec::new(),
            active_key_maps: HashMap::new(),
        }
    }

    pub fn process_signals(&mut self, signals: &[SchedulerSignal]) -> Vec<PerformSignal> {
        let mut signals: Vec<SchedulerSignal> = signals.to_vec();
        signals.sort();
        signals.dedup();

        // TODO combo triggers have priority over sequence triggers. Is that checked here? See Rule 3

        // TODO do not start a key map again if it is already running. E.g any-order combo trigger.

        let mut advanced_key_maps: HashSet<KeyMapId> = HashSet::new();

        let mut schedule_candidates: Vec<&SchedulerSignal> = Vec::new();

        let mut released_inputs: HashSet<(InputRef, DeviceHandle)> = HashSet::new();

        for signal in signals.iter() {
            match signal {
                SchedulerSignal::KeyMapAdvanced { key_map } => {
                    advanced_key_maps.insert(*key_map);
                }
                SchedulerSignal::ScheduleKeyMap { .. } => {
                    schedule_candidates.push(signal);
                }
                SchedulerSignal::InputReleased { input, device } => {
                    released_inputs.insert((*input, *device));
                }
            }
        }

        schedule_candidates.retain(|s| !s.is_cancelled_by_advance(&advanced_key_maps));
        schedule_candidates.retain(|s| !s.is_cancelled_by_released_input(&released_inputs));

        let candidate_key_maps: HashSet<KeyMapId> = schedule_candidates
            .iter()
            .filter_map(|s| s.scheduled_key_map())
            .collect();

        schedule_candidates.retain(|s| !s.is_cancelled_by_perform(&candidate_key_maps));

        let mut output_signals: Vec<PerformSignal> = Vec::new();

        for candidate in schedule_candidates.iter() {
            if let SchedulerSignal::ScheduleKeyMap {
                key_map,
                start_at,
                cancel_if,
                stop_when,
            } = candidate
            {
                if start_at.is_immediate() {
                    if self.active_key_maps.contains_key(key_map) {
                        continue;
                    }

                    output_signals.push(PerformSignal::Start { key_map: *key_map });
                    self.active_key_maps.insert(*key_map, stop_when.clone());

                    if candidate.is_stopped_by_released_input(&released_inputs) {
                        output_signals.push(PerformSignal::Stop { key_map: *key_map });
                        self.active_key_maps.remove(key_map);
                    }
                } else {
                    // TODO schedule for later
                }
            }
        }

        // TODO only send start signals if a key maps is not already started
        // TODO stop active key maps from released inputs

        //  self.input_released(*input, *device, &mut output_signals);

        output_signals
    }

    fn input_released(
        &mut self,
        input: InputRef,
        device: DeviceHandle,
        output_signals: &mut Vec<PerformSignal>,
    ) {
        let stopped_key_maps: Vec<KeyMapId> = self
            .active_key_maps
            .iter()
            .filter_map(|(key_map, stop_conditions)| {
                stop_conditions
                    .contains(&StopCondition::Released { input, device })
                    .then_some(*key_map)
            })
            .collect();

        for key_map in stopped_key_maps {
            self.active_key_maps.remove(&key_map);
            output_signals.push(PerformSignal::Stop { key_map });
        }
    }

    pub fn on_tick(&mut self, now: Instant) -> Vec<PerformSignal> {
        // TODO Say trigger A is pending because A → B might follow, and the user releases A before the timeout.
        // Then send a down/up for A when the timeout is reached, and then the timeout is reached. Otherwise, if the timeout is reached and A is not released, then just send a down. And an up when the event gets an up.

        let output_signals: Vec<PerformSignal> = Vec::new();

        output_signals
    }

    pub fn next_deadline(&self) -> Option<Instant> {
        None
    }
}

impl SchedulerSignal {
    fn is_cancelled_by_advance(&self, advanced_key_maps: &HashSet<KeyMapId>) -> bool {
        if let SchedulerSignal::ScheduleKeyMap {
            key_map: _,
            start_at: _,
            cancel_if,
            ..
        } = self
        {
            for cancel_cond in cancel_if.iter() {
                if let CancelCondition::Advanced { key_map } = cancel_cond
                    && (advanced_key_maps.contains(key_map))
                {
                    return true;
                }
            }
        };

        false
    }

    fn is_cancelled_by_perform(&self, candidate_key_maps: &HashSet<KeyMapId>) -> bool {
        if let SchedulerSignal::ScheduleKeyMap {
            key_map: _,
            start_at: _,
            cancel_if,
            ..
        } = self
        {
            for cancel_cond in cancel_if.iter() {
                if let CancelCondition::Performed { key_map } = cancel_cond
                    && (candidate_key_maps.contains(key_map))
                {
                    return true;
                }
            }
        };

        false
    }

    fn is_cancelled_by_released_input(
        &self,
        released_inputs: &HashSet<(InputRef, DeviceHandle)>,
    ) -> bool {
        if let SchedulerSignal::ScheduleKeyMap {
            key_map: _,
            start_at: _,
            cancel_if,
            ..
        } = self
        {
            for cancel_cond in cancel_if.iter() {
                if let CancelCondition::Released { input, device } = cancel_cond
                    && (released_inputs.contains(&(*input, *device)))
                {
                    return true;
                }
            }
        };

        false
    }

    fn is_stopped_by_released_input(
        &self,
        released_inputs: &HashSet<(InputRef, DeviceHandle)>,
    ) -> bool {
        if let SchedulerSignal::ScheduleKeyMap {
            key_map: _,
            start_at: _,
            cancel_if: _,
            stop_when,
        } = self
        {
            for stop_cond in stop_when.iter() {
                match stop_cond {
                    StopCondition::Released { input, device }
                        if (released_inputs.contains(&(*input, *device))) =>
                    {
                        return true;
                    }
                    _ => (),
                }
            }
        };

        false
    }
}

#[cfg(test)]
mod tests {
    use std::time::Duration;

    use pretty_assertions::assert_eq;

    use crate::{
        device::DeviceHandle,
        input::InputRef,
        scheduler::KeyMapScheduler,
        signal::{CancelCondition, PerformSignal, SchedulerSignal, StartAt, StopCondition},
        test_utils::{
            cancel_if_input_released, cancel_if_key_map_advanced, cancel_if_key_map_performed,
            input, signal_input_released, signal_key_map_advanced, signal_schedule,
            signal_schedule_until_released, stop_when_released,
        },
        tree::KeyMapId,
    };

    const TEST_DEVICE: DeviceHandle = DeviceHandle(0);

    fn schedule(
        key_map: KeyMapId,
        delay: Duration,
        cancel_if: &[CancelCondition],
        stop_when: &[StopCondition],
    ) -> SchedulerSignal {
        SchedulerSignal::ScheduleKeyMap {
            key_map,
            start_at: StartAt::After { delay },
            cancel_if: cancel_if.to_vec(),
            stop_when: stop_when.to_vec(),
        }
    }

    fn start_signal(key_map: KeyMapId) -> PerformSignal {
        PerformSignal::Start { key_map }
    }

    fn stop_signal(key_map: KeyMapId) -> PerformSignal {
        PerformSignal::Stop { key_map }
    }

    #[test]
    fn start_key_map_immediately_when_no_delay() {
        let mut scheduler = KeyMapScheduler::new();

        let output =
            scheduler.process_signals(&[signal_schedule_until_released(KeyMapId(0), input('A'))]);

        assert_eq!(output, &[start_signal(KeyMapId(0))]);

        assert_eq!(
            scheduler.active_key_maps.get(&KeyMapId(0)),
            Some(&vec![StopCondition::Released {
                input: input('A'),
                device: TEST_DEVICE
            }])
        );
    }

    #[test]
    fn start_key_map_once_if_duplicate_signals() {
        let mut scheduler = KeyMapScheduler::new();

        let output = scheduler.process_signals(&[
            signal_schedule_until_released(KeyMapId(0), input('A')),
            signal_schedule_until_released(KeyMapId(0), input('A')),
        ]);

        assert_eq!(output, &[start_signal(KeyMapId(0))]);

        assert_eq!(
            scheduler.active_key_maps.get(&KeyMapId(0)),
            Some(&vec![StopCondition::Released {
                input: input('A'),
                device: TEST_DEVICE
            }])
        );
    }

    #[test]
    fn stop_key_map_when_released() {
        let mut scheduler = KeyMapScheduler::new();

        scheduler.process_signals(&[signal_schedule_until_released(KeyMapId(0), input('A'))]);

        let output = scheduler.process_signals(&[signal_input_released(input('A'), TEST_DEVICE)]);

        assert_eq!(output, &[stop_signal(KeyMapId(0))]);
        assert_eq!(scheduler.active_key_maps.len(), 0);
    }

    #[test]
    fn stop_key_map_once_if_duplicate_input_released_signals() {
        let mut scheduler = KeyMapScheduler::new();

        let mut output =
            scheduler.process_signals(&[signal_schedule_until_released(KeyMapId(0), input('A'))]);

        assert_eq!(output, &[start_signal(KeyMapId(0))]);

        output = scheduler.process_signals(&[
            signal_input_released(input('A'), TEST_DEVICE),
            signal_input_released(input('A'), TEST_DEVICE),
        ]);

        assert_eq!(output, &[stop_signal(KeyMapId(0))]);
        assert_eq!(scheduler.active_key_maps.len(), 0);
    }

    #[test]
    fn cancel_zero_delay_key_map_when_cancelling_key_map_performed_in_same_batch() {
        let mut scheduler = KeyMapScheduler::new();

        let output = scheduler.process_signals(&[
            signal_schedule(
                KeyMapId(0),
                Duration::ZERO,
                &[cancel_if_key_map_performed(KeyMapId(1))],
                &[],
            ),
            signal_schedule_until_released(KeyMapId(1), input('A')),
        ]);

        assert_eq!(output, &[start_signal(KeyMapId(1))]);
        assert_eq!(scheduler.active_key_maps.len(), 1);
    }

    #[test]
    fn cancel_delayed_key_map_when_cancelling_key_map_performed_in_same_batch() {
        let mut scheduler = KeyMapScheduler::new();

        let output = scheduler.process_signals(&[
            signal_schedule(
                KeyMapId(0),
                Duration::from_secs(1),
                &[cancel_if_key_map_performed(KeyMapId(1))],
                &[],
            ),
            signal_schedule_until_released(KeyMapId(1), input('A')),
        ]);

        assert_eq!(output, &[start_signal(KeyMapId(1))]);
        assert_eq!(scheduler.active_key_maps.len(), 1);
    }

    #[test]
    fn cancel_key_map_when_cancelling_key_map_advanced_in_same_batch() {
        let mut scheduler = KeyMapScheduler::new();

        let output = scheduler.process_signals(&[
            signal_schedule(
                KeyMapId(0),
                Duration::ZERO,
                &[cancel_if_key_map_advanced(KeyMapId(1))],
                &[],
            ),
            signal_key_map_advanced(KeyMapId(1)),
        ]);

        assert_eq!(output.len(), 0);
        assert_eq!(scheduler.active_key_maps.len(), 0);
    }

    #[test]
    fn cancel_key_map_when_cancelling_input_released_in_same_batch() {
        let mut scheduler = KeyMapScheduler::new();

        let output = scheduler.process_signals(&[
            signal_schedule(
                KeyMapId(0),
                Duration::ZERO,
                &[cancel_if_input_released(input('A'))],
                &[],
            ),
            signal_input_released(input('A'), TEST_DEVICE),
        ]);

        assert_eq!(output.len(), 0);
        assert_eq!(scheduler.active_key_maps.len(), 0);
    }

    #[test]
    fn perform_down_up_immediately_when_stop_condition_in_same_batch() {
        let mut scheduler = KeyMapScheduler::new();

        let output = scheduler.process_signals(&[
            signal_schedule(
                KeyMapId(0),
                Duration::ZERO,
                &[],
                &[stop_when_released(input('A'))],
            ),
            signal_input_released(input('A'), TEST_DEVICE),
        ]);

        assert_eq!(
            output,
            &[start_signal(KeyMapId(0)), stop_signal(KeyMapId(0))]
        );
        // The key map is never stored as active.
        assert_eq!(scheduler.active_key_maps.len(), 0);
    }

    #[test]
    fn key_map_is_pending_when_scheduled_with_delay() {
        todo!();
    }

    #[test]
    fn cancel_pending_key_map_when_cancel_condition_received() {
        let mut scheduler = KeyMapScheduler::new();

        let mut output = scheduler.process_signals(&[signal_schedule(
            KeyMapId(0),
            Duration::from_secs(2),
            &[cancel_if_input_released(input('A'))],
            &[],
        )]);

        assert_eq!(output.len(), 0);
        assert_eq!(scheduler.active_key_maps.len(), 0);

        output = scheduler.process_signals(&[signal_input_released(input('A'), TEST_DEVICE)]);

        assert_eq!(output.len(), 0);
        assert_eq!(scheduler.active_key_maps.len(), 0);
    }

    #[test]
    fn do_not_schedule_key_map_that_is_already_active() {
        let mut scheduler = KeyMapScheduler::new();

        let mut output = scheduler.process_signals(&[signal_schedule(
            KeyMapId(0),
            Duration::ZERO,
            &[cancel_if_input_released(input('A'))],
            &[],
        )]);

        assert_eq!(output, &[start_signal(KeyMapId(0))]);
        assert_eq!(scheduler.active_key_maps.len(), 1);

        // Schedule it again.
        output = scheduler.process_signals(&[signal_schedule(
            KeyMapId(0),
            Duration::ZERO,
            &[cancel_if_input_released(input('A'))],
            &[],
        )]);

        assert_eq!(output.len(), 0);
        assert_eq!(scheduler.active_key_maps.len(), 1);
    }

    #[test]
    fn cancel_pending_key_map_when_cancelling_key_map_advanced() {
        let mut scheduler = KeyMapScheduler::new();

        let mut output = scheduler.process_signals(&[signal_schedule(
            KeyMapId(0),
            Duration::from_secs(2),
            &[cancel_if_key_map_advanced(KeyMapId(1))],
            &[],
        )]);

        assert_eq!(output.len(), 0);
        assert_eq!(scheduler.active_key_maps.len(), 0);
        assert_eq!(scheduler.pending.len(), 1);

        output = scheduler.process_signals(&[signal_key_map_advanced(KeyMapId(1))]);

        assert_eq!(output.len(), 0);
        assert_eq!(scheduler.active_key_maps.len(), 0);
        assert_eq!(scheduler.pending.len(), 0);
    }

    #[test]
    fn cancel_pending_key_map_when_cancelling_key_map_performed() {
        let mut scheduler = KeyMapScheduler::new();

        let mut output = scheduler.process_signals(&[signal_schedule(
            KeyMapId(0),
            Duration::from_secs(2),
            &[cancel_if_key_map_performed(KeyMapId(1))],
            &[],
        )]);

        assert_eq!(output.len(), 0);
        assert_eq!(scheduler.active_key_maps.len(), 0);
        assert_eq!(scheduler.pending.len(), 1);

        output =
            scheduler.process_signals(&[signal_schedule_until_released(KeyMapId(1), input('A'))]);

        assert_eq!(output.len(), 1);
        // Key map 1 is now active
        assert_eq!(scheduler.active_key_maps.len(), 1);
        // Key map 0 is cancelled
        assert_eq!(scheduler.pending.len(), 0);
    }

    #[test]
    fn cancel_pending_key_map_when_input_released() {
        let mut scheduler = KeyMapScheduler::new();

        let mut output = scheduler.process_signals(&[signal_schedule(
            KeyMapId(0),
            Duration::from_secs(2),
            &[cancel_if_key_map_performed(KeyMapId(1))],
            &[],
        )]);

        assert_eq!(output.len(), 0);
        assert_eq!(scheduler.active_key_maps.len(), 0);
        assert_eq!(scheduler.pending.len(), 1);

        output = scheduler.process_signals(&[signal_input_released(input('A'), TEST_DEVICE)]);

        assert_eq!(output.len(), 0);
        assert_eq!(scheduler.active_key_maps.len(), 0);
        assert_eq!(scheduler.pending.len(), 0);
    }

    #[test]
    fn perform_pending_key_map_after_delay() {
        let mut scheduler = KeyMapScheduler::new();

        let mut output = scheduler.process_signals(&[signal_schedule(
            KeyMapId(0),
            Duration::from_secs(2),
            &[],
            &[],
        )]);

        assert_eq!(output.len(), 0);
        assert_eq!(scheduler.active_key_maps.len(), 0);
        assert_eq!(scheduler.pending.len(), 1);

        output = scheduler.on_tick(scheduler.next_deadline().unwrap());

        assert_eq!(output.len(), 1);
        assert_eq!(scheduler.active_key_maps.len(), 1);
        assert_eq!(scheduler.pending.len(), 0);
    }
}
