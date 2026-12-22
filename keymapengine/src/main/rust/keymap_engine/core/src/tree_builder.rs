use itertools::Itertools;

use crate::{
    tree::{Edge, EdgeKind, Leaf, NodeId, Tree},
    trigger::{Trigger, TriggerInput, TriggerMode},
};

pub struct TreeBuilder {}

impl TreeBuilder {
    pub fn from_key_maps(triggers: &[Trigger]) -> Tree {
        // One key map is allowed to span multiple triggers because
        // any-order combo triggers are allowed. The scheduler must not
        // perform a key map while it is already running.

        let mut tree = Tree::new();

        let triggers: Vec<Trigger> = Self::expand_triggers(triggers);

        for trigger in triggers {
            let mut current_node: NodeId = tree.root();

            for (i, trigger_input) in trigger.inputs.iter().enumerate() {
                let kind = match trigger.mode {
                    TriggerMode::Combo { .. } => EdgeKind::Combo,
                    TriggerMode::Sequence { timeout } => EdgeKind::Sequence { timeout },
                };

                let mut new_edge = Edge::new(
                    trigger_input.input,
                    trigger_input.device,
                    &[trigger.key_map],
                    trigger_input.hold_duration,
                    kind,
                );

                if trigger_input.passthrough {
                    new_edge = new_edge.with_passthrough(trigger.key_map);
                }

                let mut inserted = false;

                for (edge, node) in tree.get_mut(current_node).unwrap().children_mut() {
                    if edge.overlaps(&new_edge) {
                        edge.insert_key_map(trigger.key_map, !trigger_input.passthrough);

                        if let EdgeKind::Sequence { timeout } = kind {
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

    fn expand_triggers(triggers: &[Trigger]) -> Vec<Trigger> {
        let mut expanded_triggers: Vec<Trigger> = Vec::with_capacity(triggers.len());

        let in_order_inputs: Vec<Vec<TriggerInput>> = triggers
            .iter()
            .filter(|trigger| matches!(trigger.mode, TriggerMode::Combo { any_order: false }))
            .map(|trigger| trigger.inputs.clone())
            .collect();

        for trigger in triggers {
            if trigger.mode.is_any_order() {
                trigger
                    .inputs
                    .iter()
                    .copied()
                    .permutations(trigger.inputs.len())
                    .filter(|permutation| !in_order_inputs.contains(permutation))
                    .for_each(|permutation| {
                        expanded_triggers.push(trigger.clone_with_inputs(&permutation))
                    });
            } else {
                expanded_triggers.push(trigger.clone());
            }
        }

        expanded_triggers
    }
}

impl Edge {
    fn overlaps(&self, other: &Edge) -> bool {
        let kind_matches: bool = matches!(
            (self.kind(), other.kind()),
            (EdgeKind::Sequence { .. }, EdgeKind::Sequence { .. })
                | (EdgeKind::Combo, EdgeKind::Combo)
        );

        self.input() == other.input()
            && self.device() == other.device()
            && self.hold_duration() == other.hold_duration()
            // Sequence and combo edges are never shared.
            && kind_matches
    }
}

#[cfg(test)]
mod tests {
    use std::time::Duration;

    use itertools::Itertools;
    use pretty_assertions::assert_eq;

    use crate::{
        device::DeviceHandle,
        input::InputRef,
        test_utils::{
            TEST_DEVICE, edge_any_timeout, edge_combo, edge_combo_device, edge_combo_long_press,
            edge_device_timeout, edge_long_press_timeout, input,
        },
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
            // Child order is insertion order, which tests shouldn't depend on.
            // ponytail: O(n²) per node, fine for test-sized trees.
            && x.children().all(|(ea, ca)| {
                y.children()
                    .any(|(eb, cb)| ea == eb && subtree_eq(a, *ca, b, *cb))
            })
    }

    /// Builds the tree from every order of `triggers`, so tests catch
    /// results that depend on the order key maps are loaded in.
    fn assert_tree_all_orders(triggers: &[Trigger], expected: &Tree) {
        for order in triggers.iter().cloned().permutations(triggers.len()) {
            let key_maps: Vec<KeyMapId> = order.iter().map(|t| t.key_map).collect();

            assert_eq!(
                &TreeBuilder::from_key_maps(&order),
                expected,
                "trigger order: {key_maps:?}"
            );
        }
    }

    fn sequence_trigger(key_map: KeyMapId, inputs: &[TriggerInput], timeout: Duration) -> Trigger {
        Trigger {
            key_map,
            inputs: Vec::from(inputs),
            mode: TriggerMode::Sequence { timeout },
        }
    }

    fn combo_trigger(key_map: KeyMapId, inputs: &[TriggerInput]) -> Trigger {
        Trigger {
            key_map,
            inputs: Vec::from(inputs),
            mode: TriggerMode::Combo { any_order: false },
        }
    }

    fn any_order_combo_trigger(key_map: KeyMapId, inputs: &[TriggerInput]) -> Trigger {
        Trigger {
            key_map,
            inputs: Vec::from(inputs),
            mode: TriggerMode::Combo { any_order: true },
        }
    }

    fn passthrough_short_press(input: InputRef) -> TriggerInput {
        TriggerInput {
            passthrough: true,
            ..TriggerInput::short_with_any_device(input)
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

        assert_tree_all_orders(triggers, &expected);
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

        assert_tree_all_orders(triggers, &expected);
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

        assert_tree_all_orders(triggers, &expected);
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

        assert_tree_all_orders(triggers, &expected);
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

        assert_tree_all_orders(triggers, &expected);
    }

    #[test]
    fn any_order_combo_trigger_expands_into_multiple_branches() {
        let trigger = any_order_combo_trigger(
            KeyMapId(0),
            &[
                TriggerInput::short_with_any_device(input('A')),
                TriggerInput::short_with_any_device(input('B')),
                TriggerInput::short_with_any_device(input('C')),
            ],
        );

        // Every permutation of A, B, C becomes its own path. Combo edges have no timeout.
        let km = &[KeyMapId(0)];
        let expected = Tree::build(|root| {
            root.edge(edge_combo('A', km), |n| {
                n.edge(edge_combo('B', km), |n| {
                    n.edge(edge_combo('C', km), |n| {
                        n.leaf(KeyMapId(0));
                    });
                });
                n.edge(edge_combo('C', km), |n| {
                    n.edge(edge_combo('B', km), |n| {
                        n.leaf(KeyMapId(0));
                    });
                });
            });

            root.edge(edge_combo('B', km), |n| {
                n.edge(edge_combo('A', km), |n| {
                    n.edge(edge_combo('C', km), |n| {
                        n.leaf(KeyMapId(0));
                    });
                });
                n.edge(edge_combo('C', km), |n| {
                    n.edge(edge_combo('A', km), |n| {
                        n.leaf(KeyMapId(0));
                    });
                });
            });

            root.edge(edge_combo('C', km), |n| {
                n.edge(edge_combo('A', km), |n| {
                    n.edge(edge_combo('B', km), |n| {
                        n.leaf(KeyMapId(0));
                    });
                });
                n.edge(edge_combo('B', km), |n| {
                    n.edge(edge_combo('A', km), |n| {
                        n.leaf(KeyMapId(0));
                    });
                });
            });
        });

        assert_eq!(TreeBuilder::from_key_maps(&[trigger]), expected);
    }

    #[test]
    fn in_order_trigger_overrides_permutation_of_any_order_trigger() {
        // Key map 0: B + A + C (in order)
        // Key map 1: A + B + C (any order)
        // Key map 2: C + B + A (in order)

        let triggers = &[
            combo_trigger(
                KeyMapId(0),
                &[
                    TriggerInput::short_with_any_device(input('B')),
                    TriggerInput::short_with_any_device(input('A')),
                    TriggerInput::short_with_any_device(input('C')),
                ],
            ),
            any_order_combo_trigger(
                KeyMapId(1),
                &[
                    TriggerInput::short_with_any_device(input('A')),
                    TriggerInput::short_with_any_device(input('B')),
                    TriggerInput::short_with_any_device(input('C')),
                ],
            ),
            combo_trigger(
                KeyMapId(2),
                &[
                    TriggerInput::short_with_any_device(input('C')),
                    TriggerInput::short_with_any_device(input('B')),
                    TriggerInput::short_with_any_device(input('A')),
                ],
            ),
        ];

        let expected = Tree::build(|root| {
            root.edge(edge_combo('A', &[KeyMapId(1)]), |n| {
                n.edge(edge_combo('B', &[KeyMapId(1)]), |n| {
                    n.edge(edge_combo('C', &[KeyMapId(1)]), |n| {
                        n.leaf(KeyMapId(1));
                    });
                });
                n.edge(edge_combo('C', &[KeyMapId(1)]), |n| {
                    n.edge(edge_combo('B', &[KeyMapId(1)]), |n| {
                        n.leaf(KeyMapId(1));
                    });
                });
            });

            root.edge(edge_combo('B', &[KeyMapId(0), KeyMapId(1)]), |n| {
                n.edge(edge_combo('A', &[KeyMapId(0)]), |n| {
                    n.edge(edge_combo('C', &[KeyMapId(0)]), |n| {
                        n.leaf(KeyMapId(0)); // HERE. This should be key map 0 not 1.
                    });
                });
                n.edge(edge_combo('C', &[KeyMapId(1)]), |n| {
                    n.edge(edge_combo('A', &[KeyMapId(1)]), |n| {
                        n.leaf(KeyMapId(1));
                    });
                });
            });

            root.edge(edge_combo('C', &[KeyMapId(1), KeyMapId(2)]), |n| {
                n.edge(edge_combo('A', &[KeyMapId(1)]), |n| {
                    n.edge(edge_combo('B', &[KeyMapId(1)]), |n| {
                        n.leaf(KeyMapId(1));
                    });
                });
                n.edge(edge_combo('B', &[KeyMapId(2)]), |n| {
                    n.edge(edge_combo('A', &[KeyMapId(2)]), |n| {
                        n.leaf(KeyMapId(2)); // HERE. This should be key map 2 not 1.
                    });
                });
            });
        });

        assert_tree_all_orders(triggers, &expected);
    }

    #[test]
    fn in_order_trigger_does_not_override_permutation_of_long_press_any_order_trigger() {
        // Key map 0: B + A + C (in order)
        // Key map 1: A + B + C (any order, all long press)

        let triggers = &[
            combo_trigger(
                KeyMapId(0),
                &[
                    TriggerInput::short_with_any_device(input('B')),
                    TriggerInput::short_with_any_device(input('A')),
                    TriggerInput::short_with_any_device(input('C')),
                ],
            ),
            any_order_combo_trigger(
                KeyMapId(1),
                &[
                    TriggerInput::long_with_any_device(input('A'), DELAY_500),
                    TriggerInput::long_with_any_device(input('B'), DELAY_500),
                    TriggerInput::long_with_any_device(input('C'), DELAY_500),
                ],
            ),
        ];

        let expected = Tree::build(|root| {
            root.edge(edge_combo('B', &[KeyMapId(0)]), |n| {
                n.edge(edge_combo('A', &[KeyMapId(0)]), |n| {
                    n.edge(edge_combo('C', &[KeyMapId(0)]), |n| {
                        n.leaf(KeyMapId(0));
                    });
                });
            });

            root.edge(edge_combo_long_press('A', DELAY_500, &[KeyMapId(1)]), |n| {
                n.edge(edge_combo_long_press('B', DELAY_500, &[KeyMapId(1)]), |n| {
                    n.edge(edge_combo_long_press('C', DELAY_500, &[KeyMapId(1)]), |n| {
                        n.leaf(KeyMapId(1));
                    });
                });
                n.edge(edge_combo_long_press('C', DELAY_500, &[KeyMapId(1)]), |n| {
                    n.edge(edge_combo_long_press('B', DELAY_500, &[KeyMapId(1)]), |n| {
                        n.leaf(KeyMapId(1));
                    });
                });
            });

            root.edge(edge_combo_long_press('B', DELAY_500, &[KeyMapId(1)]), |n| {
                n.edge(edge_combo_long_press('A', DELAY_500, &[KeyMapId(1)]), |n| {
                    n.edge(edge_combo_long_press('C', DELAY_500, &[KeyMapId(1)]), |n| {
                        n.leaf(KeyMapId(1));
                    });
                });
                n.edge(edge_combo_long_press('C', DELAY_500, &[KeyMapId(1)]), |n| {
                    n.edge(edge_combo_long_press('A', DELAY_500, &[KeyMapId(1)]), |n| {
                        n.leaf(KeyMapId(1));
                    });
                });
            });

            root.edge(edge_combo_long_press('C', DELAY_500, &[KeyMapId(1)]), |n| {
                n.edge(edge_combo_long_press('A', DELAY_500, &[KeyMapId(1)]), |n| {
                    n.edge(edge_combo_long_press('B', DELAY_500, &[KeyMapId(1)]), |n| {
                        n.leaf(KeyMapId(1));
                    });
                });
                n.edge(edge_combo_long_press('B', DELAY_500, &[KeyMapId(1)]), |n| {
                    n.edge(edge_combo_long_press('A', DELAY_500, &[KeyMapId(1)]), |n| {
                        n.leaf(KeyMapId(1));
                    });
                });
            });
        });

        assert_tree_all_orders(triggers, &expected);
    }

    #[test]
    fn in_order_trigger_does_not_override_permutation_of_device_specific_any_order_trigger() {
        // Key map 0: B + A + C (in order)
        // Key map 1: A (TEST_DEVICE) + B + C (any order)

        let triggers = &[
            combo_trigger(
                KeyMapId(0),
                &[
                    TriggerInput::short_with_any_device(input('B')),
                    TriggerInput::short_with_any_device(input('A')),
                    TriggerInput::short_with_any_device(input('C')),
                ],
            ),
            any_order_combo_trigger(
                KeyMapId(1),
                &[
                    TriggerInput::short_with_device(input('A'), TEST_DEVICE),
                    TriggerInput::short_with_any_device(input('B')),
                    TriggerInput::short_with_any_device(input('C')),
                ],
            ),
        ];

        let expected = Tree::build(|root| {
            root.edge(edge_combo_device('A', TEST_DEVICE, &[KeyMapId(1)]), |n| {
                n.edge(edge_combo('B', &[KeyMapId(1)]), |n| {
                    n.edge(edge_combo('C', &[KeyMapId(1)]), |n| {
                        n.leaf(KeyMapId(1));
                    });
                });
                n.edge(edge_combo('C', &[KeyMapId(1)]), |n| {
                    n.edge(edge_combo('B', &[KeyMapId(1)]), |n| {
                        n.leaf(KeyMapId(1));
                    });
                });
            });

            root.edge(edge_combo('B', &[KeyMapId(0), KeyMapId(1)]), |n| {
                n.edge(edge_combo('A', &[KeyMapId(0)]), |n| {
                    n.edge(edge_combo('C', &[KeyMapId(0)]), |n| {
                        n.leaf(KeyMapId(0));
                    });
                });

                n.edge(edge_combo_device('A', TEST_DEVICE, &[KeyMapId(1)]), |n| {
                    n.edge(edge_combo('C', &[KeyMapId(1)]), |n| {
                        n.leaf(KeyMapId(1));
                    });
                });
                n.edge(edge_combo('C', &[KeyMapId(1)]), |n| {
                    n.edge(edge_combo_device('A', TEST_DEVICE, &[KeyMapId(1)]), |n| {
                        n.leaf(KeyMapId(1));
                    });
                });
            });

            root.edge(edge_combo('C', &[KeyMapId(1)]), |n| {
                n.edge(edge_combo_device('A', TEST_DEVICE, &[KeyMapId(1)]), |n| {
                    n.edge(edge_combo('B', &[KeyMapId(1)]), |n| {
                        n.leaf(KeyMapId(1));
                    });
                });
                n.edge(edge_combo('B', &[KeyMapId(1)]), |n| {
                    n.edge(edge_combo_device('A', TEST_DEVICE, &[KeyMapId(1)]), |n| {
                        n.leaf(KeyMapId(1));
                    });
                });
            });
        });

        assert_tree_all_orders(triggers, &expected);
    }

    #[test]
    fn matching_sequence_and_combo_triggers_have_different_branches() {
        // Key map 0: A + B
        // Key map 1: A -> B
        //
        let triggers = &[
            combo_trigger(
                KeyMapId(0),
                &[
                    TriggerInput::short_with_any_device(input('A')),
                    TriggerInput::short_with_any_device(input('B')),
                ],
            ),
            sequence_trigger(
                KeyMapId(1),
                &[
                    TriggerInput::short_with_any_device(input('A')),
                    TriggerInput::short_with_any_device(input('B')),
                ],
                TIMEOUT_1_SECS,
            ),
        ];

        let expected = Tree::build(|root| {
            root.edge(edge_combo('A', &[KeyMapId(0)]), |n| {
                n.edge(edge_combo('B', &[KeyMapId(0)]), |n| {
                    n.leaf(KeyMapId(0));
                });
            });

            root.edge(edge_any_timeout('A', &[KeyMapId(1)], TIMEOUT_1_SECS), |n| {
                n.edge(edge_any_timeout('B', &[KeyMapId(1)], TIMEOUT_1_SECS), |n| {
                    n.leaf(KeyMapId(1));
                });
            });
        });

        assert_tree_all_orders(triggers, &expected);
    }

    #[test]
    fn passthrough_single_key_trigger() {
        let trigger = sequence_trigger(
            KeyMapId(0),
            &[passthrough_short_press(input('A'))],
            TIMEOUT_1_SECS,
        );

        let expected = Tree::build(|root| {
            root.edge(
                edge_any_timeout('A', &[KeyMapId(0)], TIMEOUT_1_SECS).with_passthrough(KeyMapId(0)),
                |n| {
                    n.leaf(KeyMapId(0));
                },
            );
        });

        assert_eq!(TreeBuilder::from_key_maps(&[trigger]), expected);
    }

    #[test]
    fn shared_edge_only_passes_through_for_passthrough_key_map() {
        // Key map 0: A (passthrough)
        // Key map 1: A
        let triggers = &[
            sequence_trigger(
                KeyMapId(0),
                &[passthrough_short_press(input('A'))],
                TIMEOUT_1_SECS,
            ),
            sequence_trigger(
                KeyMapId(1),
                &[TriggerInput::short_with_any_device(input('A'))],
                TIMEOUT_1_SECS,
            ),
        ];

        let expected = Tree::build(|root| {
            root.edge(
                edge_any_timeout('A', &[KeyMapId(0), KeyMapId(1)], TIMEOUT_1_SECS)
                    .with_passthrough(KeyMapId(0)),
                |n| {
                    n.leaf(KeyMapId(0));
                    n.leaf(KeyMapId(1));
                },
            );
        });

        assert_tree_all_orders(triggers, &expected);
    }

    #[test]
    fn shared_edge_passes_through_when_both_key_maps_are_passthrough() {
        // Key map 0: A (passthrough) -> B
        // Key map 1: A (passthrough)
        let triggers = &[
            sequence_trigger(
                KeyMapId(0),
                &[
                    passthrough_short_press(input('A')),
                    TriggerInput::short_with_any_device(input('B')),
                ],
                TIMEOUT_1_SECS,
            ),
            sequence_trigger(
                KeyMapId(1),
                &[passthrough_short_press(input('A'))],
                TIMEOUT_1_SECS,
            ),
        ];

        let expected = Tree::build(|root| {
            root.edge(
                edge_any_timeout('A', &[KeyMapId(0), KeyMapId(1)], TIMEOUT_1_SECS)
                    .with_passthrough(KeyMapId(0))
                    .with_passthrough(KeyMapId(1)),
                |n| {
                    n.leaf(KeyMapId(1));

                    n.edge(edge_any_timeout('B', &[KeyMapId(0)], TIMEOUT_1_SECS), |n| {
                        n.leaf(KeyMapId(0));
                    });
                },
            );
        });

        assert_tree_all_orders(triggers, &expected);
    }

    #[test]
    fn passthrough_only_applies_to_its_own_input_in_combo_trigger() {
        // Key map 0: A (passthrough) + B
        let trigger = combo_trigger(
            KeyMapId(0),
            &[
                passthrough_short_press(input('A')),
                TriggerInput::short_with_any_device(input('B')),
            ],
        );

        let expected = Tree::build(|root| {
            root.edge(
                edge_combo('A', &[KeyMapId(0)]).with_passthrough(KeyMapId(0)),
                |n| {
                    n.edge(edge_combo('B', &[KeyMapId(0)]), |n| {
                        n.leaf(KeyMapId(0));
                    });
                },
            );
        });

        assert_eq!(TreeBuilder::from_key_maps(&[trigger]), expected);
    }

    #[test]
    fn passthrough_is_kept_in_every_permutation_of_any_order_combo_trigger() {
        // Key map 0: A (passthrough) + B in any order
        let trigger = any_order_combo_trigger(
            KeyMapId(0),
            &[
                passthrough_short_press(input('A')),
                TriggerInput::short_with_any_device(input('B')),
            ],
        );

        let km = &[KeyMapId(0)];
        let expected = Tree::build(|root| {
            root.edge(edge_combo('A', km).with_passthrough(KeyMapId(0)), |n| {
                n.edge(edge_combo('B', km), |n| {
                    n.leaf(KeyMapId(0));
                });
            });

            root.edge(edge_combo('B', km), |n| {
                n.edge(edge_combo('A', km).with_passthrough(KeyMapId(0)), |n| {
                    n.leaf(KeyMapId(0));
                });
            });
        });

        assert_eq!(TreeBuilder::from_key_maps(&[trigger]), expected);
    }
}
