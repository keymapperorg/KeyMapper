use std::{
    sync::{Arc, Mutex},
    time::Duration,
};

use crate::{
    condition_filter::NoopConditionFilter,
    detector::Detector,
    device::DeviceHandle,
    input::InputRef,
    performer::Performer,
    signal::{CancelCondition, PerformSignal, SchedulerSignal, StartAt, StopCondition},
    tree::{Edge, EdgeKind, KeyMapId, Leaf, NodeId, Tree},
};

pub const TEST_DEVICE: DeviceHandle = DeviceHandle(0);

impl Detector {
    pub fn with_tree(tree: Tree) -> Self {
        Self::new(tree, Arc::new(NoopConditionFilter::new()))
    }
}

/// Stores the calls so that tests can assert on them.
#[derive(Default)]
pub struct RecordingPerformer {
    calls: Mutex<Vec<PerformSignal>>,
}

impl RecordingPerformer {
    /// Every call so far in order.
    pub fn calls(&self) -> Vec<PerformSignal> {
        self.calls.lock().unwrap().clone()
    }
}

impl Performer for RecordingPerformer {
    fn on_activate_key_map(&self, key_map: KeyMapId) {
        self.calls
            .lock()
            .unwrap()
            .push(PerformSignal::Start { key_map });
    }

    fn on_deactivate_key_map(&self, key_map: KeyMapId) {
        self.calls
            .lock()
            .unwrap()
            .push(PerformSignal::Stop { key_map });
    }
}

pub fn input(name: char) -> InputRef {
    InputRef(name as u64)
}

/// Used by tests that don't care about the sequence timeout.
pub const LONG_TIMEOUT: Duration = Duration::from_secs(10);

pub fn edge_combo(name: char, key_maps: &[KeyMapId]) -> Edge {
    Edge::new(input(name), None, key_maps, Duration::ZERO, EdgeKind::Combo)
}

pub fn edge_combo_device(name: char, device: DeviceHandle, key_maps: &[KeyMapId]) -> Edge {
    Edge::new(
        input(name),
        Some(device),
        key_maps,
        Duration::ZERO,
        EdgeKind::Combo,
    )
}

pub fn edge_combo_long_press(name: char, hold_duration: Duration, key_maps: &[KeyMapId]) -> Edge {
    Edge::new(input(name), None, key_maps, hold_duration, EdgeKind::Combo)
}

pub fn edge_any_timeout(name: char, key_maps: &[KeyMapId], timeout: Duration) -> Edge {
    Edge::with_timeout(input(name), key_maps, timeout)
}

pub fn edge_device_timeout(
    name: char,
    device: DeviceHandle,
    key_maps: &[KeyMapId],
    timeout: Duration,
) -> Edge {
    Edge::new(
        input(name),
        Some(device),
        key_maps,
        Duration::ZERO,
        EdgeKind::Sequence { timeout },
    )
}

pub fn edge_long_press_timeout(
    name: char,
    hold_duration: Duration,
    timeout: Duration,
    key_maps: &[KeyMapId],
) -> Edge {
    Edge::with_long_press_timeout(input(name), hold_duration, timeout, key_maps)
}

/// Key map 0 = Trigger 'A'
pub fn single_key_tree() -> Tree {
    Tree::build(|root| {
        root.edge(edge_any_timeout('A', &[KeyMapId(0)], LONG_TIMEOUT), |n| {
            n.leaf(KeyMapId(0));
        });
    })
}

pub fn signal_key_map_advanced(key_map: KeyMapId) -> SchedulerSignal {
    SchedulerSignal::KeyMapAdvanced { key_map }
}

/// The key map runs until any of the combo's inputs are released.
pub fn signal_schedule_combo(key_map: KeyMapId, inputs: &[InputRef]) -> SchedulerSignal {
    let stop_when: Vec<StopCondition> = inputs.iter().map(|i| stop_when_released(*i)).collect();
    signal_schedule(key_map, Duration::ZERO, &[], &stop_when)
}

pub fn cancel_if_key_map_advanced(key_map: KeyMapId) -> CancelCondition {
    CancelCondition::Advanced { key_map }
}

pub fn cancel_if_key_map_performed(key_map: KeyMapId) -> CancelCondition {
    CancelCondition::Performed { key_map }
}

pub fn signal_schedule(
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

pub fn signal_schedule_on_release(
    key_map: KeyMapId,
    release_input: InputRef,
    cancel_if: &[CancelCondition],
    stop_when: &[StopCondition],
) -> SchedulerSignal {
    SchedulerSignal::ScheduleKeyMap {
        key_map,
        start_at: StartAt::Released {
            input: release_input,
            device: TEST_DEVICE,
        },
        cancel_if: cancel_if.to_vec(),
        stop_when: stop_when.to_vec(),
    }
}

/// `key_map` runs immediately until `input` is released.
pub fn signal_schedule_until_released(key_map: KeyMapId, input: InputRef) -> SchedulerSignal {
    signal_schedule(key_map, Duration::ZERO, &[], &[stop_when_released(input)])
}

pub fn signal_input_released(input: InputRef, device: DeviceHandle) -> SchedulerSignal {
    SchedulerSignal::InputReleased { input, device }
}

pub fn stop_when_released(input: InputRef) -> StopCondition {
    StopCondition::Released {
        input,
        device: TEST_DEVICE,
    }
}

/// Cancel if `input` is released before `delay` has passed since scheduling.
pub fn cancel_if_released_before(input: InputRef, delay: Duration) -> CancelCondition {
    CancelCondition::ReleasedBefore {
        input,
        device: TEST_DEVICE,
        delay,
    }
}

impl Tree {
    pub fn build(f: impl FnOnce(&mut NodeBuilder)) -> Tree {
        let mut tree = Tree::new();
        let root = tree.root();
        f(&mut NodeBuilder {
            tree: &mut tree,
            id: root,
        });
        tree
    }
}

pub struct NodeBuilder<'a> {
    tree: &'a mut Tree,
    id: NodeId,
}

impl NodeBuilder<'_> {
    pub fn edge(&mut self, edge: Edge, f: impl FnOnce(&mut NodeBuilder)) -> &mut Self {
        let id = self.tree.insert_node(self.id, edge);
        f(&mut NodeBuilder {
            tree: self.tree,
            id,
        });
        self
    }

    pub fn leaf(&mut self, km: KeyMapId) -> &mut Self {
        self.tree.insert_leaf(self.id, Leaf::new(km));
        self
    }
}
