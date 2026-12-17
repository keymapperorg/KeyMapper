use crate::{
    tree::{KeyMapId, Node, NodeId, Tree},
    trigger::Trigger,
};

pub struct TreeBuilder {}

impl TreeBuilder {
    pub fn from_key_maps(triggers: &[Trigger]) -> Tree {
        // One key map is allowed to span multiple triggers because
        // any-order combo triggers are allowed. The scheduler must not
        // perform a key map while it is already running.

        let mut tree = Tree::new();

        for trigger in triggers {
            let current_node: &Node = tree.root_node();

            for input in trigger.inputs.iter() {
                current_node.insert_child(edge, node);
            }
        }

        tree
    }
}

#[cfg(test)]
mod tests {
    use std::time::Duration;

    use pretty_assertions::assert_eq;

    use crate::{
        device::DeviceHandle,
        test_utils::{edge_any, edge_device, edge_long_press, input},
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

    fn sequence_trigger(key_map: KeyMapId, inputs: &[TriggerInput]) -> Trigger {
        Trigger {
            key_map,
            inputs: Vec::from(inputs),
            mode: TriggerMode::Sequence,
        }
    }

    const DEVICE_A: DeviceHandle = DeviceHandle(0);
    const DEVICE_B: DeviceHandle = DeviceHandle(1);
    const DEVICE_C: DeviceHandle = DeviceHandle(2);
    const DELAY_500: Duration = Duration::from_millis(500);

    #[test]
    fn empty_tree() {
        assert_eq!(TreeBuilder::from_key_maps(&[]), Tree::new());
    }

    #[test]
    fn short_press_single_key_trigger() {
        let trigger = sequence_trigger(
            KeyMapId(0),
            &[TriggerInput::short_with_any_device(input('A'))],
        );

        let expected = Tree::build(|root| {
            root.edge(edge_any('A', &[KeyMapId(0)]), |n| {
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
        );

        let expected = Tree::build(|root| {
            root.edge(edge_device('A', DEVICE_A, &[KeyMapId(0)]), |n| {
                n.leaf(KeyMapId(0));
            });
        });

        assert_eq!(TreeBuilder::from_key_maps(&[trigger]), expected);
    }

    #[test]
    fn long_press_single_key_trigger() {
        let trigger = sequence_trigger(
            KeyMapId(0),
            &[TriggerInput::long_with_any_device(input('A'), DELAY_500)],
        );

        let expected = Tree::build(|root| {
            root.edge(edge_long_press('A', DELAY_500, &[KeyMapId(0)]), |n| {
                n.leaf(KeyMapId(0));
            });
        });

        assert_eq!(TreeBuilder::from_key_maps(&[trigger]), expected);
    }

    #[test]
    fn double_short_press_key_trigger() {
        todo!();
    }

    #[test]
    fn double_long_press_key_trigger() {
        todo!();
    }

    #[test]
    fn triple_short_press_key_trigger() {
        todo!();
    }

    #[test]
    fn overlapping_single_long_double_press_triggers() {
        todo!();
    }

    #[test]
    fn merge_duplicate_one_key_triggers_into_same_branch() {
        let triggers = &[
            sequence_trigger(
                KeyMapId(0),
                &[TriggerInput::short_with_any_device(input('A'))],
            ),
            sequence_trigger(
                KeyMapId(1),
                &[TriggerInput::short_with_any_device(input('A'))],
            ),
            sequence_trigger(
                KeyMapId(2),
                &[TriggerInput::short_with_any_device(input('A'))],
            ),
        ];

        let expected = Tree::build(|root| {
            root.edge(
                edge_any('A', &[KeyMapId(0), KeyMapId(1), KeyMapId(2)]),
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
            ),
            sequence_trigger(
                KeyMapId(1),
                &[TriggerInput::short_with_device(input('A'), DEVICE_B)],
            ),
            sequence_trigger(
                KeyMapId(2),
                &[TriggerInput::short_with_any_device(input('A'))],
            ),
        ];

        let expected = Tree::build(|root| {
            root.edge(edge_device('A', DEVICE_A, &[KeyMapId(0)]), |n| {
                n.leaf(KeyMapId(0));
            });

            root.edge(edge_device('A', DEVICE_B, &[KeyMapId(1)]), |n| {
                n.leaf(KeyMapId(1));
            });

            root.edge(edge_any('A', &[KeyMapId(2)]), |n| {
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
            ),
            sequence_trigger(
                KeyMapId(1),
                &[
                    TriggerInput::short_with_any_device(input('A')),
                    TriggerInput::short_with_any_device(input('B')),
                ],
            ),
            sequence_trigger(
                KeyMapId(2),
                &[
                    TriggerInput::short_with_any_device(input('A')),
                    TriggerInput::short_with_any_device(input('B')),
                ],
            ),
        ];

        let expected = Tree::build(|root| {
            root.edge(
                edge_any('A', &[KeyMapId(0), KeyMapId(1), KeyMapId(2)]),
                |n| {
                    n.edge(
                        edge_any('B', &[KeyMapId(0), KeyMapId(1), KeyMapId(2)]),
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
