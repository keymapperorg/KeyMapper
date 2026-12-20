use slotmap::new_key_type;

use super::{Edge, KeyMapId};

new_key_type! {
    pub struct NodeId;
}

#[derive(Debug, PartialEq, Eq)]
pub struct Node {
    /// A list of child nodes and the input as the edge.
    children: Vec<(Edge, NodeId)>,
    leaves: Vec<Leaf>,
}

impl Node {
    pub(super) fn new() -> Self {
        Self {
            children: Vec::new(),
            leaves: Vec::new(),
        }
    }

    pub fn children(&self) -> impl Iterator<Item = &(Edge, NodeId)> + '_ {
        self.children.iter()
    }

    pub fn children_mut(&mut self) -> impl Iterator<Item = &mut (Edge, NodeId)> + '_ {
        self.children.iter_mut()
    }

    pub fn children_len(&self) -> usize {
        self.children.len()
    }

    pub fn is_end(&self) -> bool {
        self.children_len() == 0
    }

    pub fn leaves(&self) -> impl Iterator<Item = &Leaf> + '_ {
        self.leaves.iter()
    }

    pub fn insert_child(&mut self, edge: Edge, node: NodeId) {
        let entry = (edge, node);

        if self.children.contains(&entry) {
            return;
        }

        self.children.push(entry);
    }

    pub fn insert_leaf(&mut self, leaf: Leaf) {
        // Insert with binary search so the tree is sorted
        // and the signals it produces don't depend on trigger order.
        if let Err(i) = self
            .leaves
            .binary_search_by_key(&leaf.key_map(), Leaf::key_map)
        {
            self.leaves.insert(i, leaf);
        }
    }
}

#[derive(Copy, Clone, Debug, PartialEq, Eq)]
pub struct Leaf {
    key_map: KeyMapId,
}

impl Leaf {
    pub fn new(key_map: KeyMapId) -> Self {
        Self { key_map }
    }

    pub fn key_map(&self) -> KeyMapId {
        self.key_map
    }
}

#[cfg(test)]
mod tests {
    use slotmap::KeyData;

    use super::*;
    use crate::test_utils::edge_combo;

    fn node_id(value: u64) -> NodeId {
        NodeId::from(KeyData::from_ffi(value))
    }

    #[test]
    fn insert_child_adds_child() {
        let mut node = Node::new();
        let edge = edge_combo('a', &[KeyMapId(1)]);

        node.insert_child(edge.clone(), node_id(1));

        assert_eq!(
            node.children().collect::<Vec<_>>(),
            vec![&(edge, node_id(1))]
        );
        assert!(!node.is_end());
    }

    #[test]
    fn insert_child_ignores_duplicate_edge_and_node() {
        let mut node = Node::new();
        let edge = edge_combo('a', &[KeyMapId(1)]);

        node.insert_child(edge.clone(), node_id(1));
        node.insert_child(edge.clone(), node_id(1));

        assert_eq!(node.children_len(), 1);
    }

    #[test]
    fn insert_child_keeps_same_edge_to_different_node() {
        let mut node = Node::new();
        let edge = edge_combo('a', &[KeyMapId(1)]);

        node.insert_child(edge.clone(), node_id(1));
        node.insert_child(edge.clone(), node_id(2));

        assert_eq!(
            node.children().collect::<Vec<_>>(),
            vec![&(edge.clone(), node_id(1)), &(edge, node_id(2))]
        );
    }

    #[test]
    fn insert_child_keeps_different_edges_in_order() {
        let mut node = Node::new();
        let a = edge_combo('a', &[KeyMapId(1)]);
        let b = edge_combo('b', &[KeyMapId(1)]);

        node.insert_child(a.clone(), node_id(1));
        node.insert_child(b.clone(), node_id(2));

        assert_eq!(
            node.children().collect::<Vec<_>>(),
            vec![&(a, node_id(1)), &(b, node_id(2))]
        );
    }

    #[test]
    fn insert_child_treats_different_key_maps_as_different_edges() {
        let mut node = Node::new();

        node.insert_child(edge_combo('a', &[KeyMapId(1)]), node_id(1));
        node.insert_child(edge_combo('a', &[KeyMapId(2)]), node_id(1));

        assert_eq!(node.children_len(), 2);
    }

    #[test]
    fn new_node_is_empty() {
        let node = Node::new();

        assert!(node.is_end());
        assert_eq!(node.leaves().count(), 0);
    }

    #[test]
    fn insert_leaf_adds_leaf() {
        let mut node = Node::new();

        node.insert_leaf(Leaf::new(KeyMapId(1)));

        assert_eq!(
            node.leaves().collect::<Vec<_>>(),
            vec![&Leaf::new(KeyMapId(1))]
        );
        // Leaves are not children.
        assert!(node.is_end());
    }

    #[test]
    fn insert_leaf_ignores_duplicate() {
        let mut node = Node::new();

        node.insert_leaf(Leaf::new(KeyMapId(1)));
        node.insert_leaf(Leaf::new(KeyMapId(1)));

        assert_eq!(node.leaves().count(), 1);
    }

    #[test]
    fn insert_leaf_keeps_different_key_maps_sorted() {
        let mut node = Node::new();

        node.insert_leaf(Leaf::new(KeyMapId(1)));
        node.insert_leaf(Leaf::new(KeyMapId(2)));

        assert_eq!(
            node.leaves().collect::<Vec<_>>(),
            vec![&Leaf::new(KeyMapId(1)), &Leaf::new(KeyMapId(2))]
        );
    }
}
