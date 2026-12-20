use std::time::Duration;

use crate::{device::DeviceHandle, input::InputRef, tree::KeyMapId};

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Edge {
    input: InputRef,
    /// If None then this edge can match any device.
    device: Option<DeviceHandle>,
    /// These are used to check whether constraints are satisfied.
    key_maps: Vec<KeyMapId>,
    /// How long the input needs to be long pressed for this edge
    /// to be followed.
    hold_duration: Duration,
    /// The logic for following an edge differs for sequence
    /// and combo triggers. This is used for sequence trigger timeouts.
    /// A cursor can only follow this edge if this amount of time has not passed
    /// since the first input in the cursor went down.
    kind: EdgeKind,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum EdgeKind {
    Sequence { timeout: Duration },
    Combo,
}

impl Edge {
    pub fn new(
        input: InputRef,
        device: Option<DeviceHandle>,
        key_maps: &[KeyMapId],
        hold_duration: Duration,
        kind: EdgeKind,
    ) -> Self {
        if key_maps.is_empty() {
            panic!("An edge must correspond to a key map");
        }

        // Sorted so the tree and the signals it produces don't depend on trigger order.
        let mut key_maps = key_maps.to_vec();
        key_maps.sort();
        key_maps.dedup();

        Self {
            input,
            device,
            key_maps,
            hold_duration,
            kind,
        }
    }

    pub fn with_long_press_timeout(
        input: InputRef,
        hold_duration: Duration,
        timeout: Duration,
        key_maps: &[KeyMapId],
    ) -> Self {
        Self::new(
            input,
            None,
            key_maps,
            hold_duration,
            EdgeKind::Sequence { timeout },
        )
    }

    pub fn with_timeout(input: InputRef, key_maps: &[KeyMapId], timeout: Duration) -> Self {
        Self::with_long_press_timeout(input, Duration::ZERO, timeout, key_maps)
    }

    pub fn key_maps(&self) -> impl Iterator<Item = &KeyMapId> {
        self.key_maps.iter()
    }

    pub fn hold_duration(&self) -> Duration {
        self.hold_duration
    }

    pub fn kind(&self) -> EdgeKind {
        self.kind
    }

    pub fn input(&self) -> InputRef {
        self.input
    }

    pub fn device(&self) -> Option<DeviceHandle> {
        self.device
    }

    pub fn insert_key_map(&mut self, key_map: KeyMapId) {
        // Use binary search so the key map is inserted into
        // the correct place and maintains sort order.
        if let Err(i) = self.key_maps.binary_search(&key_map) {
            self.key_maps.insert(i, key_map);
        }
    }

    /// Does nothing for combo edges.
    pub fn set_timeout_if_max(&mut self, timeout: Duration) {
        if let EdgeKind::Sequence { timeout: old } = &mut self.kind {
            *old = (*old).max(timeout);
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn edge() -> Edge {
        Edge::with_timeout(InputRef(0), &[KeyMapId(0)], Duration::ZERO)
    }

    #[test]
    fn insert_key_map_appends_new_key_map() {
        let mut edge = edge();
        edge.insert_key_map(KeyMapId(1));
        assert_eq!(
            edge.key_maps().copied().collect::<Vec<_>>(),
            vec![KeyMapId(0), KeyMapId(1)]
        );
    }

    #[test]
    fn insert_key_map_skips_duplicate() {
        let mut edge = edge();
        edge.insert_key_map(KeyMapId(0));
        assert_eq!(
            edge.key_maps().copied().collect::<Vec<_>>(),
            vec![KeyMapId(0)]
        );
    }

    #[test]
    fn set_timeout_if_max_replaces_smaller_timeout() {
        let mut edge = edge();
        edge.set_timeout_if_max(Duration::from_millis(100));
        edge.set_timeout_if_max(Duration::from_millis(200));

        assert_eq!(
            edge.kind(),
            EdgeKind::Sequence {
                timeout: Duration::from_millis(200)
            }
        );
    }

    #[test]
    fn set_timeout_if_max_keeps_larger_timeout() {
        let mut edge = edge();
        edge.set_timeout_if_max(Duration::from_millis(200));
        edge.set_timeout_if_max(Duration::from_millis(100));

        assert_eq!(
            edge.kind(),
            EdgeKind::Sequence {
                timeout: Duration::from_millis(200)
            }
        );
    }

    #[test]
    fn set_timeout_if_max_keeps_equal_timeout() {
        let mut edge = edge();
        edge.set_timeout_if_max(Duration::from_millis(100));
        edge.set_timeout_if_max(Duration::from_millis(100));

        assert_eq!(
            edge.kind(),
            EdgeKind::Sequence {
                timeout: Duration::from_millis(100)
            }
        );
    }
}
