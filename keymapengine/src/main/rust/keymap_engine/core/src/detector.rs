use core::error;
use std::{collections::HashSet, time::Duration, vec};

use crate::{
    cursor::{self, Cursor},
    cursor_cleanup::cleanup_cursors,
    device::DeviceHandle,
    input::{Input, InputRef},
    signal::{CancelCondition, SchedulerSignal, StartAt, StopCondition},
    tree::{Edge, Node, NodeId, Tree},
};

pub struct Detector {
    tree: Tree,
    cursors: Vec<Cursor>,
}

impl Detector {
    pub fn empty() -> Self {
        Self::new(Tree::new())
    }

    pub fn new(tree: Tree) -> Self {
        Self {
            tree,
            cursors: Vec::new(),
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

    /// Returns any signals to send to the
    /// key map scheduler.
    pub fn on_input_down(
        &mut self,
        input_ref: InputRef,
        device: DeviceHandle,
    ) -> Vec<SchedulerSignal> {
        let input = Input::now(input_ref, device);

        let mut signals: Vec<SchedulerSignal> = Vec::new();

        // Add a cursor pointing to the root so when iterating over the cursors
        // it will also check if any edges can be followed.
        self.cursors.push(Cursor::new(self.tree.root()));

        let mut new_cursors: Vec<Cursor> = Vec::new();

        for cursor in self.cursors.iter_mut() {
            if cursor.is_pending() {
                continue;
            }

            if let Some(node) = self.tree.get(cursor.node()) {
                let next_nodes: Vec<(&Edge, NodeId)> =
                    node.next_cursor_targets(input, cursor.clone()).collect();

                for (edge, next) in next_nodes.iter() {
                    // The cursor must wait for the long press
                    // before advancing to the node after this one.
                    let advanced = cursor.advance(*next, input, edge.hold_duration());
                    new_cursors.push(advanced);

                    for key_map in edge.key_maps() {
                        signals.push(SchedulerSignal::KeyMapAdvanced { key_map: *key_map });
                    }
                }

                // If all nodes are followed then the old cursor should
                // be canceled.
                if next_nodes.len() == node.children_len() {
                    cursor.cancel();
                }
            }
        }

        self.cursors.extend(new_cursors);

        for cursor in self.cursors.iter() {
            if cursor.is_canceled() {
                continue;
            }

            if let Some(node) = self.tree.get(cursor.node()) {
                let longer_triggers = node.children().flat_map(|(edge, _)| edge.key_maps());

                let longer_trigger_timeout: Option<Duration> =
                    node.children().filter_map(|(edge, _)| edge.timeout()).max();

                let mut cancel_conditions: Vec<CancelCondition> = longer_triggers
                    .map(|key_map| CancelCondition::Advanced { key_map: *key_map })
                    .collect();

                let longer_pending_cursors: Vec<&Cursor> = self
                    .cursors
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

                    let long_press_delay = cursor.pending_time_remaining();

                    let delay: Duration = match (long_press_delay, longer_trigger_timeout) {
                        (Some(long_press_delay), Some(timeout)) => {
                            long_press_delay.min(timeout - cursor.time_since_first_down())
                        }
                        (Some(long_press_delay), None) => long_press_delay,
                        (None, Some(timeout)) => timeout - cursor.time_since_first_down(),
                        (None, None) => Duration::ZERO,
                    };

                    let start_at = if longer_pending_cursors.is_empty() {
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

                    if long_press_delay.is_some_and(|it| !it.is_zero()) {
                        cancel_if.push(CancelCondition::Released {
                            input: input_ref,
                            device,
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

        for cursor in self.cursors.iter_mut() {
            if self.tree.get(cursor.node()).is_some_and(|n| n.is_end()) {
                cursor.cancel();
            }
        }

        cleanup_cursors(&mut self.cursors);

        signals.sort();
        signals.dedup();

        signals
    }

    pub fn on_input_up(
        &mut self,
        input_ref: InputRef,
        device: DeviceHandle,
    ) -> Vec<SchedulerSignal> {
        let mut signals: Vec<SchedulerSignal> = vec![SchedulerSignal::InputReleased {
            input: input_ref,
            device,
        }];

        signals.sort();
        signals.dedup();

        signals
    }
}

impl Node {
    pub fn next_cursor_targets(
        &self,
        input: Input,
        cursor: Cursor,
    ) -> impl Iterator<Item = (&Edge, NodeId)> {
        self.children().filter_map(move |(edge, node)| {
            // An edge without a device matches any device.
            let input_matches =
                edge.input() == input.id() && edge.device().is_none_or(|d| d == input.device());

            // An edge without a timeout never expires.
            let is_active = cursor.is_active(edge.timeout().unwrap_or(Duration::MAX));

            (input_matches && is_active).then_some((edge, *node))
        })
    }
}

#[cfg(test)]
mod tests {
    use std::{time::Duration, vec};

    use pretty_assertions::assert_eq;
    use tokio::time::advance;

    use crate::{
        detector::Detector,
        device::DeviceHandle,
        input::{Input, InputRef},
        signal::{CancelCondition, SchedulerSignal, StartAt, StopCondition},
        test_utils::{edge_any, edge_long_press, edge_long_press_timeout, input, single_key_tree},
        tree::{Edge, KeyMapId, Tree},
    };

    const TEST_DEVICE: DeviceHandle = DeviceHandle(0);
    const TIMEOUT_300: Duration = Duration::from_millis(300);
    const TIMEOUT_500: Duration = Duration::from_millis(500);
    const TIMEOUT_1000: Duration = Duration::from_millis(1000);
    const LONG_PRESS: Duration = Duration::from_millis(400);
    const XLONG_PRESS: Duration = Duration::from_millis(800);

    fn signal_key_map_advanced(key_map: KeyMapId) -> SchedulerSignal {
        SchedulerSignal::KeyMapAdvanced { key_map }
    }

    fn cancel_if_key_map_advanced(key_map: KeyMapId) -> CancelCondition {
        CancelCondition::Advanced { key_map }
    }

    fn cancel_if_key_map_performed(key_map: KeyMapId) -> CancelCondition {
        CancelCondition::Performed { key_map }
    }

    fn signal_schedule(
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

    fn signal_schedule_on_release(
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
    fn signal_schedule_until_released(key_map: KeyMapId, input: InputRef) -> SchedulerSignal {
        signal_schedule(key_map, Duration::ZERO, &[], &[stop_when_released(input)])
    }

    fn signal_input_released(input: InputRef, device: DeviceHandle) -> SchedulerSignal {
        SchedulerSignal::InputReleased { input, device }
    }

    fn stop_when_released(input: InputRef) -> StopCondition {
        StopCondition::Released {
            input,
            device: TEST_DEVICE,
        }
    }

    fn cancel_when_released(input: InputRef) -> CancelCondition {
        CancelCondition::Released {
            input,
            device: TEST_DEVICE,
        }
    }

    impl Detector {
        #[track_caller]
        fn assert_down_signals(&mut self, input: InputRef, expected: &[SchedulerSignal]) {
            assert_eq!(self.on_input_down(input, TEST_DEVICE), expected);
        }

        /// The input is not part of any trigger.
        #[track_caller]
        fn assert_down_ignored(&mut self, input: InputRef) {
            self.assert_down_signals(input, &[]);
        }

        #[track_caller]
        fn assert_up_releases(&mut self, input: InputRef) {
            assert_eq!(
                self.on_input_up(input, TEST_DEVICE),
                [SchedulerSignal::InputReleased {
                    input,
                    device: TEST_DEVICE,
                }]
            );
        }

        #[track_caller]
        fn assert_up_signals(&mut self, input: InputRef, expected: &[SchedulerSignal]) {
            assert_eq!(self.on_input_up(input, TEST_DEVICE), expected);
        }
    }

    /// Key map 0 = Trigger 'A -> B'
    fn two_key_sequence_tree(second_edge: Edge) -> Tree {
        Tree::build(|root| {
            root.edge(edge_any('A', &[KeyMapId(0)]), |n| {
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
        let mut detector = Detector::new(Tree::new());

        detector.assert_down_ignored(input('A'));
    }

    #[tokio::test]
    async fn do_nothing_if_input_not_in_tree() {
        let mut detector = Detector::new(single_key_tree());

        detector.assert_down_ignored(input('B'));
    }

    #[tokio::test]
    async fn detect_single_key_trigger() {
        let mut detector = Detector::new(single_key_tree());

        detector.assert_down_signals(
            input('A'),
            &[
                signal_key_map_advanced(KeyMapId(0)),
                signal_schedule_until_released(KeyMapId(0), input('A')),
            ],
        );
        detector.assert_up_releases(input('A'));
    }

    #[tokio::test(start_paused = true)]
    async fn detect_long_press_trigger() {
        let tree = Tree::build(|root| {
            root.edge(edge_long_press('A', LONG_PRESS, &[KeyMapId(0)]), |n| {
                n.leaf(KeyMapId(0));
            });
        });

        let mut detector = Detector::new(tree);

        detector.assert_down_signals(
            input('A'),
            &[
                signal_key_map_advanced(KeyMapId(0)),
                signal_schedule(
                    KeyMapId(0),
                    LONG_PRESS,
                    &[cancel_when_released(input('A'))],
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
            root.edge(edge_long_press('A', LONG_PRESS, &[KeyMapId(0)]), |n| {
                n.edge(edge_long_press('B', LONG_PRESS, &[KeyMapId(0)]), |n| {
                    n.leaf(KeyMapId(0));
                });
            });
        });

        let mut detector = Detector::new(tree);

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
        // TODO same as below, but make the timeout be 500ms. There should be no schedule signal.

        todo!()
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

        let mut detector = Detector::new(tree);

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
                    &[cancel_when_released(input('A'))],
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
            root.edge(edge_long_press('A', LONG_PRESS, &[KeyMapId(0)]), |n| {
                n.edge(edge_long_press('A', LONG_PRESS, &[KeyMapId(0)]), |n| {
                    n.leaf(KeyMapId(0));
                });
            });
        });

        let mut detector = Detector::new(tree);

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
                    &[cancel_when_released(input('A'))],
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
            root.edge(edge_long_press('A', LONG_PRESS, &[KeyMapId(0)]), |n| {
                n.edge(edge_long_press('B', LONG_PRESS, &[KeyMapId(0)]), |n| {
                    n.leaf(KeyMapId(0));
                });
            });
        });

        let mut detector = Detector::new(tree);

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
                    &[cancel_when_released(input('B'))],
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
            root.edge(edge_long_press('A', LONG_PRESS, &[KeyMapId(0)]), |n| {
                n.leaf(KeyMapId(0));
            });
        });

        let mut detector = Detector::new(tree);

        detector.assert_down_signals(
            input('A'),
            &[
                signal_key_map_advanced(KeyMapId(0)),
                signal_schedule(
                    KeyMapId(0),
                    LONG_PRESS,
                    &[cancel_when_released(input('A'))],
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
            root.edge(edge_any('A', &[KeyMapId(0)]), |n| {
                n.leaf(KeyMapId(0));
            });

            root.edge(edge_long_press('A', LONG_PRESS, &[KeyMapId(1)]), |n| {
                n.leaf(KeyMapId(1));
            });
        });

        let mut detector = Detector::new(tree);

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
                    &[cancel_when_released(input('A'))],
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

        let mut detector = Detector::new(tree);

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
            root.edge(edge_any('A', &[KeyMapId(0)]), |n| {
                n.leaf(KeyMapId(0));
            });

            root.edge(edge_long_press('A', XLONG_PRESS, &[KeyMapId(1)]), |n| {
                n.leaf(KeyMapId(1));
            });

            root.edge(edge_long_press('A', LONG_PRESS, &[KeyMapId(2)]), |n| {
                n.leaf(KeyMapId(2));
            });
        });

        let mut detector = Detector::new(tree);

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
                    &[cancel_when_released(input('A'))],
                    &[stop_when_released(input('A'))],
                ),
                signal_schedule_on_release(
                    KeyMapId(2),
                    input('A'),
                    &[
                        cancel_if_key_map_performed(KeyMapId(1)),
                        cancel_when_released(input('A')),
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

            root.edge(edge_long_press('A', LONG_PRESS, &[KeyMapId(2)]), |n| {
                n.leaf(KeyMapId(2));
            });
        });

        let mut detector = Detector::new(tree);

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
                    &[cancel_when_released(input('A'))],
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
                    &[cancel_when_released(input('A'))],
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
        let mut detector = Detector::new(single_key_tree());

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
        let tree = two_key_sequence_tree(edge_any('B', &[KeyMapId(0)]));
        let mut detector = Detector::new(tree);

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
        let tree = two_key_sequence_tree(edge_any('B', &[KeyMapId(0)]));
        let mut detector = Detector::new(tree);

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
        let mut detector = Detector::new(tree);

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
            root.edge(edge_any('A', &[KeyMapId(0), KeyMapId(1)]), |n| {
                n.edge(edge_any('B', &[KeyMapId(0)]), |n| {
                    n.leaf(KeyMapId(0));
                });
                n.edge(edge_any('C', &[KeyMapId(1)]), |n| {
                    n.leaf(KeyMapId(1));
                });
            });
        });

        let mut detector = Detector::new(tree);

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

        let mut detector = Detector::new(tree);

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

        let mut detector = Detector::new(tree);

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
}
