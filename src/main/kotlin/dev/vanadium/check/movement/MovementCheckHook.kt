package dev.vanadium.check.movement

import dev.vanadium.check.Check
import dev.vanadium.check.CheckCategory
import dev.vanadium.profile.ClientProfile
import java.util.UUID

/**
 * Snapshot of a single player movement tick prepared for future Chromoly-backed
 * movement simulation checks (Fly, Speed, NoFall, Phase).
 *
 * All coordinates and vectors are primitive values so future versions can pack
 * batches directly into Chromoly off-heap slabs without holding live Bukkit references.
 */
data class MovementFrame(
    val playerUuid: UUID,
    val playerName: String,
    val fromX: Double,
    val fromY: Double,
    val fromZ: Double,
    val toX: Double,
    val toY: Double,
    val toZ: Double,
    val velX: Double,
    val velY: Double,
    val velZ: Double,
    val yaw: Float,
    val pitch: Float,
    val onGround: Boolean,
    val isGliding: Boolean,
    val isFlying: Boolean,
    val isInVehicle: Boolean,
    val isRiptiding: Boolean,
    val pingMs: Int,
    val profile: ClientProfile,
    val tick: Long,
) {
    val deltaX: Double get() = toX - fromX
    val deltaY: Double get() = toY - fromY
    val deltaZ: Double get() = toZ - fromZ

    /** Bitflags ready to forward into future Chromoly movement simulation frames. */
    fun chromolyFrameFlags(): Int = profile.toChromolyFrameFlags()
}

/**
 * Outcome returned by a [MovementCheck] evaluation.
 */
sealed interface MovementCheckResult {
    data object Pass : MovementCheckResult
    data class Flag(
        val detail: String,
        val bufferIncrementOverride: Double? = null,
        val setback: Boolean = false,
    ) : MovementCheckResult
}

/**
 * Extension point for future movement simulation checks (Fly, Speed, NoFall, Phase).
 *
 * Implement this interface and register via [dev.vanadium.check.CheckRunner.registerMovementCheck]
 * to plug directly into the violation pipeline and Eaglercraft/legacy movement buffer scaling
 * without rewriting the Chromoly bridge or event listeners.
 */
interface MovementCheck : Check {
    override val category: CheckCategory
        get() = CheckCategory.MOVEMENT

    fun evaluate(frame: MovementFrame): MovementCheckResult
}
