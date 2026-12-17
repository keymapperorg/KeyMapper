use std::time::Duration;

use tokio::time;

use crate::{
    tree::{Edge, Leaf, Node, NodeId, Tree},
    trigger::{Trigger, TriggerInput, TriggerMode},
};

pub struct TreeBuilder {}

impl TreeBuilder {
    pub fn from_key_maps(triggers: &[Trigger]) -> Tree {
        // One key map is allowed to span multiple triggers because
        // any-order combo triggers are allowed. The scheduler must not
        // perform a key map while it is already running.

        let mut tree = Tree::new();

        for trigger in triggers {
            let mut current_node: NodeId = tree.root();

            for (i, trigger_input) in trigger.inputs.iter().enumerate() {
                let timeout: Option<Duration> = match trigger.mode {
                    TriggerMode::Combo => None,
                    TriggerMode::Sequence { timeout } => Some(timeout),
                };

                let new_edge = Edge::new(
                    trigger_input.input,
                    trigger_input.device,
                    &[trigger.key_map],
                    trigger_input.hold_duration,
                    timeout,
                );

                let mut inserted = false;

                for (edge, node) in tree.get_mut(current_node).unwrap().children_mut() {
                    if edge.overlaps(&new_edge) {
                        edge.insert_key_map(trigger.key_map);

                        if let Some(timeout) = timeout {
                            edge.set_timeout_if_max(timeout);
                        }

                        current_node = *node;
                        inserted = true;
                        break;
                    }
                }

                if !inserted {
                    current_node = tree.insert_node(current_node, new_edge);
                }

                if i == trigger.inputs.len() - 1 {
                    tree.get_mut(current_node)
                        .unwrap()
                        .insert_leaf(Leaf::new(trigger.key_map));
                }
            }
        }

        tree
    }
}

impl Edge {
    fn overlaps(&self, other: &Edge) -> bool {
        self.input() == other.input()
            && self.device() == other.device()
            && self.hold_duration() == other.hold_duration()
    }
}

#[cfg(test)]
mod tests {
    use std::time::Duration;

    use pretty_assertions::assert_eq;

    use crate::{
        device::DeviceHandle,
        test_utils::{edge_any_timeout, edge_device_timeout, edge_long_press_timeout, input},
        tree::{KeyMapId, NodeId, Tree},
        tree_builder::TreeBuilder,
        trigger::{Trigger, TriggerInput, TriggerMode},
    };

    /// Structural equality for asserting in tests. NodeId values are ignored.
    impl PartialEq for Tree {
        fn eq(&self, other: &Self) -> bool {
            subtree_eq(self, self.root(), other, other.root())
        }
    }

    fn subtree_eq(a: &Tree, a_id: NodeId, b: &Tree, b_id: NodeId) -> bool {
        let (x, y) = (a.get(a_id).unwrap(), b.get(b_id).unwrap());

        x.leaves().eq(y.leaves())
            && x.children_len() == y.children_len()
            && x.children()
                .zip(y.children())
                .all(|((ea, ca), (eb, cb))| ea == eb && subtree_eq(a, *ca, b, *cb))
    }

    fn sequence_trigger(key_map: KeyMapId, inputs: &[TriggerInput], timeout: Duration) -> Trigger {
        Trigger {
            key_map,
            inputs: Vec::from(inputs),
            mode: TriggerMode::Sequence { timeout },
        }
    }

    const DEVICE_A: DeviceHandle = DeviceHandle(0);
    const DEVICE_B: DeviceHandle = DeviceHandle(1);
    const DEVICE_C: DeviceHandle = DeviceHandle(2);
    const DELAY_500: Duration = Duration::from_millis(500);
    const TIMEOUT_1_SECS: Duration = Duration::from_secs(1);
    const TIMEOUT_2_SECS: Duration = Duration::from_secs(2);

    #[test]
    fn empty_tree() {
        assert_eq!(TreeBuilder::from_key_maps(&[]), Tree::new());
    }

    #[test]
    fn short_press_single_key_trigger() {
        let trigger = sequence_trigger(
            KeyMapId(0),
            &[TriggerInput::short_with_any_device(input('A'))],
            TIMEOUT_1_SECS,
        );

        let expected = Tree::build(|root| {
            root.edge(edge_any_timeout('A', &[KeyMapId(0)], TIMEOUT_1_SECS), |n| {
                n.leaf(KeyMapId(0));
            });
        });

        assert_eq!(TreeBuilder::from_key_maps(&[trigger]), expected);
    }

    #[test]
    fn short_press_single_key_trigger_specific_device() {
        let trigger = sequence_trigger(
            KeyMapId(0),
            &[TriggerInput::short_with_device(input('A'), DEVICE_A)],
            TIMEOUT_1_SECS,
        );

        let expected = Tree::build(|root| {
            root.edge(
                edge_device_timeout('A', DEVICE_A, &[KeyMapId(0)], TIMEOUT_1_SECS),
                |n| {
                    n.leaf(KeyMapId(0));
                },
            );
        });

        assert_eq!(TreeBuilder::from_key_maps(&[trigger]), expected);
    }

    #[test]
    fn long_press_single_key_trigger() {
        let trigger = sequence_trigger(
            KeyMapId(0),
            &[TriggerInput::long_with_any_device(input('A'), DELAY_500)],
            TIMEOUT_1_SECS,
        );

        let expected = Tree::build(|root| {
            root.edge(
                edge_long_press_timeout('A', DELAY_500, TIMEOUT_1_SECS, &[KeyMapId(0)]),
                |n| {
                    n.leaf(KeyMapId(0));
                },
            );
        });

        assert_eq!(TreeBuilder::from_key_maps(&[trigger]), expected);
    }

    #[test]
    fn double_short_press_key_trigger() {
        let trigger = sequence_trigger(
            KeyMapId(0),
            &[
                TriggerInput::short_with_any_device(input('A')),
                TriggerInput::short_with_any_device(input('A')),
            ],
            TIMEOUT_1_SECS,
        );

        let expected = Tree::build(|root| {
            root.edge(edge_any_timeout('A', &[KeyMapId(0)], TIMEOUT_1_SECS), |n| {
                n.edge(edge_any_timeout('A', &[KeyMapId(0)], TIMEOUT_1_SECS), |n| {
                    n.leaf(KeyMapId(0));
                });
            });
        });

        assert_eq!(TreeBuilder::from_key_maps(&[trigger]), expected);
    }

    #[test]
    fn double_long_press_key_trigger() {
        let trigger = sequence_trigger(
            KeyMapId(0),
            &[
                TriggerInput::long_with_any_device(input('A'), DELAY_500),
                TriggerInput::long_with_any_device(input('A'), DELAY_500),
            ],
            TIMEOUT_1_SECS,
        );

        let expected = Tree::build(|root| {
            root.edge(
                edge_long_press_timeout('A', DELAY_500, TIMEOUT_1_SECS, &[KeyMapId(0)]),
                |n| {
                    n.edge(
                        edge_long_press_timeout('A', DELAY_500, TIMEOUT_1_SECS, &[KeyMapId(0)]),
                        |n| {
                            n.leaf(KeyMapId(0));
                        },
                    );
                },
            );
        });

        assert_eq!(TreeBuilder::from_key_maps(&[trigger]), expected);
    }

    #[test]
    fn triple_short_press_key_trigger() {
        let trigger = sequence_trigger(
            KeyMapId(0),
            &[
                TriggerInput::short_with_any_device(input('A')),
                TriggerInput::short_with_any_device(input('A')),
                TriggerInput::short_with_any_device(input('A')),
            ],
            TIMEOUT_1_SECS,
        );

        let expected = Tree::build(|root| {
            root.edge(edge_any_timeout('A', &[KeyMapId(0)], TIMEOUT_1_SECS), |n| {
                n.edge(edge_any_timeout('A', &[KeyMapId(0)], TIMEOUT_1_SECS), |n| {
                    n.edge(edge_any_timeout('A', &[KeyMapId(0)], TIMEOUT_1_SECS), |n| {
                        n.leaf(KeyMapId(0));
                    });
                });
            });
        });

        assert_eq!(TreeBuilder::from_key_maps(&[trigger]), expected);
    }

    #[test]
    fn overlapping_single_long_double_press_triggers() {
        let triggers = &[
            sequence_trigger(
                KeyMapId(0),
                &[TriggerInput::short_with_any_device(input('A'))],
                TIMEOUT_1_SECS,
            ),
            sequence_trigger(
                KeyMapId(1),
                &[TriggerInput::long_with_any_device(input('A'), DELAY_500)],
                TIMEOUT_1_SECS,
            ),
            sequence_trigger(
                KeyMapId(2),
                &[
                    TriggerInput::short_with_any_device(input('A')),
                    TriggerInput::short_with_any_device(input('A')),
                ],
                TIMEOUT_1_SECS,
            ),
        ];

        // Short press and double press share the first edge. Long press
        // has a different hold duration so it gets its own branch.
        let expected = Tree::build(|root| {
            root.edge(
                edge_any_timeout('A', &[KeyMapId(0), KeyMapId(2)], TIMEOUT_1_SECS),
                |n| {
                    n.leaf(KeyMapId(0));

                    n.edge(edge_any_timeout('A', &[KeyMapId(2)], TIMEOUT_1_SECS), |n| {
                        n.leaf(KeyMapId(2));
                    });
                },
            );

            root.edge(
                edge_long_press_timeout('A', DELAY_500, TIMEOUT_1_SECS, &[KeyMapId(1)]),
                |n| {
                    n.leaf(KeyMapId(1));
                },
            );
        });

        assert_eq!(TreeBuilder::from_key_maps(triggers), expected);
    }

    #[test]
    fn use_longest_timeout_for_overlapping_sequence_triggers() {
        let triggers = &[
            sequence_trigger(
                KeyMapId(0),
                &[
                    TriggerInput::short_with_any_device(input('A')),
                    TriggerInput::short_with_any_device(input('B')),
                ],
                TIMEOUT_1_SECS,
            ),
            sequence_trigger(
                KeyMapId(1),
                &[
                    TriggerInput::short_with_any_device(input('A')),
                    TriggerInput::short_with_any_device(input('C')),
                ],
                TIMEOUT_2_SECS,
            ),
        ];

        let expected = Tree::build(|root| {
            root.edge(
                edge_any_timeout('A', &[KeyMapId(0), KeyMapId(1)], TIMEOUT_2_SECS),
                |n| {
                    n.edge(edge_any_timeout('B', &[KeyMapId(0)], TIMEOUT_1_SECS), |n| {
                        n.leaf(KeyMapId(0));
                    });

                    n.edge(edge_any_timeout('C', &[KeyMapId(1)], TIMEOUT_2_SECS), |n| {
                        n.leaf(KeyMapId(1));
                    });
                },
            );
        });

        assert_eq!(TreeBuilder::from_key_maps(triggers), expected);
    }

    #[test]
    fn merge_duplicate_one_key_triggers_into_same_branch() {
        let triggers = &[
            sequence_trigger(
                KeyMapId(0),
                &[TriggerInput::short_with_any_device(input('A'))],
                TIMEOUT_1_SECS,
            ),
            sequence_trigger(
                KeyMapId(1),
                &[TriggerInput::short_with_any_device(input('A'))],
                TIMEOUT_1_SECS,
            ),
            sequence_trigger(
                KeyMapId(2),
                &[TriggerInput::short_with_any_device(input('A'))],
                TIMEOUT_1_SECS,
            ),
        ];

        let expected = Tree::build(|root| {
            root.edge(
                edge_any_timeout(
                    'A',
                    &[KeyMapId(0), KeyMapId(1), KeyMapId(2)],
                    TIMEOUT_1_SECS,
                ),
                |n| {
                    n.leaf(KeyMapId(0));
                    n.leaf(KeyMapId(1));
                    n.leaf(KeyMapId(2));
                },
            );
        });

        assert_eq!(TreeBuilder::from_key_maps(triggers), expected);
    }

    #[test]
    fn separate_duplicate_one_key_triggers_with_different_devices() {
        let triggers = &[
            sequence_trigger(
                KeyMapId(0),
                &[TriggerInput::short_with_device(input('A'), DEVICE_A)],
                TIMEOUT_1_SECS,
            ),
            sequence_trigger(
                KeyMapId(1),
                &[TriggerInput::short_with_device(input('A'), DEVICE_B)],
                TIMEOUT_1_SECS,
            ),
            sequence_trigger(
                KeyMapId(2),
                &[TriggerInput::short_with_any_device(input('A'))],
                TIMEOUT_1_SECS,
            ),
        ];

        let expected = Tree::build(|root| {
            root.edge(
                edge_device_timeout('A', DEVICE_A, &[KeyMapId(0)], TIMEOUT_1_SECS),
                |n| {
                    n.leaf(KeyMapId(0));
                },
            );

            root.edge(
                edge_device_timeout('A', DEVICE_B, &[KeyMapId(1)], TIMEOUT_1_SECS),
                |n| {
                    n.leaf(KeyMapId(1));
                },
            );

            root.edge(edge_any_timeout('A', &[KeyMapId(2)], TIMEOUT_1_SECS), |n| {
                n.leaf(KeyMapId(2));
            });
        });

        assert_eq!(TreeBuilder::from_key_maps(triggers), expected);
    }

    #[test]
    fn merge_duplicate_two_key_triggers_into_same_branch() {
        let triggers = &[
            sequence_trigger(
                KeyMapId(0),
                &[
                    TriggerInput::short_with_any_device(input('A')),
                    TriggerInput::short_with_any_device(input('B')),
                ],
                TIMEOUT_1_SECS,
            ),
            sequence_trigger(
                KeyMapId(1),
                &[
                    TriggerInput::short_with_any_device(input('A')),
                    TriggerInput::short_with_any_device(input('B')),
                ],
                TIMEOUT_1_SECS,
            ),
            sequence_trigger(
                KeyMapId(2),
                &[
                    TriggerInput::short_with_any_device(input('A')),
                    TriggerInput::short_with_any_device(input('B')),
                ],
                TIMEOUT_1_SECS,
            ),
        ];

        let expected = Tree::build(|root| {
            root.edge(
                edge_any_timeout(
                    'A',
                    &[KeyMapId(0), KeyMapId(1), KeyMapId(2)],
                    TIMEOUT_1_SECS,
                ),
                |n| {
                    n.edge(
                        edge_any_timeout(
                            'B',
                            &[KeyMapId(0), KeyMapId(1), KeyMapId(2)],
                            TIMEOUT_1_SECS,
                        ),
                        |n| {
                            n.leaf(KeyMapId(0));
                            n.leaf(KeyMapId(1));
                            n.leaf(KeyMapId(2));
                        },
                    );
                },
            );
        });

        assert_eq!(TreeBuilder::from_key_maps(triggers), expected);
    }
}
