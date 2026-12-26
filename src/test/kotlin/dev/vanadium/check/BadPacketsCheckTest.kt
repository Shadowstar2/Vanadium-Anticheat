package dev.vanadium.check

import dev.vanadium.check.packet.BadPacketsCheck
import dev.vanadium.check.packet.BadPacketsOutcome
import dev.vanadium.check.packet.PacketMoveSample
import dev.vanadium.config.BadPacketsCheckConfig
import org.junit.jupiter.api.Test
import kotlin.test.assertIs

class BadPacketsCheckTest {
    private val check = BadPacketsCheck {
        BadPacketsCheckConfig(maxHorizontalDelta = 12.0, maxVerticalDelta = 10.0, maxAbsPitch = 90.05)
    }

    @Test
    fun `passes valid movement and flags invalid pitch or NaN`() {
        assertIs<BadPacketsOutcome.Pass>(
            check.evaluate(PacketMoveSample(0.0, 64.0, 0.0, 0.25, 64.0, 0.1, 45f, 15f)),
        )
        assertIs<BadPacketsOutcome.Fail>(
            check.evaluate(PacketMoveSample(0.0, 64.0, 0.0, 0.0, 64.0, 0.0, 0f, 91.5f)),
        )
        assertIs<BadPacketsOutcome.Fail>(
            check.evaluate(PacketMoveSample(0.0, 64.0, 0.0, 0.0, 64.0, 0.0, 0f, -95.0f)),
        )
        assertIs<BadPacketsOutcome.Fail>(
            check.evaluate(PacketMoveSample(0.0, 64.0, 0.0, Double.NaN, 64.0, 0.0, 0f, 0f)),
        )
    }

    @Test
    fun `flags impossible deltas unless legitimate grace or travel state applies`() {
        assertIs<BadPacketsOutcome.Fail>(
            check.evaluate(PacketMoveSample(0.0, 64.0, 0.0, 25.0, 64.0, 0.0, 0f, 0f)),
        )
        assertIs<BadPacketsOutcome.Fail>(
            check.evaluate(PacketMoveSample(0.0, 64.0, 0.0, 0.0, 80.0, 0.0, 0f, 0f)),
        )
        assertIs<BadPacketsOutcome.Pass>(
            check.evaluate(PacketMoveSample(0.0, 64.0, 0.0, 25.0, 64.0, 0.0, 0f, 0f, hasTeleportGrace = true)),
        )
        assertIs<BadPacketsOutcome.Pass>(
            check.evaluate(PacketMoveSample(0.0, 64.0, 0.0, 25.0, 64.0, 0.0, 0f, 0f, isGliding = true)),
        )
        assertIs<BadPacketsOutcome.Pass>(
            check.evaluate(PacketMoveSample(0.0, 64.0, 0.0, 25.0, 64.0, 0.0, 0f, 0f, isInVehicle = true)),
        )
    }
}
