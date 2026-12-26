package dev.vanadium.chromoly

import dev.chromoly.compute.BlockFace
import dev.vanadium.check.CheckRunner
import dev.vanadium.config.ClientProfileConfig
import dev.vanadium.config.PunishmentsConfig
import dev.vanadium.config.ReachCheckConfig
import dev.vanadium.config.VanadiumConfig
import dev.vanadium.profile.ClientProfile
import dev.vanadium.profile.ClientProfileFlags
import dev.vanadium.profile.ClientProfileTracker
import dev.vanadium.violation.ConsoleCommandPunishmentProvider
import dev.vanadium.violation.PunishmentManager
import dev.vanadium.violation.ViolationEvent
import dev.vanadium.violation.ViolationPipeline
import org.junit.jupiter.api.Test
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ChromolyBackpressureTest {
    private fun sampleRequest(
        id: Long = 1L,
        profile: ClientProfile = ClientProfile.DEFAULT,
        epochGen: Long = 1L,
        reachDist: Double = 4.2,
    ): AttackProbeRequest {
        val raw = WorldAabb(-0.3, 0.0, reachDist - 0.3, 0.3, 1.8, reachDist + 0.3, WorldAabb.TARGET_ENTITY_ID)
        return AttackProbeRequest(
            requestId = id,
            attackerUuid = UUID.randomUUID(),
            attackerName = "Player$id",
            targetUuid = UUID.randomUUID(),
            eyeX = 0.0,
            eyeY = 1.62,
            eyeZ = 0.0,
            lookDirX = 0.0,
            lookDirY = 0.0,
            lookDirZ = 1.0,
            interactionRange = 3.0,
            probeMaxDistance = 8.0,
            targetRawBox = raw,
            targetExpandedBox = raw.expand(0.18),
            occluders = emptyList(),
            pingMs = 40,
            profile = profile,
            isCreative = false,
            tick = 1L,
            epochGen = epochGen,
        )
    }

    private fun newRunner(
        bridge: ChromolyBridge,
        alerts: MutableList<ViolationEvent> = mutableListOf(),
    ): Pair<CheckRunner, ClientProfileTracker> {
        val cfg = VanadiumConfig(
            reach = ReachCheckConfig(
                base = VanadiumConfig().reach.base.copy(bufferThreshold = 0.0),
            ),
        )
        val console = ConsoleCommandPunishmentProvider(commandDispatcher = { true })
        val pm = PunishmentManager(PunishmentsConfig(), console, console)
        val pipeline = ViolationPipeline(pm, { 0L }, { alerts.add(it) }, { 100L })
        val tracker = ClientProfileTracker(ClientProfileConfig())
        val runner = CheckRunner(
            config = cfg,
            chromolyBridge = bridge,
            profileTracker = tracker,
            violationPipeline = pipeline,
            mainThreadExecutor = { it.run() },
        )
        return runner to tracker
    }

    @Test
    fun `defers probes under full ring backpressure and drops cleanly after retry limit`() {
        val drainCalls = AtomicInteger(0)
        val bridge = object : ChromolyBridge {
            override fun isReady(): Boolean = true
            override fun backendName(): String = "FullRingStub"
            override fun currentEpoch(): Long = 1L
            override fun submitAttackProbeAsync(request: AttackProbeRequest): SubmitOutcome =
                SubmitOutcome.Deferred("Chromoly command SPSC ring is full")
            override fun drainCompletions(maxFrames: Int): Int {
                drainCalls.incrementAndGet()
                return 0
            }
        }

        val (runner, _) = newRunner(bridge)
        runner.enqueueAttack(sampleRequest(id = 1L))

        // Tick 1: deferred (attempt 1)
        runner.onTick()
        assertEquals(1L, runner.backpressureDefers.get())
        assertEquals(0L, runner.backpressureDrops.get())
        assertEquals(1, runner.pendingAttackCount())

        // Tick 2: deferred (attempt 2)
        runner.onTick()
        assertEquals(2L, runner.backpressureDefers.get())
        assertEquals(0L, runner.backpressureDrops.get())
        assertEquals(1, runner.pendingAttackCount())

        // Tick 3: dropped cleanly after MAX_DEFER_ATTEMPTS
        runner.onTick()
        assertEquals(1L, runner.backpressureDrops.get())
        assertEquals(0, runner.pendingAttackCount())
        assertTrue(drainCalls.get() >= 3)
    }

    @Test
    fun `drops stale epoch verdicts and preserves ClientProfile across async round-trip`() {
        val activeEpoch = AtomicLong(5L)
        val pendingFutures = mutableListOf<CompletableFuture<AttackProbeResult>>()
        val alerts = mutableListOf<ViolationEvent>()

        val bridge = object : ChromolyBridge {
            override fun isReady(): Boolean = true
            override fun backendName(): String = "EpochStub"
            override fun currentEpoch(): Long = activeEpoch.get()
            override fun submitAttackProbeAsync(request: AttackProbeRequest): SubmitOutcome {
                val f = CompletableFuture<AttackProbeResult>()
                pendingFutures.add(f)
                return SubmitOutcome.Accepted(f)
            }
        }

        val (runner, tracker) = newRunner(bridge, alerts)
        val eaglerProfile = ClientProfile(ClientProfileFlags.CLIENT_EAGLER or ClientProfileFlags.CLIENT_LEGACY_1_8)

        val staleReq = sampleRequest(id = 10L, profile = eaglerProfile, epochGen = 5L)
        tracker.setSessionOverride(staleReq.attackerUuid, eaglerProfile.bits, staleReq.attackerName)
        runner.enqueueAttack(staleReq)
        runner.onTick()

        // World unload advances epoch_gen -> stale verdict arrives later and MUST be dropped.
        activeEpoch.set(6L)
        val hit = ProbeRayHit(true, WorldAabb.TARGET_ENTITY_ID, 4.1, 0.0, 1.62, 4.1, BlockFace.NORTH)
        pendingFutures[0].complete(AttackProbeResult(staleReq, hit, hit, usedFallback = false, epochGen = 5L, profile = eaglerProfile))
        assertEquals(0, alerts.size)
        assertEquals(1L, runner.staleVerdictDrops.get())

        // Fresh verdict in epoch 6 completes and preserves EAGLER+1.8 profile flags.
        val freshReq = sampleRequest(id = 11L, profile = eaglerProfile, epochGen = 6L)
        tracker.setSessionOverride(freshReq.attackerUuid, eaglerProfile.bits, freshReq.attackerName)
        runner.enqueueAttack(freshReq)
        runner.onTick()
        pendingFutures[1].complete(AttackProbeResult(freshReq, hit, hit, usedFallback = false, epochGen = 6L, profile = eaglerProfile))

        assertEquals(1, alerts.size)
        assertTrue(alerts[0].profile.isEagler)
        assertTrue(alerts[0].profile.isLegacy18)
    }

    @Test
    fun `classifies Chromoly backpressure error messages accurately`() {
        assertTrue(ChromolyAdapter.isBackpressureError("Chromoly command SPSC ring is full"))
        assertTrue(ChromolyAdapter.isBackpressureError("Chromoly payload slab exhausted or batch too large"))
        assertTrue(ChromolyAdapter.isBackpressureError("Resident Rust memory cap exceeded (max=128 MB)"))
        assertFalse(ChromolyAdapter.isBackpressureError("ABI version mismatch"))
    }
}
