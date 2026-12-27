use std::{
    collections::{HashMap, HashSet},
    time::Duration,
};

use tokio::time::Instant;

use crate::{
    device::DeviceHandle,
    input::InputRef,
    signal::{CancelCondition, PerformSignal, SchedulerSignal, StartAt, StopCondition},
    tree::KeyMapId,
};

pub struct KeyMapScheduler {
    pending: Vec<Pending>,
    /// Which key maps are currently performing actions.
    active_key_maps: HashMap<KeyMapId, Vec<StopCondition>>,
}

#[derive(Debug, Eq, PartialEq)]
struct Pending {
    key_map: KeyMapId,
    start: StartCondition,
    cancel_if: Vec<CancelCondition>,
    stop_when: Vec<StopCondition>,
    scheduled_at: Instant,
    /// Whether one of the stop conditions was met while it was pending. In this case,
    /// if it is still pending when the deadline is reached, then emit a down-up immediately.
    stopped_early: bool,
}

impl Pending {
    fn with_delay(
        now: Instant,
        delay: Duration,
        key_map: KeyMapId,
        cancel_if: &[CancelCondition],
        stop_when: &[StopCondition],
    ) -> Self {
        Self {
            key_map,
            start: StartCondition::Deadline(now + delay),
            cancel_if: cancel_if.to_vec(),
            stop_when: stop_when.to_vec(),
            scheduled_at: now,
            stopped_early: false,
        }
    }

    fn with_input_released(
        now: Instant,
        input: InputRef,
        device: DeviceHandle,
        key_map: KeyMapId,
        cancel_if: &[CancelCondition],
        stop_when: &[StopCondition],
    ) -> Self {
        Self {
            key_map,
            start: StartCondition::Released { input, device },
            cancel_if: cancel_if.to_vec(),
            stop_when: stop_when.to_vec(),
            scheduled_at: now,
            stopped_early: false,
        }
    }

    fn deadline(&self) -> Option<Instant> {
        match self.start {
            StartCondition::Deadline(instant) => Some(instant),
            StartCondition::Released { .. } => None,
        }
    }

    fn is_expired(&self, now: Instant) -> bool {
        match self.start {
            StartCondition::Deadline(instant) => instant <= now,
            StartCondition::Released { .. } => false,
        }
    }

    fn stop_early(&mut self, released_inputs: &HashSet<(InputRef, DeviceHandle)>) {
        for stop_cond in self.stop_when.iter() {
            match stop_cond {
                StopCondition::Released { input, device } => {
                    if released_inputs.contains(&(*input, *device)) {
                        self.stopped_early = true
                    }
                }
            }
        }
    }

    fn start_on_input_released(&self, released_inputs: &HashSet<(InputRef, DeviceHandle)>) -> bool {
        match self.start {
            StartCondition::Deadline(..) => false,
            StartCondition::Released { input, device } => {
                released_inputs.contains(&(input, device))
            }
        }
    }

    fn is_cancelled_by_perform(&self, key_map: KeyMapId) -> bool {
        self.cancel_if
            .contains(&CancelCondition::Performed { key_map })
    }

    fn is_cancelled(
        &self,
        now: Instant,
        advanced_key_maps: &HashSet<KeyMapId>,
        performed_key_maps: &HashSet<KeyMapId>,
        released_inputs: &HashSet<(InputRef, DeviceHandle)>,
    ) -> bool {
        for cancel_cond in self.cancel_if.iter() {
            let cancel: bool = match cancel_cond {
                CancelCondition::Advanced { key_map } => advanced_key_maps.contains(key_map),
                CancelCondition::Performed { key_map } => performed_key_maps.contains(key_map),
                CancelCondition::ReleasedBefore {
                    input,
                    device,
                    delay,
                } => {
                    released_inputs.contains(&(*input, *device))
                        && self
                            .scheduled_at
                            .checked_add(*delay)
                            .is_none_or(|deadline| now < deadline)
                }
            };

            if cancel {
                return true;
            }
        }

        false
    }
}

#[derive(Debug, Copy, Clone, Eq, PartialEq)]
enum StartCondition {
    Deadline(Instant),
    Released {
        input: InputRef,
        device: DeviceHandle,
    },
}

#[derive(Default)]
struct PerformSignals(Vec<PerformSignal>);

impl PerformSignals {
    /// Returns false, without adding a signal, if the key map already has one.
    fn start(&mut self, key_map: KeyMapId) -> bool {
        if self.0.iter().any(|s| s.key_map() == key_map) {
            return false;
        }

        self.0.push(PerformSignal::Start { key_map });
        true
    }

    fn stop(&mut self, key_map: KeyMapId) {
        self.0.push(PerformSignal::Stop { key_map });
    }
}

impl KeyMapScheduler {
    pub fn new() -> Self {
        Self {
            pending: Vec::new(),
            active_key_maps: HashMap::new(),
        }
    }

    pub fn process_signals(
        &mut self,
        now: Instant,
        signals: &[SchedulerSignal],
    ) -> Vec<PerformSignal> {
        let mut signals: Vec<SchedulerSignal> = signals.to_vec();
        signals.sort();
        signals.dedup();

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

        // A key map that still has to wait hasn't been performed yet, so it must not cancel
        // others until it is.
        let performed_key_maps: HashSet<KeyMapId> = schedule_candidates
            .iter()
            .filter(|s| s.is_immediate())
            .filter_map(|s| s.scheduled_key_map())
            .collect();

        schedule_candidates.retain(|s| !s.is_cancelled_by_perform(&performed_key_maps));

        let mut output_signals = PerformSignals::default();

        for candidate in schedule_candidates.iter() {
            if let SchedulerSignal::ScheduleKeyMap {
                key_map,
                start_at,
                cancel_if,
                stop_when,
            } = candidate
            {
                if start_at.is_immediate() {
                    // Do not schedule if it is already active or already
                    // in output_signals.
                    if self.active_key_maps.contains_key(key_map) || !output_signals.start(*key_map)
                    {
                        continue;
                    }

                    self.active_key_maps.insert(*key_map, stop_when.clone());

                    if candidate.is_stopped_by_released_input(&released_inputs) {
                        output_signals.stop(*key_map);
                        self.active_key_maps.remove(key_map);
                    }
                } else {
                    let pending: Pending = match start_at {
                        StartAt::After { delay } => {
                            Pending::with_delay(now, *delay, *key_map, cancel_if, stop_when)
                        }
                        StartAt::Released { input, device } => Pending::with_input_released(
                            now, *input, *device, *key_map, cancel_if, stop_when,
                        ),
                    };

                    // Replace any existing pending key maps with the new one.
                    self.pending.retain(|p| p.key_map != pending.key_map);
                    self.pending.push(pending);
                }
            }
        }

        for (input, device) in released_inputs.iter() {
            self.stop_key_maps_on_release(*input, *device, &mut output_signals);
        }

        self.pending
            .iter_mut()
            .for_each(|p| p.stop_early(&released_inputs));

        // Cancel before starting on release so that releasing too early
        // cancels a key map instead of starting it.
        self.pending.retain(|p| {
            !p.is_cancelled(
                now,
                &advanced_key_maps,
                &performed_key_maps,
                &released_inputs,
            )
        });

        // E.g when released between a long press and an extra long press, the long press
        // starts and must cancel the short press that is also waiting for the release.
        let started_on_release: Vec<KeyMapId> = self
            .pending
            .iter()
            .filter(|p| p.start_on_input_released(&released_inputs))
            .map(|p| p.key_map)
            .collect();

        self.pending.retain(|p| {
            !started_on_release
                .iter()
                .any(|key_map| p.is_cancelled_by_perform(*key_map))
        });

        // Perform any pending key maps that start when an input is released.
        self.pending.retain(|p| {
            if p.start_on_input_released(&released_inputs) {
                Self::perform_pending(p, &mut self.active_key_maps, &mut output_signals);
                false
            } else {
                true
            }
        });

        output_signals.0
    }

    fn stop_key_maps_on_release(
        &mut self,
        input: InputRef,
        device: DeviceHandle,
        output_signals: &mut PerformSignals,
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
            output_signals.stop(key_map);
        }
    }

    pub fn on_tick(&mut self, now: Instant) -> Vec<PerformSignal> {
        let mut output_signals = PerformSignals::default();

        let expired: Vec<(KeyMapId, Instant)> = self
            .pending
            .iter()
            .filter(|p| p.is_expired(now))
            .filter_map(|p| p.deadline().map(|deadline| (p.key_map, deadline)))
            .collect();

        // The tick can be late, so a key map must not be cancelled by one that has
        // a later deadline than its own.
        self.pending.retain(|p| {
            !expired.iter().any(|(key_map, deadline)| {
                p.is_cancelled_by_perform(*key_map) && p.deadline().is_none_or(|d| *deadline <= d)
            })
        });

        self.pending.retain(|p| {
            if p.is_expired(now) {
                Self::perform_pending(&p, &mut self.active_key_maps, &mut output_signals);
                false
            } else {
                true
            }
        });

        output_signals.0
    }

    /// Forget all key maps and return the signals to stop the active ones.
    pub fn reset(&mut self) -> Vec<PerformSignal> {
        self.pending.clear();

        self.active_key_maps
            .drain()
            .map(|(key_map, _)| PerformSignal::Stop { key_map })
            .collect()
    }

    fn perform_pending(
        pending: &Pending,
        active_key_maps: &mut HashMap<KeyMapId, Vec<StopCondition>>,
        output_signals: &mut PerformSignals,
    ) {
        if active_key_maps.contains_key(&pending.key_map) || !output_signals.start(pending.key_map)
        {
            return;
        }

        active_key_maps.insert(pending.key_map, pending.stop_when.clone());

        if pending.stopped_early {
            active_key_maps.remove(&pending.key_map);
            output_signals.stop(pending.key_map);
        }
    }

    pub fn next_deadline(&self) -> Option<Instant> {
        self.pending.iter().filter_map(|p| p.deadline()).min()
    }
}

impl SchedulerSignal {
    fn is_immediate(&self) -> bool {
        matches!(self, SchedulerSignal::ScheduleKeyMap { start_at, .. } if start_at.is_immediate())
    }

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
                // Released in the same batch it was scheduled, so no time has passed.
                if let CancelCondition::ReleasedBefore {
                    input,
                    device,
                    delay,
                } = cancel_cond
                    && !delay.is_zero()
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
    use tokio::time::Instant;

    use crate::{
        device::DeviceHandle,
        scheduler::{KeyMapScheduler, Pending},
        signal::{CancelCondition, PerformSignal, SchedulerSignal, StartAt, StopCondition},
        test_utils::{
            cancel_if_key_map_advanced, cancel_if_key_map_performed, cancel_if_released_before,
            input, signal_input_released, signal_key_map_advanced, signal_schedule,
            signal_schedule_on_release, signal_schedule_until_released, stop_when_released,
        },
        tree::KeyMapId,
    };

    const TEST_DEVICE: DeviceHandle = DeviceHandle(0);

    const LONG_PRESS: Duration = Duration::from_millis(500);
    const XLONG_PRESS: Duration = Duration::from_millis(1000);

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

        let output = scheduler.process_signals(
            Instant::now(),
            &[signal_schedule_until_released(KeyMapId(0), input('A'))],
        );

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

        let output = scheduler.process_signals(
            Instant::now(),
            &[
                signal_schedule_until_released(KeyMapId(0), input('A')),
                signal_schedule_until_released(KeyMapId(0), input('A')),
            ],
        );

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

        scheduler.process_signals(
            Instant::now(),
            &[signal_schedule_until_released(KeyMapId(0), input('A'))],
        );

        let output = scheduler.process_signals(
            Instant::now(),
            &[signal_input_released(input('A'), TEST_DEVICE)],
        );

        assert_eq!(output, &[stop_signal(KeyMapId(0))]);
        assert_eq!(scheduler.active_key_maps.len(), 0);
    }

    #[test]
    fn stop_key_map_once_if_duplicate_input_released_signals() {
        let mut scheduler = KeyMapScheduler::new();

        let mut output = scheduler.process_signals(
            Instant::now(),
            &[signal_schedule_until_released(KeyMapId(0), input('A'))],
        );

        assert_eq!(output, &[start_signal(KeyMapId(0))]);

        output = scheduler.process_signals(
            Instant::now(),
            &[
                signal_input_released(input('A'), TEST_DEVICE),
                signal_input_released(input('A'), TEST_DEVICE),
            ],
        );

        assert_eq!(output, &[stop_signal(KeyMapId(0))]);
        assert_eq!(scheduler.active_key_maps.len(), 0);
    }

    #[test]
    fn cancel_zero_delay_key_map_when_cancelling_key_map_performed_in_same_batch() {
        let mut scheduler = KeyMapScheduler::new();

        let output = scheduler.process_signals(
            Instant::now(),
            &[
                signal_schedule(
                    KeyMapId(0),
                    Duration::ZERO,
                    &[cancel_if_key_map_performed(KeyMapId(1))],
                    &[],
                ),
                signal_schedule_until_released(KeyMapId(1), input('A')),
            ],
        );

        assert_eq!(output, &[start_signal(KeyMapId(1))]);
        assert_eq!(scheduler.active_key_maps.len(), 1);
    }

    #[test]
    fn cancel_delayed_key_map_when_cancelling_key_map_performed_in_same_batch() {
        let mut scheduler = KeyMapScheduler::new();

        let output = scheduler.process_signals(
            Instant::now(),
            &[
                signal_schedule(
                    KeyMapId(0),
                    Duration::from_secs(1),
                    &[cancel_if_key_map_performed(KeyMapId(1))],
                    &[],
                ),
                signal_schedule_until_released(KeyMapId(1), input('A')),
            ],
        );

        assert_eq!(output, &[start_signal(KeyMapId(1))]);
        assert_eq!(scheduler.active_key_maps.len(), 1);
    }

    #[test]
    fn cancel_key_map_when_cancelling_key_map_advanced_in_same_batch() {
        let mut scheduler = KeyMapScheduler::new();

        let output = scheduler.process_signals(
            Instant::now(),
            &[
                signal_schedule(
                    KeyMapId(0),
                    Duration::ZERO,
                    &[cancel_if_key_map_advanced(KeyMapId(1))],
                    &[],
                ),
                signal_key_map_advanced(KeyMapId(1)),
            ],
        );

        assert_eq!(output.len(), 0);
        assert_eq!(scheduler.active_key_maps.len(), 0);
    }

    #[test]
    fn cancel_key_map_when_cancelling_input_released_in_same_batch() {
        let mut scheduler = KeyMapScheduler::new();

        let output = scheduler.process_signals(
            Instant::now(),
            &[
                signal_schedule(
                    KeyMapId(0),
                    Duration::ZERO,
                    &[cancel_if_released_before(
                        input('A'),
                        Duration::from_secs(2),
                    )],
                    &[],
                ),
                signal_input_released(input('A'), TEST_DEVICE),
            ],
        );

        assert_eq!(output.len(), 0);
        assert_eq!(scheduler.active_key_maps.len(), 0);
    }

    #[test]
    fn perform_down_up_immediately_when_stop_condition_in_same_batch() {
        let mut scheduler = KeyMapScheduler::new();

        let output = scheduler.process_signals(
            Instant::now(),
            &[
                signal_schedule(
                    KeyMapId(0),
                    Duration::ZERO,
                    &[],
                    &[stop_when_released(input('A'))],
                ),
                signal_input_released(input('A'), TEST_DEVICE),
            ],
        );

        assert_eq!(
            output,
            &[start_signal(KeyMapId(0)), stop_signal(KeyMapId(0))]
        );
        // The key map is never stored as active.
        assert_eq!(scheduler.active_key_maps.len(), 0);
    }

    #[test]
    fn cancel_pending_key_map_when_cancel_condition_received() {
        let mut scheduler = KeyMapScheduler::new();

        let mut output = scheduler.process_signals(
            Instant::now(),
            &[signal_schedule(
                KeyMapId(0),
                Duration::from_secs(2),
                &[cancel_if_released_before(
                    input('A'),
                    Duration::from_secs(2),
                )],
                &[],
            )],
        );

        assert_eq!(output.len(), 0);
        assert_eq!(scheduler.active_key_maps.len(), 0);

        output = scheduler.process_signals(
            Instant::now(),
            &[signal_input_released(input('A'), TEST_DEVICE)],
        );

        assert_eq!(output.len(), 0);
        assert_eq!(scheduler.active_key_maps.len(), 0);
    }

    #[test]
    fn do_not_schedule_key_map_that_is_already_active() {
        let mut scheduler = KeyMapScheduler::new();

        let mut output = scheduler.process_signals(
            Instant::now(),
            &[signal_schedule(
                KeyMapId(0),
                Duration::ZERO,
                &[cancel_if_released_before(
                    input('A'),
                    Duration::from_secs(2),
                )],
                &[],
            )],
        );

        assert_eq!(output, &[start_signal(KeyMapId(0))]);
        assert_eq!(scheduler.active_key_maps.len(), 1);

        // Schedule it again.
        output = scheduler.process_signals(
            Instant::now(),
            &[signal_schedule(
                KeyMapId(0),
                Duration::ZERO,
                &[cancel_if_released_before(
                    input('A'),
                    Duration::from_secs(2),
                )],
                &[],
            )],
        );

        assert_eq!(output.len(), 0);
        assert_eq!(scheduler.active_key_maps.len(), 1);
    }

    #[test]
    fn cancel_pending_key_map_when_cancelling_key_map_advanced() {
        let mut scheduler = KeyMapScheduler::new();

        let mut output = scheduler.process_signals(
            Instant::now(),
            &[signal_schedule(
                KeyMapId(0),
                Duration::from_secs(2),
                &[cancel_if_key_map_advanced(KeyMapId(1))],
                &[],
            )],
        );

        assert_eq!(output.len(), 0);
        assert_eq!(scheduler.active_key_maps.len(), 0);
        assert_eq!(scheduler.pending.len(), 1);

        output = scheduler.process_signals(Instant::now(), &[signal_key_map_advanced(KeyMapId(1))]);

        assert_eq!(output.len(), 0);
        assert_eq!(scheduler.active_key_maps.len(), 0);
        assert_eq!(scheduler.pending.len(), 0);
    }

    #[test]
    fn cancel_pending_key_map_when_cancelling_key_map_performed() {
        let mut scheduler = KeyMapScheduler::new();

        let mut output = scheduler.process_signals(
            Instant::now(),
            &[signal_schedule(
                KeyMapId(0),
                Duration::from_secs(2),
                &[cancel_if_key_map_performed(KeyMapId(1))],
                &[],
            )],
        );

        assert_eq!(output.len(), 0);
        assert_eq!(scheduler.active_key_maps.len(), 0);
        assert_eq!(scheduler.pending.len(), 1);

        output = scheduler.process_signals(
            Instant::now(),
            &[signal_schedule_until_released(KeyMapId(1), input('A'))],
        );

        assert_eq!(output.len(), 1);
        // Key map 1 is now active
        assert_eq!(scheduler.active_key_maps.len(), 1);
        // Key map 0 is cancelled
        assert_eq!(scheduler.pending.len(), 0);
    }

    #[test]
    fn cancel_pending_key_map_when_input_released() {
        let mut scheduler = KeyMapScheduler::new();

        let mut output = scheduler.process_signals(
            Instant::now(),
            &[signal_schedule(
                KeyMapId(0),
                Duration::from_secs(2),
                &[cancel_if_released_before(
                    input('A'),
                    Duration::from_secs(2),
                )],
                &[],
            )],
        );

        assert_eq!(output.len(), 0);
        assert_eq!(scheduler.active_key_maps.len(), 0);
        assert_eq!(scheduler.pending.len(), 1);

        output = scheduler.process_signals(
            Instant::now(),
            &[signal_input_released(input('A'), TEST_DEVICE)],
        );

        assert_eq!(output.len(), 0);
        assert_eq!(scheduler.active_key_maps.len(), 0);
        assert_eq!(scheduler.pending.len(), 0);
    }

    #[test]
    fn perform_pending_key_map_after_delay() {
        let mut scheduler = KeyMapScheduler::new();

        let mut output = scheduler.process_signals(
            Instant::now(),
            &[signal_schedule(
                KeyMapId(0),
                Duration::from_secs(2),
                &[],
                &[stop_when_released(input('A'))],
            )],
        );

        assert_eq!(output.len(), 0);
        assert_eq!(scheduler.active_key_maps.len(), 0);
        assert_eq!(scheduler.pending.len(), 1);

        output = scheduler.on_tick(scheduler.next_deadline().unwrap());

        assert_eq!(output, &[start_signal(KeyMapId(0))]);
        assert_eq!(scheduler.active_key_maps.len(), 1);
        assert_eq!(scheduler.pending.len(), 0);

        output = scheduler.process_signals(
            Instant::now(),
            &[signal_input_released(input('A'), TEST_DEVICE)],
        );

        assert_eq!(output, &[stop_signal(KeyMapId(0))]);
        assert_eq!(scheduler.active_key_maps.len(), 0);
        assert_eq!(scheduler.pending.len(), 0);
    }

    #[test]
    fn perform_pending_key_map_down_up_when_stopped_early() {
        let mut scheduler = KeyMapScheduler::new();

        scheduler.process_signals(
            Instant::now(),
            &[signal_schedule(
                KeyMapId(0),
                Duration::from_secs(2),
                &[],
                &[stop_when_released(input('A'))],
            )],
        );

        let mut output = scheduler.process_signals(
            Instant::now(),
            &[signal_input_released(input('A'), TEST_DEVICE)],
        );

        assert_eq!(output.len(), 0);
        assert_eq!(scheduler.active_key_maps.len(), 0);
        assert_eq!(scheduler.pending.len(), 1);

        output = scheduler.on_tick(scheduler.next_deadline().unwrap());

        assert_eq!(
            output,
            &[start_signal(KeyMapId(0)), stop_signal(KeyMapId(0))]
        );
        assert_eq!(scheduler.active_key_maps.len(), 0);
        assert_eq!(scheduler.pending.len(), 0);
    }

    /// Like the shorter of two overlapping long presses.
    fn schedule_long_press_on_release(now: Instant, scheduler: &mut KeyMapScheduler) {
        scheduler.process_signals(
            now,
            &[signal_schedule_on_release(
                KeyMapId(0),
                input('A'),
                &[cancel_if_released_before(
                    input('A'),
                    Duration::from_secs(2),
                )],
                &[stop_when_released(input('A'))],
            )],
        );
    }

    #[test]
    fn cancel_pending_key_map_when_released_before_delay() {
        let mut scheduler = KeyMapScheduler::new();
        let now = Instant::now();
        schedule_long_press_on_release(now, &mut scheduler);

        let output = scheduler.process_signals(
            now + Duration::from_secs(1),
            &[signal_input_released(input('A'), TEST_DEVICE)],
        );

        assert_eq!(output.len(), 0);
        assert_eq!(scheduler.pending.len(), 0);
    }

    #[test]
    fn start_pending_key_map_when_released_after_delay() {
        let mut scheduler = KeyMapScheduler::new();
        let now = Instant::now();
        schedule_long_press_on_release(now, &mut scheduler);

        let output = scheduler.process_signals(
            now + Duration::from_secs(3),
            &[signal_input_released(input('A'), TEST_DEVICE)],
        );

        assert_eq!(
            output,
            &[start_signal(KeyMapId(0)), stop_signal(KeyMapId(0))]
        );
        assert_eq!(scheduler.pending.len(), 0);
    }

    #[test]
    fn perform_pending_key_map_when_input_released() {
        let mut scheduler = KeyMapScheduler::new();

        let mut output = scheduler.process_signals(
            Instant::now(),
            &[signal_schedule_on_release(
                KeyMapId(0),
                input('A'),
                &[],
                &[stop_when_released(input('A'))],
            )],
        );

        assert_eq!(output.len(), 0);
        assert_eq!(scheduler.active_key_maps.len(), 0);
        assert_eq!(scheduler.pending.len(), 1);

        output = scheduler.process_signals(
            Instant::now(),
            &[signal_input_released(input('A'), TEST_DEVICE)],
        );

        assert_eq!(
            output,
            &[start_signal(KeyMapId(0)), stop_signal(KeyMapId(0))]
        );
        assert_eq!(scheduler.active_key_maps.len(), 0);
        assert_eq!(scheduler.pending.len(), 0);
    }

    /// Key map 0 = short press A, key map 1 = long press A.
    fn schedule_short_and_long_press(now: Instant) -> KeyMapScheduler {
        let mut scheduler = KeyMapScheduler::new();

        let output = scheduler.process_signals(
            now,
            &[
                signal_schedule_on_release(
                    KeyMapId(0),
                    input('A'),
                    &[cancel_if_key_map_performed(KeyMapId(1))],
                    &[stop_when_released(input('A'))],
                ),
                signal_schedule(
                    KeyMapId(1),
                    LONG_PRESS,
                    &[cancel_if_released_before(input('A'), LONG_PRESS)],
                    &[stop_when_released(input('A'))],
                ),
            ],
        );

        assert_eq!(output, &[]);
        assert_eq!(scheduler.pending.len(), 2);

        scheduler
    }

    #[test]
    fn only_perform_short_press_when_released_before_long_press() {
        let now = Instant::now();
        let mut scheduler = schedule_short_and_long_press(now);

        let output = scheduler.process_signals(
            now + Duration::from_millis(100),
            &[signal_input_released(input('A'), TEST_DEVICE)],
        );

        assert_eq!(
            output,
            &[start_signal(KeyMapId(0)), stop_signal(KeyMapId(0))]
        );
        assert_eq!(scheduler.pending, &[]);
        assert_eq!(scheduler.active_key_maps.len(), 0);
    }

    #[test]
    fn only_perform_long_press_when_held_until_deadline() {
        let now = Instant::now();
        let mut scheduler = schedule_short_and_long_press(now);

        assert_eq!(
            scheduler.on_tick(now + LONG_PRESS),
            &[start_signal(KeyMapId(1))]
        );
        // The short press is cancelled.
        assert_eq!(scheduler.pending, &[]);

        let output = scheduler.process_signals(
            now + LONG_PRESS + Duration::from_millis(100),
            &[signal_input_released(input('A'), TEST_DEVICE)],
        );

        assert_eq!(output, &[stop_signal(KeyMapId(1))]);
        assert_eq!(scheduler.active_key_maps.len(), 0);
    }

    /// Key map 0 = short press A, key map 1 = long press A, key map 2 = extra long press A.
    #[test]
    fn only_perform_long_press_when_released_before_extra_long_press() {
        let mut scheduler = KeyMapScheduler::new();
        let now = Instant::now();
        let stop_when = [stop_when_released(input('A'))];

        scheduler.process_signals(
            now,
            &[
                signal_schedule_on_release(
                    KeyMapId(0),
                    input('A'),
                    &[
                        cancel_if_key_map_performed(KeyMapId(1)),
                        cancel_if_key_map_performed(KeyMapId(2)),
                    ],
                    &stop_when,
                ),
                signal_schedule_on_release(
                    KeyMapId(1),
                    input('A'),
                    &[
                        cancel_if_key_map_performed(KeyMapId(2)),
                        cancel_if_released_before(input('A'), LONG_PRESS),
                    ],
                    &stop_when,
                ),
                signal_schedule(
                    KeyMapId(2),
                    XLONG_PRESS,
                    &[cancel_if_released_before(input('A'), XLONG_PRESS)],
                    &stop_when,
                ),
            ],
        );

        let output = scheduler.process_signals(
            now + Duration::from_millis(700),
            &[signal_input_released(input('A'), TEST_DEVICE)],
        );

        assert_eq!(
            output,
            &[start_signal(KeyMapId(1)), stop_signal(KeyMapId(1))]
        );
        assert_eq!(scheduler.pending, &[]);
    }

    #[test]
    fn late_tick_does_not_cancel_key_map_with_earlier_deadline() {
        let mut scheduler = KeyMapScheduler::new();
        let now = Instant::now();

        scheduler.process_signals(
            now,
            &[
                signal_schedule(
                    KeyMapId(0),
                    LONG_PRESS,
                    &[cancel_if_key_map_performed(KeyMapId(1))],
                    &[],
                ),
                signal_schedule(KeyMapId(1), XLONG_PRESS, &[], &[]),
            ],
        );

        assert_eq!(
            scheduler.on_tick(now + XLONG_PRESS),
            &[start_signal(KeyMapId(0)), start_signal(KeyMapId(1))]
        );
    }

    #[test]
    fn start_immediate_key_map_once_when_scheduled_twice() {
        let mut scheduler = KeyMapScheduler::new();
        let now = Instant::now();

        // Different stop conditions so the signals are not removed as duplicates.
        let output = scheduler.process_signals(
            now,
            &[
                signal_schedule(
                    KeyMapId(0),
                    Duration::ZERO,
                    &[],
                    &[stop_when_released(input('A'))],
                ),
                signal_schedule(
                    KeyMapId(0),
                    Duration::ZERO,
                    &[],
                    &[stop_when_released(input('B'))],
                ),
            ],
        );

        assert_eq!(output, &[start_signal(KeyMapId(0))]);
        assert_eq!(scheduler.active_key_maps.len(), 1);
    }

    #[test]
    fn start_pending_key_map_once_when_scheduled_twice() {
        let mut scheduler = KeyMapScheduler::new();
        let now = Instant::now();

        // Different stop conditions so the signals are not removed as duplicates.
        let mut output = scheduler.process_signals(
            now,
            &[
                signal_schedule(
                    KeyMapId(0),
                    Duration::from_secs(2),
                    &[],
                    &[stop_when_released(input('A'))],
                ),
                signal_schedule(
                    KeyMapId(0),
                    Duration::from_secs(2),
                    &[],
                    &[stop_when_released(input('B'))],
                ),
            ],
        );

        assert_eq!(output.len(), 0);

        output = scheduler.on_tick(now + Duration::from_secs(2));

        assert_eq!(output, &[start_signal(KeyMapId(0))]);
        assert_eq!(scheduler.active_key_maps.len(), 1);
    }

    #[test]
    fn do_not_start_pending_key_map_that_is_already_active() {
        let mut scheduler = KeyMapScheduler::new();
        let now = Instant::now();

        scheduler.process_signals(
            now,
            &[signal_schedule(
                KeyMapId(0),
                Duration::from_secs(2),
                &[],
                &[stop_when_released(input('A'))],
            )],
        );

        // Start the same key map while it is still pending.
        let mut output = scheduler.process_signals(
            now,
            &[signal_schedule_until_released(KeyMapId(0), input('A'))],
        );

        assert_eq!(output, &[start_signal(KeyMapId(0))]);

        output = scheduler.on_tick(now + Duration::from_secs(2));

        assert_eq!(output, &[]);
        assert_eq!(scheduler.active_key_maps.len(), 1);
        assert_eq!(scheduler.pending.len(), 0);
    }

    #[test]
    fn perform_down_up_once_when_scheduled_twice_and_stopped_in_same_batch() {
        let mut scheduler = KeyMapScheduler::new();

        // Different stop conditions so the signals are not removed as duplicates.
        let output = scheduler.process_signals(
            Instant::now(),
            &[
                signal_schedule(
                    KeyMapId(0),
                    Duration::ZERO,
                    &[],
                    &[stop_when_released(input('A'))],
                ),
                signal_schedule(
                    KeyMapId(0),
                    Duration::ZERO,
                    &[],
                    &[
                        stop_when_released(input('A')),
                        stop_when_released(input('B')),
                    ],
                ),
                signal_input_released(input('A'), TEST_DEVICE),
            ],
        );

        assert_eq!(
            output,
            &[start_signal(KeyMapId(0)), stop_signal(KeyMapId(0))]
        );
        // The key map is never stored as active.
        assert_eq!(scheduler.active_key_maps.len(), 0);
    }

    #[test]
    fn reset_stops_active_and_forgets_pending_key_maps() {
        let mut scheduler = KeyMapScheduler::new();

        scheduler.process_signals(
            Instant::now(),
            &[
                signal_schedule_until_released(KeyMapId(0), input('A')),
                signal_schedule(KeyMapId(1), Duration::from_secs(2), &[], &[]),
            ],
        );

        assert_eq!(scheduler.reset(), &[stop_signal(KeyMapId(0))]);
        assert_eq!(scheduler.active_key_maps.len(), 0);
        assert_eq!(scheduler.next_deadline(), None);
    }

    #[test]
    fn next_deadline_returns_deadline_in_the_past() {
        let mut scheduler = KeyMapScheduler::new();
        let scheduled_at = Instant::now() - Duration::from_secs(5);

        scheduler.process_signals(
            scheduled_at,
            &[signal_schedule(
                KeyMapId(0),
                Duration::from_secs(2),
                &[],
                &[],
            )],
        );

        let deadline = scheduler.next_deadline().unwrap();

        assert_eq!(deadline, scheduled_at + Duration::from_secs(2));
        assert!(deadline < Instant::now());
    }

    #[test]
    fn replace_pending_key_map_with_new_deadline() {
        let mut scheduler = KeyMapScheduler::new();

        let now = Instant::now();

        let mut output = scheduler.process_signals(
            now,
            &[signal_schedule(
                KeyMapId(0),
                Duration::from_secs(2),
                &[],
                &[],
            )],
        );

        assert_eq!(output.len(), 0);
        assert_eq!(scheduler.active_key_maps.len(), 0);
        assert_eq!(
            scheduler.pending,
            &[Pending::with_delay(
                now,
                Duration::from_secs(2),
                KeyMapId(0),
                &[],
                &[]
            )]
        );

        // The key map should have a new pending deadline.
        let now = Instant::now();

        output = scheduler.process_signals(
            now,
            &[signal_schedule(
                KeyMapId(0),
                Duration::from_secs(2),
                &[],
                &[stop_when_released(input('A'))],
            )],
        );

        assert_eq!(output.len(), 0);
        assert_eq!(scheduler.active_key_maps.len(), 0);
        assert_eq!(
            scheduler.pending,
            &[Pending::with_delay(
                now,
                Duration::from_secs(2),
                KeyMapId(0),
                &[],
                &[stop_when_released(input('A'))]
            )]
        );
    }
}
