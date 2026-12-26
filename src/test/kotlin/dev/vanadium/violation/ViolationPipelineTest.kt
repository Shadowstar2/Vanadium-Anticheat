package dev.vanadium.violation

import dev.vanadium.check.CheckCategory
import dev.vanadium.config.CheckSettings
import dev.vanadium.config.PunishmentProviderMode
import dev.vanadium.config.PunishmentsConfig
import dev.vanadium.profile.ClientProfile
import dev.vanadium.profile.ClientProfileFlags
import dev.vanadium.profile.ClientProfileMultipliers
import dev.vanadium.profile.ProfileTolerance
import org.junit.jupiter.api.Test
import java.util.TreeMap
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ViolationPipelineTest {
    @Test
    fun `buffer absorbs minor blips before incrementing VL and decaying over time`() {
        var now = 1_000L
        val alerts = mutableListOf<ViolationEvent>()
        val dispatched = mutableListOf<String>()

        val console = ConsoleCommandPunishmentProvider(
            commandDispatcher = { cmd -> dispatched.add(cmd); true },
        )
        val pm = PunishmentManager(
            config = PunishmentsConfig(PunishmentProviderMode.CONSOLE, enabled = true),
            consoleProvider = console,
            liteBansProvider = console,
        )
        val pipeline = ViolationPipeline(
            punishmentManager = pm,
            alertCooldownMsProvider = { 0L },
            alertSink = { alerts.add(it) },
            clockMs = { now },
        )

        val ladder = TreeMap<Int, List<String>>().apply {
            put(2, listOf("kick {player} {check} {vl}/{max_vl}"))
        }
        val settings = CheckSettings(
            id = "reach",
            enabled = true,
            maxVl = 20,
            bufferThreshold = 3.0,
            bufferIncrement = 1.0,
            bufferDecay = 0.5,
            vlDecayIntervalSeconds = 10L,
            vlDecayAmount = 1,
            punishments = ladder,
        )
        val uuid = UUID.randomUUID()

        // First two failures stay inside the buffer.
        assertNull(pipeline.flag(uuid, "Alice", settings, "Reach", CheckCategory.COMBAT, "d=3.6", ClientProfile.DEFAULT, ProfileTolerance.VANILLA))
        assertNull(pipeline.flag(uuid, "Alice", settings, "Reach", CheckCategory.COMBAT, "d=3.6", ClientProfile.DEFAULT, ProfileTolerance.VANILLA))
        assertEquals(2.0, pipeline.getState(uuid, "reach")!!.buffer)

        // Third failure crosses threshold -> VL 1/20.
        val first = pipeline.flag(uuid, "Alice", settings, "Reach", CheckCategory.COMBAT, "d=3.6", ClientProfile.DEFAULT, ProfileTolerance.VANILLA)
        assertNotNull(first)
        assertEquals(1, first.vl)
        assertEquals(20, first.maxVl)
        assertEquals(0, first.commandsExecuted)

        // Clean hit decays buffer softly.
        pipeline.flag(uuid, "Alice", settings, "Reach", CheckCategory.COMBAT, "d=3.6", ClientProfile.DEFAULT, ProfileTolerance.VANILLA)
        pipeline.reward(uuid, settings)
        assertEquals(0.5, pipeline.getState(uuid, "reach")!!.buffer)

        // Three more failures -> VL 2/20 triggers punishment ladder.
        pipeline.flag(uuid, "Alice", settings, "Reach", CheckCategory.COMBAT, "d=3.6", ClientProfile.DEFAULT, ProfileTolerance.VANILLA)
        pipeline.flag(uuid, "Alice", settings, "Reach", CheckCategory.COMBAT, "d=3.6", ClientProfile.DEFAULT, ProfileTolerance.VANILLA)
        val second = pipeline.flag(uuid, "Alice", settings, "Reach", CheckCategory.COMBAT, "d=3.6", ClientProfile.DEFAULT, ProfileTolerance.VANILLA)
        assertNotNull(second)
        assertEquals(2, second.vl)
        assertEquals(listOf("kick Alice reach 2/20"), dispatched)

        // Advance clock by 15s -> timed decay removes 1 VL.
        now += 15_000L
        pipeline.decayAll(mapOf("reach" to settings))
        assertEquals(1, pipeline.getState(uuid, "reach")!!.vl)
        assertEquals(2, alerts.size)
    }

    @Test
    fun `eagler profile receives higher movement buffer threshold than vanilla`() {
        val console = ConsoleCommandPunishmentProvider(commandDispatcher = { true })
        val pm = PunishmentManager(PunishmentsConfig(), console, console)
        val pipeline = ViolationPipeline(pm, { 0L }, {}, { 0L })

        val settings = CheckSettings(
            id = "fly_future",
            enabled = true,
            maxVl = 20,
            bufferThreshold = 2.0,
            bufferIncrement = 1.0,
        )
        val mult = ClientProfileMultipliers()
        val eagler = ClientProfile(ClientProfileFlags.CLIENT_EAGLER)
        val eaglerTol = mult.resolve(eagler) // movement-buffer = 1.60 -> threshold = 3.20

        val vanillaId = UUID.randomUUID()
        val eaglerId = UUID.randomUUID()

        // 2 fails flags vanilla immediately (2.0 >= 2.0), but stays absorbed for Eagler (2.0 < 3.2).
        pipeline.flag(vanillaId, "V", settings, "Fly", CheckCategory.MOVEMENT, "v", ClientProfile.DEFAULT, ProfileTolerance.VANILLA)
        assertNotNull(pipeline.flag(vanillaId, "V", settings, "Fly", CheckCategory.MOVEMENT, "v", ClientProfile.DEFAULT, ProfileTolerance.VANILLA))

        assertNull(pipeline.flag(eaglerId, "E", settings, "Fly", CheckCategory.MOVEMENT, "e", eagler, eaglerTol))
        assertNull(pipeline.flag(eaglerId, "E", settings, "Fly", CheckCategory.MOVEMENT, "e", eagler, eaglerTol))
        assertNull(pipeline.flag(eaglerId, "E", settings, "Fly", CheckCategory.MOVEMENT, "e", eagler, eaglerTol))
        val eaglerFlag = pipeline.flag(eaglerId, "E", settings, "Fly", CheckCategory.MOVEMENT, "e", eagler, eaglerTol)
        assertNotNull(eaglerFlag)
        assertTrue(eaglerFlag.vl == 1)
    }
}
