package com.xiongzhipeng.enchron.playbackcore

enum class SurfaceOwnershipPhase {
    DETACHED,
    ATTACHED,
    SWITCHING_DYNAMIC,
    FALLBACK_REBUILD
}

data class SurfaceOwnershipState(
    val activeOwner: SurfaceOwnerKind = SurfaceOwnerKind.NONE,
    val phase: SurfaceOwnershipPhase = SurfaceOwnershipPhase.DETACHED,
    val pendingOwner: SurfaceOwnerKind = SurfaceOwnerKind.NONE,
    val generation: Long = 0L,
    val fallbackCount: Int = 0
) {
    val canSubmitDecodedFrame: Boolean
        get() = activeOwner != SurfaceOwnerKind.NONE && phase == SurfaceOwnershipPhase.ATTACHED
}

class SpatialSurfaceOwnershipMachine {
    private var state = SurfaceOwnershipState()

    @Synchronized
    fun currentState(): SurfaceOwnershipState = state

    @Synchronized
    fun beginDynamicSwitch(targetOwner: SurfaceOwnerKind): SurfaceOwnershipState {
        if (targetOwner == SurfaceOwnerKind.NONE ||
            state.activeOwner == SurfaceOwnerKind.NONE ||
            state.activeOwner == targetOwner
        ) {
            return state
        }
        if (state.phase == SurfaceOwnershipPhase.SWITCHING_DYNAMIC &&
            state.pendingOwner == targetOwner
        ) {
            return state
        }
        state = state.copy(
            phase = SurfaceOwnershipPhase.SWITCHING_DYNAMIC,
            pendingOwner = targetOwner,
            generation = state.generation + 1
        )
        return state
    }

    @Synchronized
    fun cancelDynamicSwitch(): SurfaceOwnershipState {
        if (state.phase == SurfaceOwnershipPhase.SWITCHING_DYNAMIC &&
            state.activeOwner != SurfaceOwnerKind.NONE
        ) {
            state = state.copy(
                phase = SurfaceOwnershipPhase.ATTACHED,
                pendingOwner = SurfaceOwnerKind.NONE,
                generation = state.generation + 1
            )
        }
        return state
    }

    @Synchronized
    fun attach(owner: SurfaceOwnerKind): SurfaceOwnershipState {
        require(owner != SurfaceOwnerKind.NONE)
        if (state.activeOwner == owner && state.phase == SurfaceOwnershipPhase.ATTACHED) {
            return state
        }
        if (state.phase == SurfaceOwnershipPhase.SWITCHING_DYNAMIC) {
            if (state.pendingOwner == owner) {
                return state
            }
            state = state.copy(
                pendingOwner = owner,
                generation = state.generation + 1
            )
            return state
        }
        state = if (state.activeOwner == SurfaceOwnerKind.NONE) {
            state.copy(
                activeOwner = owner,
                phase = SurfaceOwnershipPhase.ATTACHED,
                pendingOwner = SurfaceOwnerKind.NONE,
                generation = state.generation + 1
            )
        } else {
            state.copy(
                phase = SurfaceOwnershipPhase.SWITCHING_DYNAMIC,
                pendingOwner = owner,
                generation = state.generation + 1
            )
        }
        return state
    }

    @Synchronized
    fun completeDynamicSwitch(succeeded: Boolean): SurfaceOwnershipState {
        if (state.phase != SurfaceOwnershipPhase.SWITCHING_DYNAMIC) {
            return state
        }
        val target = state.pendingOwner
        state = if (succeeded && target != SurfaceOwnerKind.NONE) {
            state.copy(
                activeOwner = target,
                phase = SurfaceOwnershipPhase.ATTACHED,
                pendingOwner = SurfaceOwnerKind.NONE,
                generation = state.generation + 1
            )
        } else {
            state.copy(
                activeOwner = SurfaceOwnerKind.NONE,
                phase = SurfaceOwnershipPhase.FALLBACK_REBUILD,
                pendingOwner = target,
                generation = state.generation + 1,
                fallbackCount = state.fallbackCount + 1
            )
        }
        return state
    }

    @Synchronized
    fun completeFallbackRebuild(): SurfaceOwnershipState {
        if (state.phase != SurfaceOwnershipPhase.FALLBACK_REBUILD) {
            return state
        }
        val target = state.pendingOwner
        state = if (target != SurfaceOwnerKind.NONE) {
            state.copy(
                activeOwner = target,
                phase = SurfaceOwnershipPhase.ATTACHED,
                pendingOwner = SurfaceOwnerKind.NONE,
                generation = state.generation + 1
            )
        } else {
            state.copy(
                activeOwner = SurfaceOwnerKind.NONE,
                phase = SurfaceOwnershipPhase.DETACHED,
                pendingOwner = SurfaceOwnerKind.NONE,
                generation = state.generation + 1
            )
        }
        return state
    }

    @Synchronized
    fun detach(owner: SurfaceOwnerKind): SurfaceOwnershipState {
        if (state.activeOwner == owner || state.pendingOwner == owner) {
            state = state.copy(
                activeOwner = SurfaceOwnerKind.NONE,
                phase = SurfaceOwnershipPhase.DETACHED,
                pendingOwner = SurfaceOwnerKind.NONE,
                generation = state.generation + 1
            )
        }
        return state
    }
}
