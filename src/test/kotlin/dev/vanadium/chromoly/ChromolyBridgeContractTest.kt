package dev.vanadium.chromoly

import dev.chromoly.compute.BlockFace
import dev.chromoly.compute.RayHit
import dev.chromoly.protocol.ProtocolConstants
import dev.chromoly.protocol.ProtocolLayouts
import dev.vanadium.profile.ClientProfile
import dev.vanadium.profile.ClientProfileFlags
import org.junit.jupiter.api.Test
import java.lang.foreign.Arena
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ChromolyBridgeContractTest {
    @Test
    fun `buildRays embeds ClientProfile flags in RayInput mask`() {
        val profile = ClientProfile(ClientProfileFlags.CLIENT_EAGLER or ClientProfileFlags.CLIENT_LEGACY_1_8)
        val raw = WorldAabb(-0.3, 0.0, 2.7, 0.3, 1.8, 3.3, WorldAabb.TARGET_ENTITY_ID)
        val req = AttackProbeRequest(
            requestId = 42L,
            attackerUuid = UUID.randomUUID(),
            attackerName = "EaglerPlayer",
            targetUuid = UUID.randomUUID(),
            eyeX = 0.0,
            eyeY = 1.62,
            eyeZ = 0.0,
            lookDirX = 0.0,
            lookDirY = 0.0,
            lookDirZ = 1.0,
            interactionRange = 3.0,
            probeMaxDistance = 7.0,
            targetRawBox = raw,
            targetExpandedBox = raw.expand(0.3),
            occluders = emptyList(),
            pingMs = 120,
            profile = profile,
            isCreative = false,
            tick = 5L,
        )

        val rays = ChromolyAdapter.buildRays(req)
        assertEquals(2, rays.size)
        assertEquals(ChromolyAdapter.RAY_ID_LOOK, rays[0].rayId)
        assertEquals(ChromolyAdapter.RAY_ID_CENTER, rays[1].rayId)
        assertEquals(profile.toChromolyRayMask(), rays[0].mask)
        assertEquals(profile.toChromolyRayMask(), rays[1].mask)
    }

    @Test
    fun `writeEntityAabb matches Chromoly 56-byte EntityAabb binary layout`() {
        Arena.ofConfined().use { arena ->
            val seg = arena.allocate(ProtocolConstants.ENTITY_AABB_SIZE, 8L)
            val box = WorldAabb(1.0, 2.0, 3.0, 4.0, 5.0, 6.0, 10_005)
            ChromolyAdapter.writeEntityAabb(seg, 0L, box)

            val layouts = ProtocolLayouts.INSTANCE
            val leDouble = layouts.getLE_DOUBLE()
            val leInt = layouts.getLE_INT()
            val leByte = layouts.getLE_BYTE()
            assertEquals(1.0, seg.get(leDouble, layouts.getENTITY_MIN_X()))
            assertEquals(2.0, seg.get(leDouble, layouts.getENTITY_MIN_Y()))
            assertEquals(3.0, seg.get(leDouble, layouts.getENTITY_MIN_Z()))
            assertEquals(4.0, seg.get(leDouble, layouts.getENTITY_MAX_X()))
            assertEquals(5.0, seg.get(leDouble, layouts.getENTITY_MAX_Y()))
            assertEquals(6.0, seg.get(leDouble, layouts.getENTITY_MAX_Z()))
            assertEquals(10_005, seg.get(leInt, layouts.getENTITY_TARGET_ID()))
            assertEquals(1.toByte(), seg.get(leByte, layouts.getENTITY_ACTIVE()))
        }
    }

    @Test
    fun `decodeAttackResult and FallbackRaycastEngine detect occluded hits accurately`() {
        val raw = WorldAabb(-0.3, 0.0, 3.7, 0.3, 1.8, 4.3, WorldAabb.TARGET_ENTITY_ID)
        val wall = WorldAabb(-1.0, 0.0, 1.5, 1.0, 3.0, 2.5, WorldAabb.OCCLUDER_ID_BASE)
        val req = AttackProbeRequest(
            requestId = 7L,
            attackerUuid = UUID.randomUUID(),
            attackerName = "Tester",
            targetUuid = UUID.randomUUID(),
            eyeX = 0.0,
            eyeY = 1.62,
            eyeZ = 0.0,
            lookDirX = 0.0,
            lookDirY = 0.0,
            lookDirZ = 1.0,
            interactionRange = 3.0,
            probeMaxDistance = 7.0,
            targetRawBox = raw,
            targetExpandedBox = raw.expand(0.1),
            occluders = listOf(wall),
            pingMs = 20,
            profile = ClientProfile.DEFAULT,
            isCreative = false,
            tick = 1L,
        )

        val fallback = FallbackRaycastEngine.evaluateProbe(req)
        assertTrue(fallback.usedFallback)
        assertTrue(fallback.lookRayHit.hitOccluder)
        assertTrue(fallback.centerRayHit.hitOccluder)
        assertEquals(1.5, fallback.lookRayHit.distance, 1e-6)

        val chromolyHits = listOf(
            RayHit(0.0, 1.62, 1.5, 1.5f, ChromolyAdapter.RAY_ID_LOOK, WorldAabb.OCCLUDER_ID_BASE, 0, 0, BlockFace.NORTH, true),
            RayHit(0.0, 1.62, 1.5, 1.5f, ChromolyAdapter.RAY_ID_CENTER, WorldAabb.OCCLUDER_ID_BASE, 0, 0, BlockFace.NORTH, true),
        )
        val decoded = ChromolyAdapter.decodeAttackResult(req, chromolyHits)
        assertFalse(decoded.usedFallback)
        assertTrue(decoded.lookRayHit.hitOccluder)
        assertEquals(WorldAabb.OCCLUDER_ID_BASE, decoded.lookRayHit.targetId)
    }
}
