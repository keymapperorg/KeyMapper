package io.github.sds100.keymapper.base.keymapengine

import io.github.sds100.keymapper.base.actions.PerformActionsUseCase
import io.github.sds100.keymapper.base.constraints.DetectConstraintsUseCase
import javax.inject.Inject

class KeyMapEngineOrchestrator @Inject constructor(
    // TODO inject KeyMapLoader, KeyMapEngineActionController
) {
    // TODO this implements the callbacks from the rust engine, e.g trigger a key map, check constraints etc.
    // TODO
}