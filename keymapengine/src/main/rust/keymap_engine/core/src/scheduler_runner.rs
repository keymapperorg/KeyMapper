use std::sync::{Arc, Mutex};

use tokio::{
    runtime::Handle,
    sync::Notify,
    task::JoinHandle,
    time::{Instant, timeout_at},
};

use crate::{
    performer::Performer,
    scheduler::KeyMapScheduler,
    signal::{PerformSignal, SchedulerSignal},
};

/// Owns the scheduler so that every signal it outputs is performed, and pending key maps
/// are started when their deadline is reached.
pub struct SchedulerRunner {
    shared: Arc<Shared>,
    deadline_task: JoinHandle<()>,
}

struct Shared {
    /// This is locked while calling the performer so that key maps are always started and
    /// stopped in order. The performer must not call back into the runner.
    scheduler: Mutex<KeyMapScheduler>,
    /// Wake up the scheduling thread when the next deadline may have changed.
    notify_changed: Notify,
    performer: Arc<dyn Performer>,
}

impl SchedulerRunner {
    /// The runtime must have time enabled.
    pub fn new(runtime: &Handle, performer: Arc<dyn Performer>) -> Self {
        let shared = Arc::new(Shared {
            scheduler: Mutex::new(KeyMapScheduler::new()),
            notify_changed: Notify::new(),
            performer,
        });

        Self {
            deadline_task: runtime.spawn(shared.clone().start_processing_deadlines()),
            shared,
        }
    }

    pub fn process_signals(&self, signals: &[SchedulerSignal]) {
        let mut scheduler = self.shared.scheduler.lock().unwrap();
        let now = Instant::now();

        // The task may not have woken up yet for a deadline that has passed. Perform it
        // first so that these signals can not cancel it.
        self.shared.perform(scheduler.on_tick(now));
        self.shared.perform(scheduler.process_signals(now, signals));
        self.shared.notify_changed.notify_one();
    }

    /// Stop all active key maps and forget the pending ones.
    pub fn reset(&self) {
        let mut scheduler = self.shared.scheduler.lock().unwrap();

        self.shared.perform(scheduler.reset());
        self.shared.notify_changed.notify_one();
    }
}

impl Drop for SchedulerRunner {
    fn drop(&mut self) {
        // Abort because dropping a JoinHandle does not stop the task.
        self.deadline_task.abort();
    }
}

impl Shared {
    async fn start_processing_deadlines(self: Arc<Self>) {
        loop {
            let deadline = self.scheduler.lock().unwrap().next_deadline();

            match deadline {
                None => self.notify_changed.notified().await,
                Some(deadline) => {
                    // An error means the deadline was reached before anything changed.
                    if timeout_at(deadline, self.notify_changed.notified())
                        .await
                        .is_err()
                    {
                        let mut scheduler = self.scheduler.lock().unwrap();
                        self.perform(scheduler.on_tick(Instant::now()));
                    }
                }
            }
        }
    }

    fn perform(&self, signals: Vec<PerformSignal>) {
        for signal in signals {
            match signal {
                PerformSignal::Start { key_map } => self.performer.on_activate_key_map(key_map),
                PerformSignal::Stop { key_map } => self.performer.on_deactivate_key_map(key_map),
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use std::{sync::Arc, time::Duration};

    use pretty_assertions::assert_eq;
    use tokio::{runtime::Handle, time::sleep};

    use crate::{
        scheduler_runner::SchedulerRunner,
        signal::{PerformSignal, SchedulerSignal},
        test_utils::{
            RecordingPerformer, TEST_DEVICE, cancel_if_released_before, input,
            signal_input_released, signal_schedule, signal_schedule_until_released,
            stop_when_released,
        },
        tree::KeyMapId,
    };

    const START_0: PerformSignal = PerformSignal::Start {
        key_map: KeyMapId(0),
    };

    const STOP_0: PerformSignal = PerformSignal::Stop {
        key_map: KeyMapId(0),
    };

    const START_1: PerformSignal = PerformSignal::Start {
        key_map: KeyMapId(1),
    };

    fn create_runner() -> (SchedulerRunner, Arc<RecordingPerformer>) {
        let performer = Arc::new(RecordingPerformer::default());
        let runner = SchedulerRunner::new(&Handle::current(), performer.clone());
        (runner, performer)
    }

    fn schedule_after(key_map: KeyMapId, delay: Duration) -> SchedulerSignal {
        signal_schedule(key_map, delay, &[], &[stop_when_released(input('A'))])
    }

    /// Like a long press, which is cancelled if the input is released too soon.
    fn schedule_long_press(key_map: KeyMapId, delay: Duration) -> SchedulerSignal {
        signal_schedule(
            key_map,
            delay,
            &[cancel_if_released_before(input('A'), delay)],
            &[stop_when_released(input('A'))],
        )
    }

    #[tokio::test(start_paused = true)]
    async fn perform_immediate_key_map_until_released() {
        let (runner, performer) = create_runner();

        runner.process_signals(&[signal_schedule_until_released(KeyMapId(0), input('A'))]);
        assert_eq!(performer.calls(), &[START_0]);

        runner.process_signals(&[signal_input_released(input('A'), TEST_DEVICE)]);
        assert_eq!(performer.calls(), &[START_0, STOP_0]);
    }

    #[tokio::test(start_paused = true)]
    async fn perform_pending_key_map_at_deadline() {
        let (runner, performer) = create_runner();

        runner.process_signals(&[schedule_after(KeyMapId(0), Duration::from_secs(2))]);

        sleep(Duration::from_millis(1990)).await;
        assert_eq!(performer.calls(), &[]);

        sleep(Duration::from_millis(20)).await;
        assert_eq!(performer.calls(), &[START_0]);
    }

    #[tokio::test(start_paused = true)]
    async fn refresh_deadline_when_earlier_key_map_scheduled() {
        let (runner, performer) = create_runner();

        runner.process_signals(&[schedule_after(KeyMapId(0), Duration::from_secs(10))]);
        // Let the task start waiting for the first deadline.
        sleep(Duration::from_secs(1)).await;

        runner.process_signals(&[schedule_after(KeyMapId(1), Duration::from_secs(1))]);
        sleep(Duration::from_secs(2)).await;
        assert_eq!(performer.calls(), &[START_1]);

        sleep(Duration::from_secs(8)).await;
        assert_eq!(performer.calls(), &[START_1, START_0]);
    }

    #[tokio::test(start_paused = true)]
    async fn do_not_perform_cancelled_key_map() {
        let (runner, performer) = create_runner();

        runner.process_signals(&[schedule_long_press(KeyMapId(0), Duration::from_secs(2))]);
        sleep(Duration::from_secs(1)).await;

        runner.process_signals(&[signal_input_released(input('A'), TEST_DEVICE)]);
        sleep(Duration::from_secs(5)).await;

        assert_eq!(performer.calls(), &[]);
    }

    /// This uses the real clock. Blocking the only thread stops the task from waking up.
    #[tokio::test]
    async fn perform_overdue_key_map_before_processing_signals() {
        let (runner, performer) = create_runner();

        runner.process_signals(&[schedule_long_press(KeyMapId(0), Duration::from_millis(1))]);
        std::thread::sleep(Duration::from_millis(5));

        runner.process_signals(&[signal_input_released(input('A'), TEST_DEVICE)]);

        assert_eq!(performer.calls(), &[START_0, STOP_0]);
    }

    #[tokio::test(start_paused = true)]
    async fn reset_stops_active_and_forgets_pending_key_maps() {
        let (runner, performer) = create_runner();

        runner.process_signals(&[
            signal_schedule_until_released(KeyMapId(0), input('A')),
            schedule_after(KeyMapId(1), Duration::from_secs(2)),
        ]);

        runner.reset();
        sleep(Duration::from_secs(5)).await;

        assert_eq!(performer.calls(), &[START_0, STOP_0]);
    }

    #[tokio::test(start_paused = true)]
    async fn do_not_perform_pending_key_map_after_drop() {
        let (runner, performer) = create_runner();

        runner.process_signals(&[schedule_after(KeyMapId(0), Duration::from_secs(2))]);
        drop(runner);
        sleep(Duration::from_secs(5)).await;

        assert_eq!(performer.calls(), &[]);
    }
}
