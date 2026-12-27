use std::{collections::HashSet, sync::Arc, time::Duration, vec};

use slotmap::Key;
use tokio::time::Instant;

use crate::{
    condition_filter::{ConditionFilter, NoopConditionFilter},
    cursor::Cursor,
    cursor_cleanup::cleanup_cursors,
    device::DeviceHandle,
    input::{Input, InputRef},
    input_gate::InputResult,
    signal::{CancelCondition, SchedulerSignal, StartAt, StopCondition},
    tree::{Edge, EdgeKind, KeyMapId, Node, NodeId, Tree},
};

pub struct Detector {
    tree: Tree,
    sequence_cursors: Vec<Cursor>,
    combo_cursors: Vec<Cursor>,
    condition_filter: Arc<dyn ConditionFilter>,
}

impl Edge {
    fn satisfied_key_maps<'a>(
        &'a self,
        filter: &'a dyn ConditionFilter,
    ) -> impl Iterator<Item = &'a KeyMapId> + 'a {
        self.key_maps().filter(move |km| filter.is_satisfied(**km))
    }

    fn any_key_maps_satisfied<'a>(&'a self, filter: &'a dyn ConditionFilter) -> bool {
        self.key_maps().any(move |km| filter.is_satisfied(*km))
    }
}

impl Detector {
    pub fn empty() -> Self {
        Self::new(Tree::new(), Arc::new(NoopConditionFilter::new()))
    }

    pub fn new(tree: Tree, condition_filter: Arc<dyn ConditionFilter>) -> Self {
        Self {
            tree,
            sequence_cursors: Vec::new(),
            combo_cursors: Vec::new(),
            condition_filter,
        }
    }

    /// The inputs are all the refs for a single physical event, such as the key code and scan
    /// code of a key. An edge is followed if it matches any of them.
    ///
    /// Returns any signals to send to the
    /// key map scheduler.
    pub fn on_input_down(&mut self, inputs: &[InputRef], device: DeviceHandle) -> InputResult {
        // The inputs are always released together so any of them can be used in the conditions
        // that wait for the release.
        let Some(&input_ref) = inputs.first() else {
            return InputResult::default();
        };

        let down_time = Instant::now();

        let mut consumed: bool = false;

        let mut signals: Vec<SchedulerSignal> = Vec::new();

        // Add a cursor pointing to the root so when iterating over the cursors
        // it will also check if any edges can be followed.
        self.sequence_cursors.push(Cursor::new(self.tree.root()));
        self.combo_cursors.push(Cursor::new(self.tree.root()));

        let mut new_sequence_cursors: Vec<Cursor> = Vec::new();
        let mut new_combo_cursors: Vec<Cursor> = Vec::new();

        for cursor in self.sequence_cursors.iter_mut() {
            if cursor.is_pending() {
                continue;
            }

            if let Some(node) = self.tree.get(cursor.node()) {
                let next_nodes: Vec<(&Edge, NodeId)> = node
                    .next_sequence_cursor_targets(inputs, device, cursor.clone())
                    .collect();

                for (edge, next) in next_nodes.iter() {
                    let mut advance: bool = false;

                    for key_map in edge.key_maps() {
                        if !self.condition_filter.is_satisfied(*key_map) {
                            continue;
                        }

                        advance = true;

                        consumed |= edge.consume_for(*key_map);

                        signals.push(SchedulerSignal::KeyMapAdvanced { key_map: *key_map });
                    }

                    if advance {
                        // The cursor must wait for the long press
                        // before advancing to the node after this one.
                        let input = Input::new(edge.input(), device, down_time);
                        let advanced = cursor.advance(*next, input, edge.hold_duration());
                        new_sequence_cursors.push(advanced);
                    }
                }

                // If all nodes are followed then the old cursor should
                // be canceled.
                if next_nodes.len() == node.children_len() {
                    cursor.cancel();
                }
            }
        }

        self.sequence_cursors.extend(new_sequence_cursors);

        let mut advanced_combo_key_maps: HashSet<KeyMapId> = HashSet::new();

        for cursor in self.combo_cursors.iter_mut() {
            if let Some(node) = self.tree.get(cursor.node()) {
                let next_nodes: Vec<(&Edge, NodeId)> =
                    node.next_combo_cursor_targets(inputs, device).collect();

                for (edge, next) in next_nodes.iter() {
                    let mut advance: bool = false;

                    for key_map in edge.key_maps() {
                        if !self.condition_filter.is_satisfied(*key_map) {
                            continue;
                        }

                        advance = true;

                        consumed |= edge.consume_for(*key_map);

                        advanced_combo_key_maps.insert(*key_map);
                        signals.push(SchedulerSignal::KeyMapAdvanced { key_map: *key_map });
                    }

                    if advance {
                        // The cursor must wait for the long press
                        // before advancing to the node after this one.
                        let input = Input::new(edge.input(), device, down_time);
                        let advanced = cursor.advance(*next, input, edge.hold_duration());
                        new_combo_cursors.push(advanced);
                    }
                }
            }
        }

        self.combo_cursors.extend(new_combo_cursors);

        let mut is_combo_cursor_performed_immediate: bool = false;
        let mut pending_combo_key_maps: HashSet<KeyMapId> = HashSet::new();

        for cursor in self.combo_cursors.iter() {
            let Some(node) = self.tree.get(cursor.node()) else {
                continue;
            };

            let longer_triggers = node.children().flat_map(|(edge, _)| edge.key_maps());

            let mut cancel_conditions: Vec<CancelCondition> = longer_triggers
                .map(|key_map| CancelCondition::Advanced { key_map: *key_map })
                .collect();

            let longer_pending_cursors: Vec<&Cursor> = self
                .combo_cursors
                .iter()
                .filter(|c| self.tree.get(c.node()).is_some_and(|n| n.is_end()))
                .filter(|c| c.pending_longer_than(cursor))
                .collect();

            for c in longer_pending_cursors.iter() {
                if let Some(n) = self.tree.get(c.node()) {
                    for leaf in n.leaves() {
                        cancel_conditions.push(CancelCondition::Performed {
                            key_map: leaf.key_map(),
                        });
                    }
                }
            }
            let long_press_delay = cursor.pending_time_remaining().unwrap_or(Duration::ZERO);

            if long_press_delay > Duration::ZERO {
                let released_cancel_conditions =
                    cursor
                        .inputs()
                        .map(|input| CancelCondition::ReleasedBefore {
                            input: input.id(),
                            device: input.device(),
                            delay: long_press_delay,
                        });

                cancel_conditions.extend(released_cancel_conditions);
            }

            let stop_conditions: Vec<StopCondition> = cursor
                .inputs()
                .map(|input| StopCondition::Released {
                    input: input.id(),
                    device: input.device(),
                })
                .collect();

            for leaf in node.leaves() {
                let key_map = leaf.key_map();

                if !self.condition_filter.is_satisfied(key_map) {
                    continue;
                }

                let start_at = if longer_pending_cursors.is_empty() {
                    StartAt::After {
                        delay: long_press_delay,
                    }
                } else {
                    StartAt::Released {
                        input: input_ref,
                        device,
                    }
                };

                is_combo_cursor_performed_immediate = start_at.is_immediate();

                if cursor.is_pending() {
                    pending_combo_key_maps.insert(key_map);
                }

                let signal = SchedulerSignal::ScheduleKeyMap {
                    key_map,
                    start_at,
                    cancel_if: cancel_conditions.clone(),
                    stop_when: stop_conditions.clone(),
                };

                signals.push(signal);
            }
        }

        if !is_combo_cursor_performed_immediate {
            for cursor in self.sequence_cursors.iter() {
                if cursor.is_canceled() {
                    continue;
                }

                let Some(node) = self.tree.get(cursor.node()) else {
                    continue;
                };

                let satisfied_longer_triggers = node
                    .children()
                    .flat_map(|(edge, _)| edge.satisfied_key_maps(self.condition_filter.as_ref()));

                let longer_trigger_timeout: Option<Duration> = node
                    .children()
                    .filter_map(|(edge, _)| match edge.kind() {
                        EdgeKind::Sequence { timeout } => {
                            if edge.any_key_maps_satisfied(self.condition_filter.as_ref()) {
                                Some(timeout)
                            } else {
                                None
                            }
                        }
                        EdgeKind::Combo => None,
                    })
                    .max();

                let mut cancel_conditions: Vec<CancelCondition> = satisfied_longer_triggers
                    .map(|key_map| CancelCondition::Advanced { key_map: *key_map })
                    .collect();

                cancel_conditions.extend(
                    advanced_combo_key_maps
                        .difference(&pending_combo_key_maps)
                        .map(|key_map| CancelCondition::Advanced { key_map: *key_map }),
                );

                cancel_conditions.extend(
                    pending_combo_key_maps
                        .iter()
                        .map(|key_map| CancelCondition::Performed { key_map: *key_map }),
                );

                let longer_pending_cursors: Vec<&Cursor> = self
                    .sequence_cursors
                    .iter()
                    .filter(|c| self.tree.get(c.node()).is_some_and(|n| n.is_end()))
                    .filter(|c| c.pending_longer_than(cursor))
                    .collect();

                for c in longer_pending_cursors.iter() {
                    if let Some(n) = self.tree.get(c.node()) {
                        for leaf in n.leaves() {
                            cancel_conditions.push(CancelCondition::Performed {
                                key_map: leaf.key_map(),
                            });
                        }
                    }
                }

                for leaf in node.leaves() {
                    let key_map = leaf.key_map();

                    if !self.condition_filter.is_satisfied(key_map) {
                        continue;
                    }

                    let long_press_delay = cursor.pending_time_remaining();

                    let delay: Duration = match (long_press_delay, longer_trigger_timeout) {
                        (Some(long_press_delay), Some(timeout)) => {
                            long_press_delay.min(timeout - cursor.time_since_first_down())
                        }
                        (Some(long_press_delay), None) => long_press_delay,
                        (None, Some(timeout)) => timeout - cursor.time_since_first_down(),
                        (None, None) => Duration::ZERO,
                    };

                    let start_at = if longer_pending_cursors.is_empty()
                        && advanced_combo_key_maps.is_empty()
                    {
                        StartAt::After { delay }
                    } else {
                        StartAt::Released {
                            input: input_ref,
                            device,
                        }
                    };

                    let stop_conditions = vec![StopCondition::Released {
                        input: input_ref,
                        device,
                    }];

                    let mut cancel_if: Vec<CancelCondition> = cancel_conditions.clone();

                    if let Some(delay) = long_press_delay.filter(|it| !it.is_zero()) {
                        cancel_if.push(CancelCondition::ReleasedBefore {
                            input: input_ref,
                            device,
                            delay,
                        });
                    }

                    let signal = SchedulerSignal::ScheduleKeyMap {
                        key_map,
                        start_at,
                        cancel_if,
                        stop_when: stop_conditions,
                    };

                    signals.push(signal);
                }
            }
        }

        for cursor in self.sequence_cursors.iter_mut() {
            if self.tree.get(cursor.node()).is_some_and(|n| n.is_end()) {
                cursor.cancel();
            }
        }

        cleanup_cursors(&mut self.sequence_cursors);
        cleanup_cursors(&mut self.combo_cursors);

        signals.sort();
        signals.dedup();

        InputResult {
            consumed,
            scheduler_signals: signals,
        }
    }

    pub fn on_input_up(
        &mut self,
        inputs: &[InputRef],
        device: DeviceHandle,
    ) -> Vec<SchedulerSignal> {
        let mut signals: Vec<SchedulerSignal> = inputs
            .iter()
            .map(|input| SchedulerSignal::InputReleased {
                input: *input,
                device,
            })
            .collect();

        self.combo_cursors.retain(|cursor| {
            let is_released = cursor
                .inputs()
                .any(|input| inputs.contains(&input.id()) && input.device() == device);
            !is_released
        });

        signals.sort();
        signals.dedup();

        signals
    }
}

impl Node {
    pub fn next_sequence_cursor_targets(
        &self,
        inputs: &[InputRef],
        device: DeviceHandle,
        cursor: Cursor,
    ) -> impl Iterator<Item = (&Edge, NodeId)> {
        self.children().filter_map(move |(edge, node)| {
            if let EdgeKind::Sequence { timeout } = edge.kind() {
                // An edge without a device matches any device.
                let input_matches =
                    inputs.contains(&edge.input()) && edge.device().is_none_or(|d| d == device);

                // An edge without a timeout never expires.
                let is_active = cursor.is_active(timeout);

                if cursor.time_since_first_down() + edge.hold_duration() > timeout {
                    None
                } else {
                    (input_matches && is_active).then_some((edge, *node))
                }
            } else {
                None
            }
        })
    }

    pub fn next_combo_cursor_targets(
        &self,
        inputs: &[InputRef],
        device: DeviceHandle,
    ) -> impl Iterator<Item = (&Edge, NodeId)> {
        self.children().filter_map(move |(edge, node)| {
            if let EdgeKind::Combo = edge.kind() {
                // An edge without a device matches any device.
                let input_matches =
                    inputs.contains(&edge.input()) && edge.device().is_none_or(|d| d == device);

                input_matches.then_some((edge, *node))
            } else {
                None
            }
        })
    }
}

#[cfg(test)]
mod tests {
    use std::{
        collections::HashSet,
        sync::{Arc, Mutex},
        time::Duration,
    };

    use pretty_assertions::assert_eq;
    use tokio::time::advance;

    use crate::{
        condition_filter::ConditionFilter,
        detector::Detector,
        input::InputRef,
        input_gate::InputResult,
        signal::SchedulerSignal,
        test_utils::*,
        tree::{Edge, KeyMapId, Tree},
    };

    const TIMEOUT_300: Duration = Duration::from_millis(300);
    const TIMEOUT_500: Duration = Duration::from_millis(500);
    const TIMEOUT_1000: Duration = Duration::from_millis(1000);
    const LONG_PRESS: Duration = Duration::from_millis(400);
    const XLONG_PRESS: Duration = Duration::from_millis(800);

    impl Detector {
        #[track_caller]
        fn assert_down_signals(&mut self, input: InputRef, expected: &[SchedulerSignal]) {
            assert_eq!(
                self.on_input_down(&[input], TEST_DEVICE),
                InputResult::consumed(expected)
            );
        }

        /// The input is not part of any trigger.
        #[track_caller]
        fn assert_down_ignored(&mut self, input: InputRef) {
            assert_eq!(
                self.on_input_down(&[input], TEST_DEVICE),
                InputResult::passthrough(&[])
            );
        }

        #[track_caller]
        fn assert_up_releases(&mut self, input: InputRef) {
            assert_eq!(
                self.on_input_up(&[input], TEST_DEVICE),
                [SchedulerSignal::InputReleased {
                    input,
                    device: TEST_DEVICE,
                }]
            );
        }

        #[track_caller]
        fn assert_up_signals(&mut self, input: InputRef, expected: &[SchedulerSignal]) {
            assert_eq!(self.on_input_up(&[input], TEST_DEVICE), expected);
        }
    }

    /// Only the given key maps have their conditions satisfied.
    /// They can be changed with `set` to simulate conditions changing.
    struct SatisfiedConditionFilter(Mutex<HashSet<KeyMapId>>);

    impl SatisfiedConditionFilter {
        fn set_satisfied(&self, key_maps: &[KeyMapId]) {
            *self.0.lock().unwrap() = key_maps.iter().copied().collect();
        }

        fn set_none_satisfied(&self) {
            self.set_satisfied(&[]);
        }
    }

    impl ConditionFilter for SatisfiedConditionFilter {
        fn is_satisfied(&self, key_map: KeyMapId) -> bool {
            self.0.lock().unwrap().contains(&key_map)
        }
    }

    fn detector_with_satisfied_key_maps(
        tree: Tree,
        satisfied: &[KeyMapId],
    ) -> (Detector, Arc<SatisfiedConditionFilter>) {
        let filter = Arc::new(SatisfiedConditionFilter(Mutex::default()));
        filter.set_satisfied(satisfied);
        (Detector::new(tree, filter.clone()), filter)
    }

    /// Key map 0 = Trigger 'A -> B'
    fn two_key_sequence_tree(second_edge: Edge) -> Tree {
        Tree::build(|root| {
            root.edge(edge_any_timeout('A', &[KeyMapId(0)], LONG_TIMEOUT), |n| {
                n.edge(second_edge, |n| {
                    n.leaf(KeyMapId(0));
                });
            });
        })
    }

    // TODO sort these tests categorized into separate files
    // TODO write a test that a pending key map is cancelled when a longer one advanced.
    // Example key maps: A and A -> B -> C.
    //
    //  A is scheduled when A is pressed without releasing, and then canceled when B pressed down.
    //

    #[tokio::test]
    async fn do_nothing_with_empty_tree() {
        let mut detector = Detector::with_tree(Tree::new());

        detector.assert_down_ignored(input('A'));
    }

    #[tokio::test]
    async fn do_nothing_if_input_not_in_tree() {
        let mut detector = Detector::with_tree(single_key_tree());

        detector.assert_down_ignored(input('B'));
    }

    #[tokio::test]
    async fn detect_single_key_trigger() {
        let mut detector = Detector::with_tree(single_key_tree());

        detector.assert_down_signals(
            input('A'),
            &[
                signal_key_map_advanced(KeyMapId(0)),
                signal_schedule_until_released(KeyMapId(0), input('A')),
            ],
        );
        detector.assert_up_releases(input('A'));
    }

    /// Key map 0 = short press A, key map 1 = long press B. A and B are refs of the same key.
    #[tokio::test(start_paused = true)]
    async fn short_press_waits_for_long_press_of_other_ref_in_same_event() {
        for refs in [[input('A'), input('B')], [input('B'), input('A')]] {
            let tree = Tree::build(|root| {
                root.edge(edge_any_timeout('A', &[KeyMapId(0)], LONG_TIMEOUT), |n| {
                    n.leaf(KeyMapId(0));
                });
                root.edge(
                    edge_long_press_timeout('B', LONG_PRESS, LONG_TIMEOUT, &[KeyMapId(1)]),
                    |n| {
                        n.leaf(KeyMapId(1));
                    },
                );
            });

            let mut detector = Detector::with_tree(tree);

            assert_eq!(
                detector.on_input_down(&refs, TEST_DEVICE),
                InputResult::consumed(&[
                    signal_key_map_advanced(KeyMapId(0)),
                    signal_key_map_advanced(KeyMapId(1)),
                    signal_schedule_on_release(
                        KeyMapId(0),
                        refs[0],
                        &[cancel_if_key_map_performed(KeyMapId(1))],
                        &[stop_when_released(refs[0])],
                    ),
                    signal_schedule(
                        KeyMapId(1),
                        LONG_PRESS,
                        &[cancel_if_released_before(refs[0], LONG_PRESS)],
                        &[stop_when_released(refs[0])],
                    ),
                ])
            );
        }
    }

    #[tokio::test(start_paused = true)]
    async fn detect_long_press_trigger() {
        let tree = Tree::build(|root| {
            root.edge(
                edge_long_press_timeout('A', LONG_PRESS, LONG_TIMEOUT, &[KeyMapId(0)]),
                |n| {
                    n.leaf(KeyMapId(0));
                },
            );
        });

        let mut detector = Detector::with_tree(tree);

        detector.assert_down_signals(
            input('A'),
            &[
                signal_key_map_advanced(KeyMapId(0)),
                signal_schedule(
                    KeyMapId(0),
                    LONG_PRESS,
                    &[cancel_if_released_before(input('A'), LONG_PRESS)],
                    &[stop_when_released(input('A'))],
                ),
            ],
        );

        advance(LONG_PRESS).await;

        detector.assert_up_releases(input('A'));
    }

    #[tokio::test(start_paused = true)]
    async fn timeout_first_key_in_double_long_press() {
        let tree = Tree::build(|root| {
            root.edge(
                edge_long_press_timeout('A', LONG_PRESS, LONG_TIMEOUT, &[KeyMapId(0)]),
                |n| {
                    n.edge(
                        edge_long_press_timeout('B', LONG_PRESS, LONG_TIMEOUT, &[KeyMapId(0)]),
                        |n| {
                            n.leaf(KeyMapId(0));
                        },
                    );
                },
            );
        });

        let mut detector = Detector::with_tree(tree);

        detector.assert_down_signals(input('A'), &[signal_key_map_advanced(KeyMapId(0))]);

        // A is not held down long enough
        advance(Duration::from_millis(50)).await;

        detector.assert_up_releases(input('A'));

        // Pressing B should not do anything because A was not long pressed.
        detector.assert_down_ignored(input('B'));

        advance(LONG_PRESS).await;
        // Do not advance time. Release immediately so it times out.
        detector.assert_up_releases(input('B'));
    }

    #[tokio::test(start_paused = true)]
    async fn double_long_press_sequence_never_fires_if_timeout_too_short() {
        // Key map: A 400ms -> A 400ms -> $ (timeout 500ms)
        // Holding both presses takes at least 800ms, which is longer than the timeout.
        let tree = Tree::build(|root| {
            root.edge(
                edge_long_press_timeout('A', LONG_PRESS, TIMEOUT_500, &[KeyMapId(0)]),
                |n| {
                    n.edge(
                        edge_long_press_timeout('A', LONG_PRESS, TIMEOUT_500, &[KeyMapId(0)]),
                        |n| {
                            n.leaf(KeyMapId(0));
                        },
                    );
                },
            );
        });

        let mut detector = Detector::with_tree(tree);

        detector.assert_down_signals(input('A'), &[signal_key_map_advanced(KeyMapId(0))]);
        advance(LONG_PRESS).await;
        detector.assert_up_releases(input('A'));

        // Still within the timeout, but the second long press would finish
        // after it, so the last edge is not followed and nothing is scheduled.
        // Only the first edge is followed again from the root.
        detector.assert_down_signals(input('A'), &[signal_key_map_advanced(KeyMapId(0))]);

        advance(LONG_PRESS).await;
        detector.assert_up_releases(input('A'));
    }

    #[tokio::test(start_paused = true)]
    async fn timeout_last_key_in_double_long_press_same_key() {
        // Key map: A 400ms -> A 400ms -> $
        let tree = Tree::build(|root| {
            root.edge(
                edge_long_press_timeout('A', LONG_PRESS, TIMEOUT_1000, &[KeyMapId(0)]),
                |n| {
                    n.edge(
                        edge_long_press_timeout('A', LONG_PRESS, TIMEOUT_1000, &[KeyMapId(0)]),
                        |n| {
                            n.leaf(KeyMapId(0));
                        },
                    );
                },
            );
        });

        let mut detector = Detector::with_tree(tree);

        detector.assert_down_signals(input('A'), &[signal_key_map_advanced(KeyMapId(0))]);
        advance(LONG_PRESS).await;
        detector.assert_up_releases(input('A'));

        // Add a small delay between each press.
        advance(Duration::from_millis(100)).await;

        detector.assert_down_signals(
            input('A'),
            &[
                signal_key_map_advanced(KeyMapId(0)),
                signal_schedule(
                    KeyMapId(0),
                    LONG_PRESS,
                    &[cancel_if_released_before(input('A'), LONG_PRESS)],
                    &[stop_when_released(input('A'))],
                ),
            ],
        );

        // Do not advance time. Release immediately so it times out.
        detector.assert_up_releases(input('A'));
    }

    #[tokio::test(start_paused = true)]
    async fn detect_double_long_press_same_key() {
        let tree = Tree::build(|root| {
            root.edge(
                edge_long_press_timeout('A', LONG_PRESS, LONG_TIMEOUT, &[KeyMapId(0)]),
                |n| {
                    n.edge(
                        edge_long_press_timeout('A', LONG_PRESS, LONG_TIMEOUT, &[KeyMapId(0)]),
                        |n| {
                            n.leaf(KeyMapId(0));
                        },
                    );
                },
            );
        });

        let mut detector = Detector::with_tree(tree);

        detector.assert_down_signals(input('A'), &[signal_key_map_advanced(KeyMapId(0))]);
        advance(LONG_PRESS).await;
        detector.assert_up_releases(input('A'));

        detector.assert_down_signals(
            input('A'),
            &[
                signal_key_map_advanced(KeyMapId(0)),
                signal_schedule(
                    KeyMapId(0),
                    LONG_PRESS,
                    &[cancel_if_released_before(input('A'), LONG_PRESS)],
                    &[stop_when_released(input('A'))],
                ),
            ],
        );

        advance(LONG_PRESS).await;
        detector.assert_up_releases(input('A'));
    }

    #[tokio::test(start_paused = true)]
    async fn detect_double_long_press_different_keys() {
        let tree = Tree::build(|root| {
            root.edge(
                edge_long_press_timeout('A', LONG_PRESS, LONG_TIMEOUT, &[KeyMapId(0)]),
                |n| {
                    n.edge(
                        edge_long_press_timeout('B', LONG_PRESS, LONG_TIMEOUT, &[KeyMapId(0)]),
                        |n| {
                            n.leaf(KeyMapId(0));
                        },
                    );
                },
            );
        });

        let mut detector = Detector::with_tree(tree);

        detector.assert_down_signals(input('A'), &[signal_key_map_advanced(KeyMapId(0))]);
        advance(LONG_PRESS).await;
        detector.assert_up_releases(input('A'));

        detector.assert_down_signals(
            input('B'),
            &[
                signal_key_map_advanced(KeyMapId(0)),
                signal_schedule(
                    KeyMapId(0),
                    LONG_PRESS,
                    &[cancel_if_released_before(input('B'), LONG_PRESS)],
                    &[stop_when_released(input('B'))],
                ),
            ],
        );

        advance(LONG_PRESS).await;
        detector.assert_up_releases(input('B'));
    }

    #[tokio::test(start_paused = true)]
    async fn cancel_long_press_trigger() {
        let tree = Tree::build(|root| {
            root.edge(
                edge_long_press_timeout('A', LONG_PRESS, LONG_TIMEOUT, &[KeyMapId(0)]),
                |n| {
                    n.leaf(KeyMapId(0));
                },
            );
        });

        let mut detector = Detector::with_tree(tree);

        detector.assert_down_signals(
            input('A'),
            &[
                signal_key_map_advanced(KeyMapId(0)),
                signal_schedule(
                    KeyMapId(0),
                    LONG_PRESS,
                    &[cancel_if_released_before(input('A'), LONG_PRESS)],
                    &[stop_when_released(input('A'))],
                ),
            ],
        );

        // Do not advance time. Immediately release.

        detector.assert_up_releases(input('A'));
    }

    #[tokio::test(start_paused = true)]
    async fn detect_overlapping_short_and_long_press_triggers() {
        // Key map 0: A -> $
        // Key map 1: A 400 ms -> $

        let tree = Tree::build(|root| {
            root.edge(edge_any_timeout('A', &[KeyMapId(0)], LONG_TIMEOUT), |n| {
                n.leaf(KeyMapId(0));
            });

            root.edge(
                edge_long_press_timeout('A', LONG_PRESS, LONG_TIMEOUT, &[KeyMapId(1)]),
                |n| {
                    n.leaf(KeyMapId(1));
                },
            );
        });

        let mut detector = Detector::with_tree(tree);

        detector.assert_down_signals(
            input('A'),
            &[
                signal_key_map_advanced(KeyMapId(0)),
                signal_key_map_advanced(KeyMapId(1)),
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

        advance(Duration::from_millis(400)).await;

        detector.assert_up_releases(input('A'));
    }

    #[tokio::test(start_paused = true)]
    async fn detect_overlapping_short_and_double_press_triggers() {
        // Key map 0: A -> $
        // Key map 1: A -> A -> $

        let tree = Tree::build(|root| {
            root.edge(
                Edge::with_timeout(input('A'), &[KeyMapId(0), KeyMapId(1)], TIMEOUT_500),
                |n| {
                    n.leaf(KeyMapId(0));

                    n.edge(
                        Edge::with_timeout(input('A'), &[KeyMapId(1)], TIMEOUT_500),
                        |n| {
                            n.leaf(KeyMapId(1));
                        },
                    );
                },
            );
        });

        let mut detector = Detector::with_tree(tree);

        detector.assert_down_signals(
            input('A'),
            &[
                signal_key_map_advanced(KeyMapId(0)),
                signal_key_map_advanced(KeyMapId(1)),
                signal_schedule(
                    KeyMapId(0),
                    TIMEOUT_500,
                    &[cancel_if_key_map_advanced(KeyMapId(1))],
                    &[stop_when_released(input('A'))],
                ),
            ],
        );

        detector.assert_up_releases(input('A'));

        advance(Duration::from_millis(100)).await;

        detector.assert_down_signals(
            input('A'),
            &[
                signal_key_map_advanced(KeyMapId(0)),
                signal_key_map_advanced(KeyMapId(1)),
                // A fresh cursor is mamde for Key map 0.
                signal_schedule(
                    KeyMapId(0),
                    TIMEOUT_500,
                    &[cancel_if_key_map_advanced(KeyMapId(1))],
                    &[stop_when_released(input('A'))],
                ),
                signal_schedule(
                    KeyMapId(1),
                    Duration::ZERO,
                    &[],
                    &[stop_when_released(input('A'))],
                ),
            ],
        );
    }

    #[tokio::test(start_paused = true)]
    async fn multiple_overlapping_single_key_long_press_triggers() {
        // Intentionally not in ascending order
        // Key map 0: A -> $
        // Key map 1: A 800 ms -> $
        // Key map 2: A 400 ms -> $

        let tree = Tree::build(|root| {
            root.edge(edge_any_timeout('A', &[KeyMapId(0)], LONG_TIMEOUT), |n| {
                n.leaf(KeyMapId(0));
            });

            root.edge(
                edge_long_press_timeout('A', XLONG_PRESS, LONG_TIMEOUT, &[KeyMapId(1)]),
                |n| {
                    n.leaf(KeyMapId(1));
                },
            );

            root.edge(
                edge_long_press_timeout('A', LONG_PRESS, LONG_TIMEOUT, &[KeyMapId(2)]),
                |n| {
                    n.leaf(KeyMapId(2));
                },
            );
        });

        let mut detector = Detector::with_tree(tree);

        detector.assert_down_signals(
            input('A'),
            &[
                signal_key_map_advanced(KeyMapId(0)),
                signal_key_map_advanced(KeyMapId(1)),
                signal_key_map_advanced(KeyMapId(2)),
                signal_schedule_on_release(
                    KeyMapId(0),
                    input('A'),
                    &[
                        cancel_if_key_map_performed(KeyMapId(1)),
                        cancel_if_key_map_performed(KeyMapId(2)),
                    ],
                    &[stop_when_released(input('A'))],
                ),
                // Only schedule the key map immediately with the longest hold down duration.
                // The rest will have to be performed on the up.
                signal_schedule(
                    KeyMapId(1),
                    XLONG_PRESS,
                    &[cancel_if_released_before(input('A'), XLONG_PRESS)],
                    &[stop_when_released(input('A'))],
                ),
                signal_schedule_on_release(
                    KeyMapId(2),
                    input('A'),
                    &[
                        cancel_if_key_map_performed(KeyMapId(1)),
                        cancel_if_released_before(input('A'), LONG_PRESS),
                    ],
                    &[stop_when_released(input('A'))],
                ),
            ],
        );

        // Only the 500 ms trigger should be triggered.
        advance(Duration::from_millis(500)).await;

        detector.assert_up_signals(
            input('A'),
            &[signal_input_released(input('A'), TEST_DEVICE)],
        );
    }

    #[tokio::test(start_paused = true)]
    async fn detect_overlapping_short_and_long_and_double_press_triggers() {
        // Intentionally not in ascending order
        // Key map 0: A -> $            Short press
        // Key map 1: A -> A -> $       Double press (timeout 300ms)
        // Key map 2: A 800 ms -> $     Long press (long press 400ms)

        let tree = Tree::build(|root| {
            root.edge(
                Edge::with_timeout(input('A'), &[KeyMapId(0), KeyMapId(1)], TIMEOUT_300),
                |n| {
                    // Short press key map
                    n.leaf(KeyMapId(0));

                    n.edge(
                        Edge::with_timeout(input('A'), &[KeyMapId(1)], TIMEOUT_300),
                        |n| {
                            // Double press key map
                            n.leaf(KeyMapId(1));
                        },
                    );
                },
            );

            root.edge(
                edge_long_press_timeout('A', LONG_PRESS, LONG_TIMEOUT, &[KeyMapId(2)]),
                |n| {
                    n.leaf(KeyMapId(2));
                },
            );
        });

        let mut detector = Detector::with_tree(tree);

        // Only the short and long press key maps are scheduled the first time A is pressed.
        detector.assert_down_signals(
            input('A'),
            &[
                signal_key_map_advanced(KeyMapId(0)),
                signal_key_map_advanced(KeyMapId(1)),
                signal_key_map_advanced(KeyMapId(2)),
                signal_schedule_on_release(
                    KeyMapId(0),
                    input('A'),
                    &[
                        cancel_if_key_map_advanced(KeyMapId(1)),
                        cancel_if_key_map_performed(KeyMapId(2)),
                    ],
                    &[stop_when_released(input('A'))],
                ),
                signal_schedule(
                    KeyMapId(2),
                    LONG_PRESS,
                    &[cancel_if_released_before(input('A'), LONG_PRESS)],
                    &[stop_when_released(input('A'))],
                ),
            ],
        );

        detector.assert_up_signals(
            input('A'),
            &[signal_input_released(input('A'), TEST_DEVICE)],
        );

        // Only the double press trigger should be triggered.
        advance(Duration::from_millis(200)).await;

        // All the key maps are scheduled the second time A is pressed.
        detector.assert_down_signals(
            input('A'),
            &[
                signal_key_map_advanced(KeyMapId(0)),
                signal_key_map_advanced(KeyMapId(1)),
                signal_key_map_advanced(KeyMapId(2)),
                signal_schedule_on_release(
                    KeyMapId(0),
                    input('A'),
                    &[
                        cancel_if_key_map_advanced(KeyMapId(1)),
                        cancel_if_key_map_performed(KeyMapId(2)),
                    ],
                    &[stop_when_released(input('A'))],
                ),
                // Schedule the double press key map on the up to wait for
                // a long press to potentially happen.
                signal_schedule_on_release(
                    KeyMapId(1),
                    input('A'),
                    &[cancel_if_key_map_performed(KeyMapId(2))],
                    &[stop_when_released(input('A'))],
                ),
                signal_schedule(
                    KeyMapId(2),
                    LONG_PRESS,
                    &[cancel_if_released_before(input('A'), LONG_PRESS)],
                    &[stop_when_released(input('A'))],
                ),
            ],
        );

        detector.assert_up_signals(
            input('A'),
            &[signal_input_released(input('A'), TEST_DEVICE)],
        );
    }

    #[tokio::test]
    async fn detect_single_key_trigger_multiple_times() {
        let mut detector = Detector::with_tree(single_key_tree());

        for _ in 0..3 {
            detector.assert_down_signals(
                input('A'),
                &[
                    signal_key_map_advanced(KeyMapId(0)),
                    signal_schedule_until_released(KeyMapId(0), input('A')),
                ],
            );
            detector.assert_up_releases(input('A'));
        }
    }

    #[tokio::test]
    async fn detect_two_key_sequence_trigger_releasing_each_key() {
        let tree = two_key_sequence_tree(edge_any_timeout('B', &[KeyMapId(0)], LONG_TIMEOUT));
        let mut detector = Detector::with_tree(tree);

        detector.assert_down_signals(input('A'), &[signal_key_map_advanced(KeyMapId(0))]);
        detector.assert_up_releases(input('A'));

        detector.assert_down_signals(
            input('B'),
            &[
                signal_key_map_advanced(KeyMapId(0)),
                signal_schedule_until_released(KeyMapId(0), input('B')),
            ],
        );
        detector.assert_up_releases(input('B'));
    }

    #[tokio::test]
    async fn detect_two_key_sequence_trigger() {
        let tree = two_key_sequence_tree(edge_any_timeout('B', &[KeyMapId(0)], LONG_TIMEOUT));
        let mut detector = Detector::with_tree(tree);

        detector.assert_down_signals(input('A'), &[signal_key_map_advanced(KeyMapId(0))]);
        detector.assert_down_signals(
            input('B'),
            &[
                signal_key_map_advanced(KeyMapId(0)),
                signal_schedule_until_released(KeyMapId(0), input('B')),
            ],
        );

        // The key map runs until B is released, so releasing A
        // does not stop it. The scheduler decides that from `until`.
        detector.assert_up_releases(input('A'));
        detector.assert_up_releases(input('B'));
    }

    #[tokio::test(start_paused = true)]
    async fn two_key_sequence_trigger_times_out() {
        let tree =
            two_key_sequence_tree(Edge::with_timeout(input('B'), &[KeyMapId(0)], TIMEOUT_500));
        let mut detector = Detector::with_tree(tree);

        detector.assert_down_signals(input('A'), &[signal_key_map_advanced(KeyMapId(0))]);

        advance(TIMEOUT_500 + Duration::from_millis(100)).await;

        detector.assert_down_ignored(input('B'));
    }

    #[tokio::test]
    async fn two_sequence_triggers_sharing_the_first_key() {
        /*
         * Tree looks like
         *
         *           -> B -> $
         * root -> A -> C -> $
         *
         */
        let tree = Tree::build(|root| {
            root.edge(
                edge_any_timeout('A', &[KeyMapId(0), KeyMapId(1)], LONG_TIMEOUT),
                |n| {
                    n.edge(edge_any_timeout('B', &[KeyMapId(0)], LONG_TIMEOUT), |n| {
                        n.leaf(KeyMapId(0));
                    });
                    n.edge(edge_any_timeout('C', &[KeyMapId(1)], LONG_TIMEOUT), |n| {
                        n.leaf(KeyMapId(1));
                    });
                },
            );
        });

        let mut detector = Detector::with_tree(tree);

        detector.assert_down_signals(
            input('A'),
            &[
                signal_key_map_advanced(KeyMapId(0)),
                signal_key_map_advanced(KeyMapId(1)),
            ],
        );

        detector.assert_down_signals(
            input('B'),
            &[
                signal_key_map_advanced(KeyMapId(0)),
                signal_schedule_until_released(KeyMapId(0), input('B')),
            ],
        );

        detector.assert_down_signals(
            input('C'),
            &[
                signal_key_map_advanced(KeyMapId(1)),
                signal_schedule_until_released(KeyMapId(1), input('C')),
            ],
        );
    }

    #[tokio::test(start_paused = true)]
    async fn delay_key_map_until_longer_overlapping_sequence_trigger_times_out() {
        /*
         * Tree looks like
         *           -> $
         * root -> A -> B -> $
         */

        let tree = Tree::build(|root| {
            root.edge(
                Edge::with_timeout(input('A'), &[KeyMapId(0), KeyMapId(1)], TIMEOUT_500),
                |n| {
                    n.leaf(KeyMapId(0));
                    n.edge(
                        Edge::with_timeout(input('B'), &[KeyMapId(1)], TIMEOUT_500),
                        |n| {
                            n.leaf(KeyMapId(1));
                        },
                    );
                },
            );
        });

        let mut detector = Detector::with_tree(tree);

        // Key map 0 waits for A -> B to time out by cancelling
        // when Key map 1 advanced to B.
        detector.assert_down_signals(
            input('A'),
            &[
                signal_key_map_advanced(KeyMapId(0)),
                signal_key_map_advanced(KeyMapId(1)),
                signal_schedule(
                    KeyMapId(0),
                    TIMEOUT_500,
                    &[cancel_if_key_map_advanced(KeyMapId(1))],
                    &[stop_when_released(input('A'))],
                ),
            ],
        );

        // Trigger Key map 1: A -> B
        detector.assert_down_signals(
            input('B'),
            &[
                signal_key_map_advanced(KeyMapId(1)),
                signal_schedule_until_released(KeyMapId(1), input('B')),
            ],
        );
    }

    #[tokio::test(start_paused = true)]
    async fn delay_sequence_trigger_key_map_correctly() {
        /*
         * Key map 0 = A -> B -> $ (sequence timeout = 1000ms)
         * Key map 1 = A -> B -> C -> $ (sequence timeout = 500ms)
         *
         * Tree looks like
         *                -> $
         * root -> A -> B -> C -> $
         */

        let tree = Tree::build(|root| {
            root.edge(
                Edge::with_timeout(input('A'), &[KeyMapId(0), KeyMapId(1)], TIMEOUT_1000),
                |n| {
                    n.edge(
                        Edge::with_timeout(input('B'), &[KeyMapId(0), KeyMapId(1)], TIMEOUT_1000),
                        |n| {
                            n.leaf(KeyMapId(0));

                            n.edge(
                                Edge::with_timeout(input('C'), &[KeyMapId(1)], TIMEOUT_500),
                                |n| {
                                    n.leaf(KeyMapId(1));
                                },
                            );
                        },
                    );
                },
            );
        });

        let mut detector = Detector::with_tree(tree);

        // Advance both key maps when A is pressed
        detector.assert_down_signals(
            input('A'),
            &[
                signal_key_map_advanced(KeyMapId(0)),
                signal_key_map_advanced(KeyMapId(1)),
            ],
        );

        advance(Duration::from_millis(100)).await;

        detector.assert_down_signals(
            input('B'),
            &[
                signal_key_map_advanced(KeyMapId(0)),
                signal_key_map_advanced(KeyMapId(1)),
                signal_schedule(
                    KeyMapId(0),
                    // There are 400 milliseconds remaining until A -> B -> C times out.
                    Duration::from_millis(400),
                    &[cancel_if_key_map_advanced(KeyMapId(1))],
                    // Only stop when B is released. It is a sequence trigger so A
                    // could already have beenreleased.
                    &[stop_when_released(input('B'))],
                ),
            ],
        );

        advance(Duration::from_millis(300)).await;

        detector.assert_down_signals(
            input('C'),
            &[
                signal_key_map_advanced(KeyMapId(1)),
                signal_schedule_until_released(KeyMapId(1), input('C')),
            ],
        );
    }

    #[tokio::test]
    async fn two_key_combo_trigger() {
        // Key map 0: A + B
        let tree = Tree::build(|root| {
            root.edge(edge_combo('A', &[KeyMapId(0)]), |n| {
                n.edge(edge_combo('B', &[KeyMapId(0)]), |n| {
                    n.leaf(KeyMapId(0));
                });
            });
        });

        let mut detector = Detector::with_tree(tree);

        detector.assert_down_signals(input('A'), &[signal_key_map_advanced(KeyMapId(0))]);
        detector.assert_down_signals(
            input('B'),
            &[
                signal_key_map_advanced(KeyMapId(0)),
                signal_schedule_combo(KeyMapId(0), &[input('A'), input('B')]),
            ],
        );

        detector.assert_up_releases(input('B'));
        detector.assert_up_releases(input('A'));
    }

    #[tokio::test]
    async fn combo_trigger_not_detected_if_first_key_released() {
        // Key map 0: A + B
        let tree = Tree::build(|root| {
            root.edge(edge_combo('A', &[KeyMapId(0)]), |n| {
                n.edge(edge_combo('B', &[KeyMapId(0)]), |n| {
                    n.leaf(KeyMapId(0));
                });
            });
        });

        let mut detector = Detector::with_tree(tree);

        detector.assert_down_signals(input('A'), &[signal_key_map_advanced(KeyMapId(0))]);
        detector.assert_up_releases(input('A'));

        // A is no longer held so B can not complete the combo.
        detector.assert_down_ignored(input('B'));
    }

    #[tokio::test]
    async fn match_in_order_combo_trigger_when_triggered_after_partial_releases() {
        // Key map 0: A + B + C (in order)
        let tree = Tree::build(|root| {
            root.edge(edge_combo('A', &[KeyMapId(0)]), |n| {
                n.edge(edge_combo('B', &[KeyMapId(0)]), |n| {
                    n.edge(edge_combo('C', &[KeyMapId(0)]), |n| {
                        n.leaf(KeyMapId(0));
                    });
                });
            });
        });

        let mut detector = Detector::with_tree(tree);
        let abc = [input('A'), input('B'), input('C')];

        detector.assert_down_signals(input('A'), &[signal_key_map_advanced(KeyMapId(0))]);
        detector.assert_down_signals(input('B'), &[signal_key_map_advanced(KeyMapId(0))]);
        detector.assert_down_signals(
            input('C'),
            &[
                signal_key_map_advanced(KeyMapId(0)),
                signal_schedule_combo(KeyMapId(0), &abc),
            ],
        );

        // A and B are still held so pressing C again completes the combo.
        detector.assert_up_releases(input('C'));
        detector.assert_down_signals(
            input('C'),
            &[
                signal_key_map_advanced(KeyMapId(0)),
                signal_schedule_combo(KeyMapId(0), &abc),
            ],
        );

        // B is pressed after C now, which is the wrong order.
        detector.assert_up_releases(input('B'));
        detector.assert_down_signals(input('B'), &[signal_key_map_advanced(KeyMapId(0))]);

        // A and B are held in order so C completes the combo again.
        detector.assert_up_releases(input('C'));
        detector.assert_down_signals(
            input('C'),
            &[
                signal_key_map_advanced(KeyMapId(0)),
                signal_schedule_combo(KeyMapId(0), &abc),
            ],
        );
    }

    #[tokio::test(start_paused = true)]
    async fn long_press_combo_trigger() {
        // Key map 0: A + B (long press)
        // The last edge has the hold duration.
        let tree = Tree::build(|root| {
            root.edge(edge_combo('A', &[KeyMapId(0)]), |n| {
                n.edge(
                    edge_combo_long_press('B', LONG_PRESS, &[KeyMapId(0)]),
                    |n| {
                        n.leaf(KeyMapId(0));
                    },
                );
            });
        });

        let mut detector = Detector::with_tree(tree);

        detector.assert_down_signals(input('A'), &[signal_key_map_advanced(KeyMapId(0))]);
        detector.assert_down_signals(
            input('B'),
            &[
                signal_key_map_advanced(KeyMapId(0)),
                // Releasing any key before the long press completes cancels it.
                signal_schedule(
                    KeyMapId(0),
                    LONG_PRESS,
                    &[
                        cancel_if_released_before(input('A'), LONG_PRESS),
                        cancel_if_released_before(input('B'), LONG_PRESS),
                    ],
                    &[
                        stop_when_released(input('A')),
                        stop_when_released(input('B')),
                    ],
                ),
            ],
        );

        advance(LONG_PRESS).await;

        detector.assert_up_releases(input('B'));
        detector.assert_up_releases(input('A'));
    }

    #[tokio::test]
    async fn perform_single_key_trigger_on_up_if_overlaps_combo_trigger() {
        // Key map 0: A
        // Key map 1: A + B
        let tree = Tree::build(|root| {
            root.edge(edge_any_timeout('A', &[KeyMapId(0)], LONG_TIMEOUT), |n| {
                n.leaf(KeyMapId(0));
            });

            root.edge(edge_combo('A', &[KeyMapId(1)]), |n| {
                n.edge(edge_combo('B', &[KeyMapId(1)]), |n| {
                    n.leaf(KeyMapId(1));
                });
            });
        });

        let mut detector = Detector::with_tree(tree);

        // The combo can complete at any time while A is held, so key map 0
        // waits for A to be released.
        detector.assert_down_signals(
            input('A'),
            &[
                signal_key_map_advanced(KeyMapId(0)),
                signal_key_map_advanced(KeyMapId(1)),
                signal_schedule_on_release(
                    KeyMapId(0),
                    input('A'),
                    &[cancel_if_key_map_advanced(KeyMapId(1))],
                    &[stop_when_released(input('A'))],
                ),
            ],
        );

        detector.assert_down_signals(
            input('B'),
            &[
                signal_key_map_advanced(KeyMapId(1)),
                signal_schedule_combo(KeyMapId(1), &[input('A'), input('B')]),
            ],
        );
    }

    /// Key map 0: A -> B (sequence)
    /// Key map 1: A + B (combo)
    fn sequence_and_combo_tree(combo_last_edge: Edge) -> Tree {
        Tree::build(|root| {
            root.edge(edge_any_timeout('A', &[KeyMapId(0)], LONG_TIMEOUT), |n| {
                n.edge(edge_any_timeout('B', &[KeyMapId(0)], LONG_TIMEOUT), |n| {
                    n.leaf(KeyMapId(0));
                });
            });

            root.edge(edge_combo('A', &[KeyMapId(1)]), |n| {
                n.edge(combo_last_edge, |n| {
                    n.leaf(KeyMapId(1));
                });
            });
        })
    }

    #[tokio::test]
    async fn combo_trigger_has_priority_over_sequence_trigger_completed_by_same_input() {
        let mut detector =
            Detector::with_tree(sequence_and_combo_tree(edge_combo('B', &[KeyMapId(1)])));

        detector.assert_down_signals(
            input('A'),
            &[
                signal_key_map_advanced(KeyMapId(0)),
                signal_key_map_advanced(KeyMapId(1)),
            ],
        );

        // Both triggers complete on B. Only the combo is scheduled but
        // the sequence still advances.
        detector.assert_down_signals(
            input('B'),
            &[
                signal_key_map_advanced(KeyMapId(0)),
                signal_key_map_advanced(KeyMapId(1)),
                signal_schedule_combo(KeyMapId(1), &[input('A'), input('B')]),
            ],
        );
    }

    #[tokio::test(start_paused = true)]
    async fn sequence_trigger_waits_for_pending_long_press_combo_completed_by_same_input() {
        let mut detector = Detector::with_tree(sequence_and_combo_tree(edge_combo_long_press(
            'B',
            LONG_PRESS,
            &[KeyMapId(1)],
        )));

        detector.assert_down_signals(
            input('A'),
            &[
                signal_key_map_advanced(KeyMapId(0)),
                signal_key_map_advanced(KeyMapId(1)),
            ],
        );

        // The combo is still pending so the sequence only performs
        // if B is released before the long press completes.
        detector.assert_down_signals(
            input('B'),
            &[
                signal_key_map_advanced(KeyMapId(0)),
                signal_key_map_advanced(KeyMapId(1)),
                signal_schedule_on_release(
                    KeyMapId(0),
                    input('B'),
                    &[cancel_if_key_map_performed(KeyMapId(1))],
                    &[stop_when_released(input('B'))],
                ),
                signal_schedule(
                    KeyMapId(1),
                    LONG_PRESS,
                    &[
                        cancel_if_released_before(input('A'), LONG_PRESS),
                        cancel_if_released_before(input('B'), LONG_PRESS),
                    ],
                    &[
                        stop_when_released(input('A')),
                        stop_when_released(input('B')),
                    ],
                ),
            ],
        );
    }

    #[tokio::test(start_paused = true)]
    async fn longer_overlapping_parallel_trigger_has_priority() {
        // Key map 0: A + B long press
        // Key map 1: A + B xlong press
        let tree = Tree::build(|root| {
            root.edge(edge_combo('A', &[KeyMapId(0), KeyMapId(1)]), |n| {
                n.edge(
                    edge_combo_long_press('B', LONG_PRESS, &[KeyMapId(0)]),
                    |n| {
                        n.leaf(KeyMapId(0));
                    },
                );
                n.edge(
                    edge_combo_long_press('B', XLONG_PRESS, &[KeyMapId(1)]),
                    |n| {
                        n.leaf(KeyMapId(1));
                    },
                );
            });
        });

        let mut detector = Detector::with_tree(tree);
        let stop_when = [
            stop_when_released(input('A')),
            stop_when_released(input('B')),
        ];

        detector.assert_down_signals(
            input('A'),
            &[
                signal_key_map_advanced(KeyMapId(0)),
                signal_key_map_advanced(KeyMapId(1)),
            ],
        );

        detector.assert_down_signals(
            input('B'),
            &[
                signal_key_map_advanced(KeyMapId(0)),
                signal_key_map_advanced(KeyMapId(1)),
                // The shorter long press waits for B to be released in case
                // the longer one is performed first.
                signal_schedule_on_release(
                    KeyMapId(0),
                    input('B'),
                    &[
                        cancel_if_key_map_performed(KeyMapId(1)),
                        cancel_if_released_before(input('A'), LONG_PRESS),
                        cancel_if_released_before(input('B'), LONG_PRESS),
                    ],
                    &stop_when,
                ),
                // Only the longest long press is scheduled with a delay.
                signal_schedule(
                    KeyMapId(1),
                    XLONG_PRESS,
                    &[
                        cancel_if_released_before(input('A'), XLONG_PRESS),
                        cancel_if_released_before(input('B'), XLONG_PRESS),
                    ],
                    &stop_when,
                ),
            ],
        );

        // Released between the two long press durations so only key map 0 performs.
        advance(Duration::from_millis(500)).await;

        detector.assert_up_releases(input('B'));
        detector.assert_up_releases(input('A'));
    }

    #[tokio::test(start_paused = true)]
    async fn long_press_timeout_starts_when_all_keys_pressed_down_in_combo_trigger() {
        // Key map 0: A + B (long press)
        let tree = Tree::build(|root| {
            root.edge(edge_combo('A', &[KeyMapId(0)]), |n| {
                n.edge(
                    edge_combo_long_press('B', LONG_PRESS, &[KeyMapId(0)]),
                    |n| {
                        n.leaf(KeyMapId(0));
                    },
                );
            });
        });

        let mut detector = Detector::with_tree(tree);

        // Nothing is scheduled while only A is held, however long it is held.
        detector.assert_down_signals(input('A'), &[signal_key_map_advanced(KeyMapId(0))]);
        advance(LONG_PRESS * 2).await;

        // The full long press duration starts from when B, the last key, is pressed.
        detector.assert_down_signals(
            input('B'),
            &[
                signal_key_map_advanced(KeyMapId(0)),
                signal_schedule(
                    KeyMapId(0),
                    LONG_PRESS,
                    &[
                        cancel_if_released_before(input('A'), LONG_PRESS),
                        cancel_if_released_before(input('B'), LONG_PRESS),
                    ],
                    &[
                        stop_when_released(input('A')),
                        stop_when_released(input('B')),
                    ],
                ),
            ],
        );
    }

    /// Key map 0: A (passthrough)
    /// Key map 1: A
    fn passthrough_and_consuming_tree() -> Tree {
        Tree::build(|root| {
            root.edge(
                Edge::with_timeout(input('A'), &[KeyMapId(0), KeyMapId(1)], LONG_TIMEOUT)
                    .with_passthrough(KeyMapId(0)),
                |n| {
                    n.leaf(KeyMapId(0));
                    n.leaf(KeyMapId(1));
                },
            );
        })
    }

    #[tokio::test]
    async fn do_not_consume_event_if_passthrough_trigger_input() {
        let tree = Tree::build(|root| {
            root.edge(
                edge_any_timeout('A', &[KeyMapId(0)], LONG_TIMEOUT).with_passthrough(KeyMapId(0)),
                |n| {
                    n.leaf(KeyMapId(0));
                },
            );
        });

        let mut detector = Detector::with_tree(tree);

        assert_eq!(
            detector.on_input_down(&[input('A')], TEST_DEVICE),
            InputResult::passthrough(&[
                signal_key_map_advanced(KeyMapId(0)),
                signal_schedule_until_released(KeyMapId(0), input('A')),
            ])
        );
    }

    #[tokio::test]
    async fn consuming_events_wins_when_one_key_map_has_passthrough() {
        let mut detector = Detector::with_tree(passthrough_and_consuming_tree());

        detector.assert_down_signals(
            input('A'),
            &[
                signal_key_map_advanced(KeyMapId(0)),
                signal_key_map_advanced(KeyMapId(1)),
                signal_schedule_until_released(KeyMapId(0), input('A')),
                signal_schedule_until_released(KeyMapId(1), input('A')),
            ],
        );
    }

    #[tokio::test]
    async fn ignore_passthrough_key_map_if_conditions_not_satisfied() {
        // Key map 0 would pass the event through but its conditions are not
        // satisfied, so only the consuming key map 1 counts.
        let (mut detector, _) =
            detector_with_satisfied_key_maps(passthrough_and_consuming_tree(), &[KeyMapId(1)]);

        detector.assert_down_signals(
            input('A'),
            &[
                signal_key_map_advanced(KeyMapId(1)),
                signal_schedule_until_released(KeyMapId(1), input('A')),
            ],
        );
    }

    #[tokio::test]
    async fn ignore_key_map_if_conditions_not_satisfied() {
        // Key map 0: A -> B (not satisfied)
        // Key map 1: B
        let tree = Tree::build(|root| {
            root.edge(edge_any_timeout('A', &[KeyMapId(0)], LONG_TIMEOUT), |n| {
                n.edge(edge_any_timeout('B', &[KeyMapId(0)], LONG_TIMEOUT), |n| {
                    n.leaf(KeyMapId(0));
                });
            });
            root.edge(edge_any_timeout('B', &[KeyMapId(1)], LONG_TIMEOUT), |n| {
                n.leaf(KeyMapId(1));
            });
        });

        let (mut detector, _) = detector_with_satisfied_key_maps(tree, &[KeyMapId(1)]);

        detector.assert_down_ignored(input('A'));

        // Assert no cursor moved past the root.
        let root = detector.tree.root();

        assert!(detector.sequence_cursors.iter().all(|c| c.node() == root));
        assert!(detector.combo_cursors.iter().all(|c| c.node() == root));

        // Only key map 1 completes on B.
        detector.assert_down_signals(
            input('B'),
            &[
                signal_key_map_advanced(KeyMapId(1)),
                signal_schedule_until_released(KeyMapId(1), input('B')),
            ],
        );
    }

    #[tokio::test]
    async fn do_not_advance_in_progress_trigger_if_conditions_switch_to_unsatisfied() {
        let tree = two_key_sequence_tree(edge_any_timeout('B', &[KeyMapId(0)], LONG_TIMEOUT));
        let (mut detector, filter) = detector_with_satisfied_key_maps(tree, &[KeyMapId(0)]);

        detector.assert_down_signals(input('A'), &[signal_key_map_advanced(KeyMapId(0))]);

        filter.set_none_satisfied();

        detector.assert_down_ignored(input('B'));
    }

    /// #739 Conditions are checked on every press because the actions
    /// of a key map may change them.
    #[tokio::test]
    async fn check_conditions_again_on_every_press() {
        let (mut detector, filter) = detector_with_satisfied_key_maps(single_key_tree(), &[]);

        detector.assert_down_ignored(input('A'));
        detector.assert_up_releases(input('A'));

        filter.set_satisfied(&[KeyMapId(0)]);

        detector.assert_down_signals(
            input('A'),
            &[
                signal_key_map_advanced(KeyMapId(0)),
                signal_schedule_until_released(KeyMapId(0), input('A')),
            ],
        );
        detector.assert_up_releases(input('A'));

        filter.set_none_satisfied();
        detector.assert_down_ignored(input('A'));
    }

    #[tokio::test]
    async fn do_not_wait_for_long_press_if_its_conditions_not_satisfied() {
        // Key map 0: A
        // Key map 1: A 400 ms (not satisfied)
        let tree = Tree::build(|root| {
            root.edge(edge_any_timeout('A', &[KeyMapId(0)], LONG_TIMEOUT), |n| {
                n.leaf(KeyMapId(0));
            });
            root.edge(
                edge_long_press_timeout('A', LONG_PRESS, LONG_TIMEOUT, &[KeyMapId(1)]),
                |n| {
                    n.leaf(KeyMapId(1));
                },
            );
        });

        let (mut detector, _) = detector_with_satisfied_key_maps(tree, &[KeyMapId(0)]);

        // Key map 0 is not delayed until A is released.
        detector.assert_down_signals(
            input('A'),
            &[
                signal_key_map_advanced(KeyMapId(0)),
                signal_schedule_until_released(KeyMapId(0), input('A')),
            ],
        );
    }

    /// #1271
    #[tokio::test(start_paused = true)]
    async fn do_not_wait_for_double_press_if_its_conditions_not_satisfied() {
        // Key map 0: A
        // Key map 1: A -> A (not satisfied)
        let tree = Tree::build(|root| {
            root.edge(
                Edge::with_timeout(input('A'), &[KeyMapId(0), KeyMapId(1)], TIMEOUT_500),
                |n| {
                    n.leaf(KeyMapId(0));
                    n.edge(
                        Edge::with_timeout(input('A'), &[KeyMapId(1)], TIMEOUT_500),
                        |n| {
                            n.leaf(KeyMapId(1));
                        },
                    );
                },
            );
        });

        let (mut detector, _) = detector_with_satisfied_key_maps(tree, &[KeyMapId(0)]);

        // Key map 0 does not wait for the double press timeout, every time.
        for _ in 0..2 {
            detector.assert_down_signals(
                input('A'),
                &[
                    signal_key_map_advanced(KeyMapId(0)),
                    signal_schedule_until_released(KeyMapId(0), input('A')),
                ],
            );
            detector.assert_up_releases(input('A'));
            advance(Duration::from_millis(100)).await;
        }
    }

    #[tokio::test(start_paused = true)]
    async fn do_not_wait_for_sequence_timeout_if_its_conditions_not_satisfied() {
        // Key map 0: A
        // Key map 1: A -> B (not satisfied)
        let tree = Tree::build(|root| {
            root.edge(
                Edge::with_timeout(input('A'), &[KeyMapId(0), KeyMapId(1)], TIMEOUT_500),
                |n| {
                    n.leaf(KeyMapId(0));
                    n.edge(
                        Edge::with_timeout(input('B'), &[KeyMapId(1)], TIMEOUT_500),
                        |n| {
                            n.leaf(KeyMapId(1));
                        },
                    );
                },
            );
        });

        let (mut detector, _) = detector_with_satisfied_key_maps(tree, &[KeyMapId(0)]);

        // Key map 1 is not advanced, so key map 0 neither waits for the
        // timeout nor is cancelled by key map 1 advancing.
        detector.assert_down_signals(
            input('A'),
            &[
                signal_key_map_advanced(KeyMapId(0)),
                signal_schedule_until_released(KeyMapId(0), input('A')),
            ],
        );

        advance(Duration::from_millis(100)).await;

        // Still within the timeout but B does not advance key map 1.
        detector.assert_down_ignored(input('B'));
    }

    #[tokio::test]
    async fn do_not_wait_for_combo_if_its_conditions_not_satisfied() {
        // Key map 0: A
        // Key map 1: A + B (not satisfied)
        let tree = Tree::build(|root| {
            root.edge(edge_any_timeout('A', &[KeyMapId(0)], LONG_TIMEOUT), |n| {
                n.leaf(KeyMapId(0));
            });
            root.edge(edge_combo('A', &[KeyMapId(1)]), |n| {
                n.edge(edge_combo('B', &[KeyMapId(1)]), |n| {
                    n.leaf(KeyMapId(1));
                });
            });
        });

        let (mut detector, _) = detector_with_satisfied_key_maps(tree, &[KeyMapId(0)]);

        detector.assert_down_signals(
            input('A'),
            &[
                signal_key_map_advanced(KeyMapId(0)),
                signal_schedule_until_released(KeyMapId(0), input('A')),
            ],
        );
        detector.assert_down_ignored(input('B'));
    }
}
