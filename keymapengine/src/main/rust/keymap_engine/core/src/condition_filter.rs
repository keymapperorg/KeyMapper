use crate::tree::KeyMapId;

pub trait ConditionFilter: Send + Sync {
    // TODO implement this in the kotlin side. To simplify the detection algorithm,
    // do not be smart about not calling this. It
    // only costs a few microseconds, the Kotlin side will only do expensive system calls
    // if needed.
    fn are_conditions_satisfied(&self, key_map: KeyMapId) -> bool;
}

pub struct NoopConditionFilter {}

impl NoopConditionFilter {
    pub fn new() -> Self {
        Self {}
    }
}

impl ConditionFilter for NoopConditionFilter {
    fn are_conditions_satisfied(&self, key_map: KeyMapId) -> bool {
        true
    }
}
