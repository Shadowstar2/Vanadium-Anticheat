package dev.vanadium.check.combat

import dev.vanadium.check.Check
import dev.vanadium.check.CheckCategory
import dev.vanadium.chromoly.AttackProbeResult
import dev.vanadium.config.CheckSettings
import dev.vanadium.config.HitboxCheckConfig
import dev.vanadium.config.ReachCheckConfig
import dev.vanadium.config.WallHitCheckConfig
import dev.vanadium.profile.ProfileTolerance
import kotlin.math.min

/**
 * Outcome of evaluating a single combat check against an [AttackProbeResult].
 */
sealed interface CombatCheckOutcome {
    data object Pass : CombatCheckOutcome
    data class Fail(val detail: String) : CombatCheckOutcome
}

/**
 * Reach check using live `Attribute.PLAYER_ENTITY_INTERACTION_RANGE` plus ping
 * and [dev.vanadium.profile.ClientProfile] tolerances.
 */
class ReachCheck(
    private val configProvider: () -> ReachCheckConfig,
) : Check {
    override val id: String = "reach"
    override val displayName: String = "Reach"
    override val category: CheckCategory = CheckCategory.COMBAT

    override fun settings(): CheckSettings = configProvider().base

    fun evaluate(result: AttackProbeResult, tolerance: ProfileTolerance): CombatCheckOutcome {
        val cfg = configProvider()
        if (!cfg.base.enabled || result.request.isCreative) return CombatCheckOutcome.Pass

        val req = result.request
        val pingBonus = min(
            (req.pingMs.coerceAtLeast(0) / 100.0) * cfg.pingTolerancePer100ms,
            cfg.pingToleranceCap,
        )
        val allowed = req.interactionRange + cfg.baseTolerance + pingBonus + tolerance.reachTolerance

        // Use exact look-ray hit distance when aligned with the target; otherwise use
        // conservative closest-point distance to the unexpanded target AABB.
        val measured = if (result.lookRayHit.hitTarget) {
            result.lookRayHit.distance
        } else {
            req.rawEyeToBoxDistance()
        }

        return if (measured > allowed) {
            CombatCheckOutcome.Fail(
                "dist=${"%.2f".format(measured)}m > max=${"%.2f".format(allowed)}m (attr=${"%.2f".format(req.interactionRange)})",
            )
        } else {
            CombatCheckOutcome.Pass
        }
    }
}

/**
 * Hitbox / angle check verifying the attacker's look ray intersected the
 * ping- and profile-expanded target AABB returned by Chromoly.
 */
class HitboxCheck(
    private val configProvider: () -> HitboxCheckConfig,
) : Check {
    override val id: String = "hitbox"
    override val displayName: String = "Hitbox"
    override val category: CheckCategory = CheckCategory.COMBAT

    override fun settings(): CheckSettings = configProvider().base

    fun evaluate(result: AttackProbeResult): CombatCheckOutcome {
        val cfg = configProvider()
        if (!cfg.base.enabled || result.request.isCreative) return CombatCheckOutcome.Pass

        // If an occluder blocked the look ray, defer to WallHit instead of double-flagging.
        if (result.lookRayHit.hitOccluder) return CombatCheckOutcome.Pass

        // Clean intersection with the expanded target hitbox.
        if (result.lookRayHit.hitTarget) return CombatCheckOutcome.Pass

        // Skip zero-distance overlap attacks (standing inside target bounding box).
        val rawDist = result.request.rawEyeToBoxDistance()
        if (rawDist <= 0.1) return CombatCheckOutcome.Pass

        return CombatCheckOutcome.Fail(
            "look-ray missed expanded hitbox (dist=${"%.2f".format(rawDist)}m)",
        )
    }
}

/**
 * WallHit / through-blocks check verifying both the look ray and center ray
 * were occluded by a solid block before reaching the target entity.
 */
class WallHitCheck(
    private val configProvider: () -> WallHitCheckConfig,
) : Check {
    override val id: String = "wallhit"
    override val displayName: String = "WallHit"
    override val category: CheckCategory = CheckCategory.COMBAT

    override fun settings(): CheckSettings = configProvider().base

    fun evaluate(result: AttackProbeResult): CombatCheckOutcome {
        val cfg = configProvider()
        if (!cfg.base.enabled || result.request.isCreative) return CombatCheckOutcome.Pass
        if (result.request.occluders.isEmpty()) return CombatCheckOutcome.Pass

        val look = result.lookRayHit
        val center = result.centerRayHit
        if (!look.hitOccluder || !center.hitOccluder) return CombatCheckOutcome.Pass

        val targetDist = result.request.rawEyeToBoxDistance()
        val penetration = targetDist - center.distance
        if (penetration < cfg.minOcclusionMargin) return CombatCheckOutcome.Pass

        return CombatCheckOutcome.Fail(
            "blocked by solid ${look.face.name.lowercase()} face (wall=${"%.2f".format(center.distance)}m, target=${"%.2f".format(targetDist)}m)",
        )
    }
}
