package com.xiongzhipeng.enchron.scene.tidal

import com.xiongzhipeng.enchron.environment.EnvironmentAppearance
import kotlin.math.PI
import kotlin.math.max
import kotlin.math.min

class TidalMotionTimeline {

    data class Sample(val darkMix: Float, val skyYaw: Float)

    private data class Transition(
        val target: EnvironmentAppearance,
        val start: Double,
        val fromMix: Double,
        val fromTurn: Double,
        val fromVelocity: Double
    )

    private data class Visual(val mix: Double, val turn: Double, val velocity: Double)

    private var phaseTarget: EnvironmentAppearance = EnvironmentAppearance.LIGHT
    private var transition: Transition? = null
    private var prepared = true
    private var elapsed: Double = 0.0
    private var turnOffset: Double = 0.0

    val target: EnvironmentAppearance
        get() = transition?.target ?: phaseTarget

    val mix: Double
        get() = visual().mix

    val turn: Double
        get() = visual().turn

    val velocity: Double
        get() = visual().velocity

    val isPrepared: Boolean
        get() = prepared

    val isTransitioning: Boolean
        get() = transition != null

    private fun visual(): Visual {
        val current = transition ?: return Visual(
            mix = if (phaseTarget == EnvironmentAppearance.DARK) 1.0 else 0.0,
            turn = turnOffset,
            velocity = 0.0
        )
        val p = min(max((elapsed - current.start) / TRANSITION_DURATION, 0.0), 1.0)
        val ease = p * p * (3.0 - 2.0 * p)
        val targetMix = if (current.target == EnvironmentAppearance.DARK) 1.0 else 0.0
        val turn = current.fromTurn + PI * ease +
            (p * p * p - 2.0 * p * p + p) * TRANSITION_DURATION * current.fromVelocity
        val velocity = PI * (6.0 * p - 6.0 * p * p) / TRANSITION_DURATION +
            (3.0 * p * p - 4.0 * p + 1.0) * current.fromVelocity
        return Visual(
            mix = current.fromMix + (targetMix - current.fromMix) * ease,
            turn = turn,
            velocity = velocity
        )
    }

    fun sample(): Sample {
        val value = visual()
        val drift = (elapsed.mod(SKY_PERIOD)) * 2.0 * PI / SKY_PERIOD
        return Sample(
            darkMix = value.mix.toFloat(),
            skyYaw = (drift + value.turn).mod(2.0 * PI).toFloat()
        )
    }

    fun request(appearance: EnvironmentAppearance) {
        if (target == appearance) return
        if (prepared) {
            phaseTarget = appearance
            return
        }
        val value = visual()
        transition = Transition(
            target = appearance,
            start = elapsed,
            fromMix = value.mix,
            fromTurn = value.turn,
            fromVelocity = value.velocity
        )
    }

    fun advance(deltaSeconds: Double) {
        if (prepared) {
            prepared = false
        }
        elapsed += deltaSeconds
        val current = transition ?: return
        if (elapsed - current.start >= TRANSITION_DURATION) {
            turnOffset = (current.fromTurn + PI).mod(2.0 * PI)
            phaseTarget = current.target
            transition = null
        }
    }

    fun prepareForReuse() {
        val current = transition
        if (current != null) {
            turnOffset = (current.fromTurn + PI).mod(2.0 * PI)
            phaseTarget = current.target
            transition = null
        }
        prepared = true
    }

    companion object {
        const val TRANSITION_DURATION: Double = 1.2
        const val SKY_PERIOD: Double = 7200.0
        const val PI_TURN: Double = PI
    }
}
