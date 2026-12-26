package dev.vanadium.check

import dev.chromoly.compute.BlockFace
import dev.vanadium.check.combat.CombatCheckOutcome
import dev.vanadium.check.combat.HitboxCheck
import dev.vanadium.check.combat.ReachCheck
import dev.vanadium.check.combat.WallHitCheck
import dev.vanadium.chromoly.AttackProbeRequest
import dev.vanadium.chromoly.AttackProbeResult
import dev.vanadium.chromoly.ProbeRayHit
import dev.vanadium.chromoly.WorldAabb
import dev.vanadium.config.HitboxCheckConfig
import dev.vanadium.config.ReachCheckConfig
import dev.vanadium.config.WallHitCheckConfig
import dev.vanadium.profile.ClientProfile
import dev.vanadium.profile.ProfileTolerance
import org.junit.jupiter.api.Test
import java.util.UUID
import kotlin.test.assertIs

class CombatChecksTest {
    private fun baseRequest(
        distanceZ: Double = 4.0,
        interactionRange: Double = 3.0,
        pingMs: Int = 50,
        occluders: List<WorldAabb> = emptyList(),
        isCreative: Boolean = false,
    ): AttackProbeRequest {
        val raw = WorldAabb(-0.3, 0.0, distanceZ - 0.3, 0.3, 1.8, distanceZ + 0.3, WorldAabb.TARGET_ENTITY_ID)
        return AttackProbeRequest(
            requestId = 1L,
            attackerUuid = UUID.randomUUID(),
            attackerName = "Attacker",
            targetUuid = UUID.randomUUID(),
            eyeX = 0.0,
            eyeY = 1.62,
            eyeZ = 0.0,
            lookDirX = 0.0,
            lookDirY = 0.0,
            lookDirZ = 1.0,
            interactionRange = interactionRange,
            probeMaxDistance = 8.0,
            targetRawBox = raw,
            targetExpandedBox = raw.expand(0.18),
            occluders = occluders,
            pingMs = pingMs,
            profile = ClientProfile.DEFAULT,
            isCreative = isCreative,
            tick = 10L,
        )
    }

    @Test
    fun `reach respects live interaction range attribute and flags excessive hits`() {
        val check = ReachCheck { ReachCheckConfig(baseTolerance = 0.25, pingTolerancePer100ms = 0.1, pingToleranceCap = 0.4) }

        // Legitimate 3.7m hit with extended attribute (4.5m).
        val extended = baseRequest(distanceZ = 4.0, interactionRange = 4.5)
        val extendedHit = AttackProbeResult(
            request = extended,
            lookRayHit = ProbeRayHit(true, WorldAabb.TARGET_ENTITY_ID, 3.7, 0.0, 1.62, 3.7, BlockFace.NORTH),
            centerRayHit = ProbeRayHit(true, WorldAabb.TARGET_ENTITY_ID, 3.7, 0.0, 1.62, 3.7, BlockFace.NORTH),
            usedFallback = false,
        )
        assertIs<CombatCheckOutcome.Pass>(check.evaluate(extendedHit, ProfileTolerance.VANILLA))

        // Cheating 3.9m hit with standard 3.0m attribute.
        val reach = baseRequest(distanceZ = 4.2, interactionRange = 3.0, pingMs = 50)
        val reachHit = AttackProbeResult(
            request = reach,
            lookRayHit = ProbeRayHit(true, WorldAabb.TARGET_ENTITY_ID, 3.9, 0.0, 1.62, 3.9, BlockFace.NORTH),
            centerRayHit = ProbeRayHit(true, WorldAabb.TARGET_ENTITY_ID, 3.9, 0.0, 1.62, 3.9, BlockFace.NORTH),
            usedFallback = false,
        )
        assertIs<CombatCheckOutcome.Fail>(check.evaluate(reachHit, ProfileTolerance.VANILLA))
    }

    @Test
    fun `hitbox fails on look miss and defers to wallhit when occluded`() {
        val check = HitboxCheck { HitboxCheckConfig() }
        val req = baseRequest(distanceZ = 2.8)

        val miss = AttackProbeResult(req, ProbeRayHit.MISS, ProbeRayHit.MISS, false)
        assertIs<CombatCheckOutcome.Fail>(check.evaluate(miss))

        val hit = AttackProbeResult(
            req,
            ProbeRayHit(true, WorldAabb.TARGET_ENTITY_ID, 2.5, 0.0, 1.62, 2.5, BlockFace.NORTH),
            ProbeRayHit(true, WorldAabb.TARGET_ENTITY_ID, 2.5, 0.0, 1.62, 2.5, BlockFace.NORTH),
            false,
        )
        assertIs<CombatCheckOutcome.Pass>(check.evaluate(hit))

        val occluded = AttackProbeResult(
            req,
            ProbeRayHit(true, WorldAabb.OCCLUDER_ID_BASE, 1.2, 0.0, 1.62, 1.2, BlockFace.NORTH),
            ProbeRayHit(true, WorldAabb.OCCLUDER_ID_BASE, 1.2, 0.0, 1.62, 1.2, BlockFace.NORTH),
            false,
        )
        assertIs<CombatCheckOutcome.Pass>(check.evaluate(occluded))
    }

    @Test
    fun `wallhit flags only when both look and center rays hit solid occluder before target`() {
        val check = WallHitCheck { WallHitCheckConfig(minOcclusionMargin = 0.15) }
        val wall = WorldAabb(-2.0, 0.0, 1.5, 2.0, 3.0, 2.5, WorldAabb.OCCLUDER_ID_BASE)
        val req = baseRequest(distanceZ = 3.2, occluders = listOf(wall))

        val wallHit = ProbeRayHit(true, WorldAabb.OCCLUDER_ID_BASE, 1.5, 0.0, 1.62, 1.5, BlockFace.NORTH)
        val targetHit = ProbeRayHit(true, WorldAabb.TARGET_ENTITY_ID, 2.9, 0.0, 1.62, 2.9, BlockFace.NORTH)

        assertIs<CombatCheckOutcome.Fail>(check.evaluate(AttackProbeResult(req, wallHit, wallHit, false)))
        // Peeking around a corner (look ray sees target) must pass.
        assertIs<CombatCheckOutcome.Pass>(check.evaluate(AttackProbeResult(req, targetHit, wallHit, false)))
    }
}
