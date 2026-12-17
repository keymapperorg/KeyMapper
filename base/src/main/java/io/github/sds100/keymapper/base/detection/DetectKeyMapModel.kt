package io.github.sds100.keymapper.base.detection

import io.github.sds100.keymapper.base.constraints.Constraint
import io.github.sds100.keymapper.base.constraints.ConstraintState
import io.github.sds100.keymapper.base.keymaps.KeyMap

data class DetectKeyMapModel(
    val keyMap: KeyMap,
    val groupConstraintStates: List<ConstraintState> = emptyList(),
) {
    /**
     * The key map's own constraints and those of every group it is in.
     */
    fun getConstraints(): List<Constraint> {
        return keyMap.constraintState.allConstraints.plus(
            groupConstraintStates.flatMap { it.allConstraints },
        )
    }
}
