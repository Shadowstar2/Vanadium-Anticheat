package dev.vanadium.profile

import dev.chromoly.protocol.ProtocolConstants
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ClientProfileTest {
    @Test
    fun `profile bitflags do not collide with Chromoly FLAG_SCENE_MULTI_AABB`() {
        val chromolyMask = ProtocolConstants.FLAG_SCENE_MULTI_AABB
        assertEquals(0, ClientProfileFlags.ALL_KNOWN_MASK and chromolyMask)
    }

    @Test
    fun `bitflag helpers compose and format cleanly`() {
        val profile = ClientProfile()
            .withFlag(ClientProfileFlags.CLIENT_EAGLER)
            .withFlag(ClientProfileFlags.CLIENT_LEGACY_1_8)

        assertTrue(profile.isEagler)
        assertTrue(profile.isLegacy18)
        assertFalse(profile.isLegacy112)
        assertTrue(profile.isLegacy)
        assertFalse(profile.isVanillaModern)
        assertEquals("EAGLER+1.8", profile.shortLabel())
        assertEquals(
            listOf("CLIENT_EAGLER", "CLIENT_LEGACY_1_8"),
            profile.flagNames(),
        )
        assertEquals(profile.bits, profile.toChromolyRayMask())
        assertEquals(profile.bits, profile.toChromolyFrameFlags())
    }

    @Test
    fun `multipliers take highest per-axis value without unbounded compounding`() {
        val mult = ClientProfileMultipliers()
        val vanilla = mult.resolve(ClientProfile.DEFAULT)
        assertEquals(1.0, vanilla.combatBufferMultiplier)
        assertEquals(1.0, vanilla.movementBufferMultiplier)
        assertEquals(0.0, vanilla.hitboxExpand)
        assertEquals(0.0, vanilla.reachTolerance)

        val eagler18 = ClientProfile(ClientProfileFlags.CLIENT_EAGLER or ClientProfileFlags.CLIENT_LEGACY_1_8)
        val resolved = mult.resolve(eagler18)
        assertEquals(1.25, resolved.combatBufferMultiplier)
        assertEquals(1.60, resolved.movementBufferMultiplier)
        assertEquals(0.12, resolved.hitboxExpand)
        assertEquals(0.15, resolved.reachTolerance)
    }

    @Test
    fun `protocol version mapping identifies 1_8 and 1_12 legacy clients`() {
        assertEquals(ClientProfileFlags.CLIENT_LEGACY_1_8, ClientProfile.legacyFlagForProtocol(47))
        assertEquals(ClientProfileFlags.CLIENT_LEGACY_1_12, ClientProfile.legacyFlagForProtocol(340))
        assertEquals(ClientProfileFlags.CLIENT_LEGACY_1_12, ClientProfile.legacyFlagForProtocol(107))
        assertEquals(ClientProfileFlags.NONE, ClientProfile.legacyFlagForProtocol(767))
        assertEquals(ClientProfileFlags.NONE, ClientProfile.legacyFlagForProtocol(0))
    }

    @Test
    fun `brand payload decoder handles VarInt prefix and raw UTF-8`() {
        val brand = "eaglercraftx"
        val bytes = brand.toByteArray(Charsets.UTF_8)
        val varIntPrefixed = byteArrayOf(bytes.size.toByte()) + bytes

        assertEquals("eaglercraftx", ClientProfileTracker.decodeBrandPayload(varIntPrefixed))
        assertEquals("eaglercraft", ClientProfileTracker.decodeBrandPayload("eaglercraft".toByteArray()))
        assertNull(ClientProfileTracker.decodeBrandPayload(ByteArray(0)))
        assertTrue(ClientProfileTracker.matchesEaglerBrand("EaglercraftX 1.8.8", listOf("eaglercraft", "eagler")))
        assertFalse(ClientProfileTracker.matchesEaglerBrand("vanilla", listOf("eaglercraft", "eagler")))
    }

    @Test
    fun `flag parser handles canonical names and rejects unknown values`() {
        assertEquals(ClientProfileFlags.CLIENT_EAGLER, ClientProfileFlags.parse("CLIENT_EAGLER"))
        assertEquals(ClientProfileFlags.CLIENT_EAGLER, ClientProfileFlags.parse("eagler"))
        assertEquals(ClientProfileFlags.CLIENT_LEGACY_1_8, ClientProfileFlags.parse("1.8"))
        assertEquals(ClientProfileFlags.CLIENT_LEGACY_1_12, ClientProfileFlags.parse("CLIENT_LEGACY_1_12"))
        assertEquals(ClientProfileFlags.NONE, ClientProfileFlags.parse("none"))
        assertNull(ClientProfileFlags.parse("UNKNOWN_CLIENT"))
    }
}
