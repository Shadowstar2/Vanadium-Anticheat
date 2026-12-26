package dev.vanadium.check

import dev.vanadium.check.combat.CombatCheckOutcome
import dev.vanadium.check.combat.HitboxCheck
import dev.vanadium.check.combat.ReachCheck
import dev.vanadium.check.combat.WallHitCheck
import dev.vanadium.check.movement.MovementCheck
import dev.vanadium.check.movement.MovementCheckResult
import dev.vanadium.check.movement.MovementFrame
import dev.vanadium.check.packet.BadPacketsCheck
import dev.vanadium.check.packet.BadPacketsOutcome
import dev.vanadium.check.packet.PacketMoveSample
import dev.vanadium.chromoly.AttackProbeRequest
import dev.vanadium.chromoly.AttackProbeResult
import dev.vanadium.chromoly.ChromolyBridge
import dev.vanadium.chromoly.SubmitOutcome
import dev.vanadium.config.CheckSettings
import dev.vanadium.config.VanadiumConfig
import dev.vanadium.profile.ClientProfileTracker
import dev.vanadium.violation.ViolationPipeline
import java.util.ArrayDeque
import java.util.UUID
import java.util.concurrent.CancellationException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong
import java.util.logging.Logger

/**
 * Coordinates Tier 1 checks, batches combat raycasts through [ChromolyBridge] once per tick,
 * and provides a clean registration hook for future [MovementCheck] simulation checks.
 */
class CheckRunner(
    @Volatile private var config: VanadiumConfig,
    private val chromolyBridge: ChromolyBridge,
    private val profileTracker: ClientProfileTracker,
    private val violationPipeline: ViolationPipeline,
    private val mainThreadExecutor: (Runnable) -> Unit,
    private val logger: Logger = Logger.getLogger("Vanadium"),
) {
    val reachCheck = ReachCheck { config.reach }
    val hitboxCheck = HitboxCheck { config.hitbox }
    val wallHitCheck = WallHitCheck { config.wallHit }
    val badPacketsCheck = BadPacketsCheck { config.badPackets }

    private val movementChecks = CopyOnWriteArrayList<MovementCheck>()
    private val pendingAttacks = ArrayDeque<AttackProbeRequest>()
    private val requestIdCounter = AtomicLong(1L)
    private val tickCounter = AtomicLong(0L)

    val batchesDispatched = AtomicLong(0L)
    val attacksEvaluated = AtomicLong(0L)
    val backpressureDefers = AtomicLong(0L)
    val backpressureDrops = AtomicLong(0L)
    val rejectedSubmits = AtomicLong(0L)
    val staleVerdictDrops = AtomicLong(0L)

    private val lastBackpressureWarnNanos = AtomicLong(Long.MIN_VALUE / 2)

    /** Hot-reloads the check configuration snapshot. */
    fun updateConfig(newConfig: VanadiumConfig) {
        config = newConfig
    }

    /** Returns all registered built-in and extension checks. */
    fun allChecks(): List<Check> = buildList {
        add(reachCheck)
        add(hitboxCheck)
        add(wallHitCheck)
        add(badPacketsCheck)
        addAll(movementChecks)
    }

    /** Returns a map of `checkId -> CheckSettings` for timed VL decay. */
    fun settingsMap(): Map<String, CheckSettings> =
        allChecks().associate { it.id to it.settings() }

    /**
     * Registers a future movement simulation check (Fly, Speed, NoFall, Phase).
     * Automatically inherits [ClientProfile] movement buffer multipliers and VL decay.
     */
    fun registerMovementCheck(check: MovementCheck) {
        movementChecks.add(check)
        logger.info("Registered movement check extension: ${check.displayName} (${check.id})")
    }

    /** Unregisters a previously added movement check extension. */
    fun unregisterMovementCheck(checkId: String): Boolean =
        movementChecks.removeIf { it.id.equals(checkId, ignoreCase = true) }

    /** Returns current registered movement check extensions. */
    fun registeredMovementChecks(): List<MovementCheck> = movementChecks.toList()

    fun nextRequestId(): Long = requestIdCounter.getAndIncrement()

    fun currentTick(): Long = tickCounter.get()

    /** Queues a lightweight attack snapshot on Paper's main tick thread (bounded under load). */
    fun enqueueAttack(request: AttackProbeRequest) {
        if (!config.reach.base.enabled && !config.hitbox.base.enabled && !config.wallHit.base.enabled) {
            return
        }
        val maxQueue = (config.chromoly.maxAttacksPerTick * MAX_QUEUE_MULTIPLIER).coerceAtLeast(16)
        if (pendingAttacks.size >= maxQueue) {
            backpressureDrops.incrementAndGet()
            warnBackpressureThrottled("Pending attack queue full ($maxQueue); dropping excess probe cleanly.")
            return
        }
        val epoch = chromolyBridge.currentEpoch()
        pendingAttacks.addLast(if (request.epochGen == 0L) request.copy(epochGen = epoch) else request)
    }

    /** Number of combat attacks currently waiting for tick-batch dispatch. */
    fun pendingAttackCount(): Int = pendingAttacks.size

    /**
     * Main-thread tick hook:
     * 1. Advances tick counter.
     * 2. Non-blockingly drains ready Chromoly verdicts from previous ticks.
     * 3. Dispatches up to `chromoly.max-attacks-per-tick` queued attacks via async submit.
     * 4. Runs timed VL decay every 20 ticks (1 second).
     */
    fun onTick() {
        val tick = tickCounter.incrementAndGet()
        // Always drain completions non-blockingly first to free ring/slab slots for this tick's submits.
        chromolyBridge.drainCompletions(Int.MAX_VALUE)
        dispatchPendingAttacks()
        // Drain again in case fast batches finished immediately within the tick budget.
        chromolyBridge.drainCompletions(Int.MAX_VALUE)
        if (tick % 20L == 0L) {
            violationPipeline.decayAll(settingsMap())
        }
    }

    private fun dispatchPendingAttacks() {
        val budget = config.chromoly.maxAttacksPerTick
        val deferredThisTick = ArrayDeque<AttackProbeRequest>()
        var sent = 0
        while (sent < budget) {
            val req = pendingAttacks.pollFirst() ?: break
            sent++

            // Drop already-stale queued requests before consuming a Chromoly ring slot.
            val activeEpoch = chromolyBridge.currentEpoch()
            if (req.epochGen != 0L && activeEpoch != 0L && req.epochGen != activeEpoch) {
                staleVerdictDrops.incrementAndGet()
                continue
            }

            when (val outcome = chromolyBridge.submitAttackProbeAsync(req)) {
                is SubmitOutcome.Accepted -> {
                    batchesDispatched.incrementAndGet()
                    outcome.future.whenComplete { result, error ->
                        if (error != null) {
                            val cause = error.cause ?: error
                            if (outcome.future.isCancelled || cause is CancellationException) {
                                staleVerdictDrops.incrementAndGet()
                            } else {
                                logger.fine("Attack probe ${req.requestId} failed: ${cause.message}")
                            }
                            return@whenComplete
                        }
                        if (result == null) return@whenComplete
                        mainThreadExecutor(Runnable { processAttackResult(result) })
                    }
                }
                is SubmitOutcome.Deferred -> {
                    if (req.deferCount < MAX_DEFER_ATTEMPTS) {
                        backpressureDefers.incrementAndGet()
                        deferredThisTick.addLast(req.copy(deferCount = req.deferCount + 1))
                        warnBackpressureThrottled("Chromoly backpressure (${outcome.reason}); deferring attack probes.")
                    } else {
                        backpressureDrops.incrementAndGet()
                        warnBackpressureThrottled("Chromoly backpressure (${outcome.reason}); dropping probe after $MAX_DEFER_ATTEMPTS defer(s).")
                    }
                    // Stop submitting further probes this tick once the ring signals full.
                    break
                }
                is SubmitOutcome.Rejected -> {
                    rejectedSubmits.incrementAndGet()
                    logger.fine("Attack probe ${req.requestId} rejected: ${outcome.reason}")
                }
            }
        }
        // Re-enqueue deferred probes at the front (LIFO push preserves relative FIFO order).
        while (deferredThisTick.isNotEmpty()) {
            pendingAttacks.addFirst(deferredThisTick.removeLast())
        }
    }

    private fun warnBackpressureThrottled(message: String) {
        val now = System.nanoTime()
        val last = lastBackpressureWarnNanos.get()
        if (now - last >= BACKPRESSURE_WARN_INTERVAL_NANOS && lastBackpressureWarnNanos.compareAndSet(last, now)) {
            logger.warning(message)
        }
    }

    /** Evaluates Reach, Hitbox, and WallHit against a completed [AttackProbeResult]. */
    fun processAttackResult(result: AttackProbeResult) {
        // Guard against verdicts that became stale while waiting in the async ring / executor queue.
        val activeEpoch = chromolyBridge.currentEpoch()
        if (result.epochGen != 0L && activeEpoch != 0L && result.epochGen != activeEpoch) {
            staleVerdictDrops.incrementAndGet()
            return
        }

        val req = result.request
        // Prefer the ClientProfile snapshot captured for the async round-trip.
        val profile = result.profile
        val tolerance = profileTracker.getTolerance(req.attackerUuid)
        attacksEvaluated.incrementAndGet()

        // 1. Reach
        when (val outcome = reachCheck.evaluate(result, tolerance)) {
            is CombatCheckOutcome.Fail -> violationPipeline.flag(
                playerUuid = req.attackerUuid,
                playerName = req.attackerName,
                settings = reachCheck.settings(),
                displayName = reachCheck.displayName,
                category = reachCheck.category,
                detail = outcome.detail,
                profile = profile,
                tolerance = tolerance,
            )
            CombatCheckOutcome.Pass -> violationPipeline.reward(req.attackerUuid, reachCheck.settings())
        }

        // 2. Hitbox
        when (val outcome = hitboxCheck.evaluate(result)) {
            is CombatCheckOutcome.Fail -> violationPipeline.flag(
                playerUuid = req.attackerUuid,
                playerName = req.attackerName,
                settings = hitboxCheck.settings(),
                displayName = hitboxCheck.displayName,
                category = hitboxCheck.category,
                detail = outcome.detail,
                profile = profile,
                tolerance = tolerance,
            )
            CombatCheckOutcome.Pass -> violationPipeline.reward(req.attackerUuid, hitboxCheck.settings())
        }

        // 3. WallHit / Through-Blocks
        when (val outcome = wallHitCheck.evaluate(result)) {
            is CombatCheckOutcome.Fail -> violationPipeline.flag(
                playerUuid = req.attackerUuid,
                playerName = req.attackerName,
                settings = wallHitCheck.settings(),
                displayName = wallHitCheck.displayName,
                category = wallHitCheck.category,
                detail = outcome.detail,
                profile = profile,
                tolerance = tolerance,
            )
            CombatCheckOutcome.Pass -> violationPipeline.reward(req.attackerUuid, wallHitCheck.settings())
        }
    }

    /**
     * Runs [BadPacketsCheck] synchronously on a movement/rotation sample.
     * Returns `true` if the caller should cancel the event.
     */
    fun processPacketMove(
        playerUuid: UUID,
        playerName: String,
        sample: PacketMoveSample,
    ): Boolean {
        val profile = profileTracker.getProfile(playerUuid)
        val tolerance = profileTracker.getTolerance(playerUuid)
        return when (val outcome = badPacketsCheck.evaluate(sample)) {
            is BadPacketsOutcome.Fail -> {
                violationPipeline.flag(
                    playerUuid = playerUuid,
                    playerName = playerName,
                    settings = badPacketsCheck.settings(),
                    displayName = badPacketsCheck.displayName,
                    category = badPacketsCheck.category,
                    detail = outcome.reason,
                    profile = profile,
                    tolerance = tolerance,
                )
                outcome.cancel
            }
            BadPacketsOutcome.Pass -> {
                violationPipeline.reward(playerUuid, badPacketsCheck.settings())
                false
            }
        }
    }

    /**
     * Invokes any registered [MovementCheck] extensions for a [MovementFrame].
     * No-op in v1.0.0 when no movement checks are registered; ready for future simulation checks.
     * Returns `true` if any check requests a setback/cancellation.
     */
    fun processMovementFrame(frame: MovementFrame): Boolean {
        if (movementChecks.isEmpty()) return false
        val tolerance = profileTracker.getTolerance(frame.playerUuid)
        var setback = false
        for (check in movementChecks) {
            val settings = check.settings()
            if (!settings.enabled) continue
            when (val result = check.evaluate(frame)) {
                is MovementCheckResult.Flag -> {
                    violationPipeline.flag(
                        playerUuid = frame.playerUuid,
                        playerName = frame.playerName,
                        settings = settings,
                        displayName = check.displayName,
                        category = CheckCategory.MOVEMENT,
                        detail = result.detail,
                        profile = frame.profile,
                        tolerance = tolerance,
                        bufferMultiplierOverride = tolerance.movementBufferMultiplier,
                    )
                    if (result.setback) setback = true
                }
                MovementCheckResult.Pass -> violationPipeline.reward(frame.playerUuid, settings)
            }
        }
        return setback
    }

    /** Clears queued attacks and pending state for a disconnecting player. */
    fun onQuit(uuid: UUID) {
        pendingAttacks.removeIf { it.attackerUuid == uuid || it.targetUuid == uuid }
    }

    companion object {
        const val MAX_DEFER_ATTEMPTS: Int = 2
        const val MAX_QUEUE_MULTIPLIER: Int = 4
        private const val BACKPRESSURE_WARN_INTERVAL_NANOS: Long = 5_000_000_000L
    }
}
