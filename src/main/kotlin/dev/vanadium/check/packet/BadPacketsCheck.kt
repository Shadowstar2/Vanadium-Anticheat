package dev.vanadium.check.packet

import dev.vanadium.check.Check
import dev.vanadium.check.CheckCategory
import dev.vanadium.config.BadPacketsCheckConfig
import dev.vanadium.config.CheckSettings
import kotlin.math.abs
import kotlin.math.hypot

/**
 * Lightweight primitive snapshot extracted from player move/rotation events
 * for [BadPacketsCheck] protocol sanity checks.
 */
data class PacketMoveSample(
    val fromX: Double,
    val fromY: Double,
    val fromZ: Double,
    val toX: Double,
    val toY: Double,
    val toZ: Double,
    val yaw: Float,
    val pitch: Float,
    val isFlying: Boolean = false,
    val isGliding: Boolean = false,
    val isInVehicle: Boolean = false,
    val isRiptiding: Boolean = false,
    val hasTeleportGrace: Boolean = false,
    val hasVelocityGrace: Boolean = false,
)

/**
 * Outcome returned by [BadPacketsCheck.evaluate].
 */
sealed interface BadPacketsOutcome {
    data object Pass : BadPacketsOutcome
    data class Fail(val reason: String, val cancel: Boolean) : BadPacketsOutcome
}

/**
 * Tier 1 protocol sanity check catching malformed angles, non-finite coordinates,
 * and impossible single-tick position deltas.
 */
class BadPacketsCheck(
    private val configProvider: () -> BadPacketsCheckConfig,
) : Check {
    override val id: String = "badpackets"
    override val displayName: String = "BadPackets"
    override val category: CheckCategory = CheckCategory.PACKET

    override fun settings(): CheckSettings = configProvider().base

    fun evaluate(sample: PacketMoveSample): BadPacketsOutcome {
        val cfg = configProvider()
        if (!cfg.base.enabled) return BadPacketsOutcome.Pass

        // 1. Non-finite coordinate / rotation sanity.
        if (!sample.toX.isFinite() || !sample.toY.isFinite() || !sample.toZ.isFinite()) {
            return BadPacketsOutcome.Fail("non-finite position (${sample.toX}, ${sample.toY}, ${sample.toZ})", cfg.cancelOnFlag)
        }
        if (!sample.yaw.isFinite() || !sample.pitch.isFinite()) {
            return BadPacketsOutcome.Fail("non-finite rotation (yaw=${sample.yaw}, pitch=${sample.pitch})", cfg.cancelOnFlag)
        }

        // 2. Impossible pitch bounds (strictly outside [-90, 90] plus FP epsilon).
        if (abs(sample.pitch.toDouble()) > cfg.maxAbsPitch) {
            return BadPacketsOutcome.Fail("invalid pitch=${"%.2f".format(sample.pitch)}", cfg.cancelOnFlag)
        }

        // 3. Impossible single-tick deltas (skip during legitimate teleport/vehicle/elytra states).
        if (sample.hasTeleportGrace || sample.hasVelocityGrace ||
            sample.isInVehicle || sample.isGliding || sample.isFlying || sample.isRiptiding
        ) {
            return BadPacketsOutcome.Pass
        }

        val dx = sample.toX - sample.fromX
        val dy = sample.toY - sample.fromY
        val dz = sample.toZ - sample.fromZ
        val horizontal = hypot(dx, dz)

        if (horizontal > cfg.maxHorizontalDelta) {
            return BadPacketsOutcome.Fail(
                "impossible deltaXZ=${"%.2f".format(horizontal)} > ${"%.2f".format(cfg.maxHorizontalDelta)}",
                cfg.cancelOnFlag,
            )
        }
        if (abs(dy) > cfg.maxVerticalDelta) {
            return BadPacketsOutcome.Fail(
                "impossible deltaY=${"%.2f".format(dy)} > ${"%.2f".format(cfg.maxVerticalDelta)}",
                cfg.cancelOnFlag,
            )
        }

        return BadPacketsOutcome.Pass
    }
}
