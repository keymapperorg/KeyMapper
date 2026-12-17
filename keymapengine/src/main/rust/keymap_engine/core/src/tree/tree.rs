use std::fmt;

use slotmap::SlotMap;

use super::{Edge, Leaf, Node, NodeId};

pub struct Tree {
    root: NodeId,
    nodes: SlotMap<NodeId, Node>,
}

impl Tree {
    pub fn new() -> Self {
        let root = Node::new();
        let mut nodes: SlotMap<NodeId, Node> = SlotMap::default();

        let root_key = nodes.insert(root);

        Self {
            root: root_key,
            nodes,
        }
    }

    pub fn root(&self) -> NodeId {
        self.root
    }

    pub fn root_node(&self) -> &Node {
        self.get(self.root).unwrap()
    }

    pub fn get(&self, id: NodeId) -> Option<&Node> {
        self.nodes.get(id)
    }

    pub fn get_mut(&mut self, id: NodeId) -> Option<&mut Node> {
        self.nodes.get_mut(id)
    }

    pub fn insert_node(&mut self, parent: NodeId, edge: Edge) -> NodeId {
        let child = Node::new();
        let node_id = self.nodes.insert(child);

        let parent_node = self.nodes.get_mut(parent).expect("Parent node not found");
        parent_node.insert_child(edge, node_id);

        node_id
    }

    pub fn insert_leaf(&mut self, parent: NodeId, leaf: Leaf) {
        let parent_node = self.nodes.get_mut(parent).expect("Parent node not found");
        parent_node.insert_leaf(leaf);
    }

    fn fmt_node(&self, f: &mut fmt::Formatter<'_>, id: NodeId, depth: usize) -> fmt::Result {
        let node = &self.nodes[id];
        let pad = "    ".repeat(depth);

        for leaf in node.leaves() {
            writeln!(f, "{pad}leaf {:?}", leaf.key_map())?;
        }

        for (edge, child) in node.children() {
            writeln!(f, "{pad}{edge:?}")?;
            self.fmt_node(f, *child, depth + 1)?;
        }

        Ok(())
    }
}

/// Prints the tree as an indented outline instead of dumping the SlotMap,
/// so failed assert_eq! diffs only show structural differences.
impl fmt::Debug for Tree {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        writeln!(f, "Tree")?;
        self.fmt_node(f, self.root, 1)
    }
}

#[derive(Copy, Clone, Debug, PartialEq, Eq, Hash, PartialOrd, Ord)]
pub struct KeyMapId(pub u64);
