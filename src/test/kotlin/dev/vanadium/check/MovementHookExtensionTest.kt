package dev.vanadium.check

import dev.vanadium.check.movement.MovementCheck
import dev.vanadium.check.movement.MovementCheckResult
import dev.vanadium.check.movement.MovementFrame
import dev.vanadium.chromoly.AttackProbeRequest
import dev.vanadium.chromoly.AttackProbeResult
import dev.vanadium.chromoly.ChromolyBridge
import dev.vanadium.config.CheckSettings
import dev.vanadium.config.ClientProfileConfig
import dev.vanadium.config.PunishmentsConfig
import dev.vanadium.config.VanadiumConfig
import dev.vanadium.profile.ClientProfileFlags
import dev.vanadium.profile.ClientProfileTracker
import dev.vanadium.violation.ConsoleCommandPunishmentProvider
import dev.vanadium.violation.PunishmentManager
import dev.vanadium.violation.ViolationEvent
import dev.vanadium.violation.ViolationPipeline
import org.junit.jupiter.api.Test
import java.util.UUID
import java.util.concurrent.CompletableFuture
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class MovementHookExtensionTest {
    @Test
    fun `future movement check plugs cleanly into CheckRunner with Eagler buffer scaling`() {
        val alerts = mutableListOf<ViolationEvent>()
        val console = ConsoleCommandPunishmentProvider(commandDispatcher = { true })
        val pm = PunishmentManager(PunishmentsConfig(), console, console)
        val pipeline = ViolationPipeline(pm, { 0L }, { alerts.add(it) }, { 100L })
        val tracker = ClientProfileTracker(ClientProfileConfig())

        val noopBridge = object : ChromolyBridge {
            override fun isReady(): Boolean = false
            override fun backendName(): String = "Test"
            override fun submitAttackProbe(request: AttackProbeRequest): CompletableFuture<AttackProbeResult> =
                CompletableFuture.failedFuture(UnsupportedOperationException("unused"))
        }

        val runner = CheckRunner(
            config = VanadiumConfig(),
            chromolyBridge = noopBridge,
            profileTracker = tracker,
            violationPipeline = pipeline,
            mainThreadExecutor = { it.run() },
        )

        val stubFly = object : MovementCheck {
            override val id = "fly_stub"
            override val displayName = "Fly"
            override fun settings() = CheckSettings(id = "fly_stub", enabled = true, maxVl = 20, bufferThreshold = 2.0, bufferIncrement = 1.0)
            override fun evaluate(frame: MovementFrame): MovementCheckResult =
                if (!frame.onGround && frame.deltaY > 0.5) MovementCheckResult.Flag("dy=${frame.deltaY}", setback = true)
                else MovementCheckResult.Pass
        }

        runner.registerMovementCheck(stubFly)
        val uuid = UUID.randomUUID()
        val profile = tracker.setSessionOverride(uuid, ClientProfileFlags.CLIENT_EAGLER, "EaglerFly")

        val frame = MovementFrame(
            playerUuid = uuid,
            playerName = "EaglerFly",
            fromX = 0.0, fromY = 64.0, fromZ = 0.0,
            toX = 0.0, toY = 65.0, toZ = 0.0,
            velX = 0.0, velY = 0.0, velZ = 0.0,
            yaw = 0f, pitch = 0f,
            onGround = false, isGliding = false, isFlying = false, isInVehicle = false, isRiptiding = false,
            pingMs = 100,
            profile = profile,
            tick = 1L,
        )

        assertEquals(ClientProfileFlags.CLIENT_EAGLER, frame.chromolyFrameFlags())
        // Eagler movement buffer multiplier is 1.60 -> threshold = 3.20 (takes 4 ticks instead of 2)
        assertTrue(runner.processMovementFrame(frame))
        assertTrue(runner.processMovementFrame(frame))
        assertEquals(0, alerts.size)
        runner.processMovementFrame(frame)
        assertEquals(0, alerts.size)
        runner.processMovementFrame(frame)
        assertEquals(1, alerts.size)
        assertEquals("Fly", alerts.first().checkDisplayName)
        assertTrue(runner.unregisterMovementCheck("fly_stub"))
    }
}
