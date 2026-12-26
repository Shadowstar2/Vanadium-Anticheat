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
import dev.vanadium.config.CheckSettings
import dev.vanadium.config.VanadiumConfig
import dev.vanadium.profile.ClientProfileTracker
import dev.vanadium.violation.ViolationPipeline
import java.util.ArrayDeque
import java.util.UUID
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

    /** Queues a lightweight attack snapshot on Paper's main tick thread. */
    fun enqueueAttack(request: AttackProbeRequest) {
        if (!config.reach.base.enabled && !config.hitbox.base.enabled && !config.wallHit.base.enabled) {
            return
        }
        pendingAttacks.addLast(request)
    }

    /** Number of combat attacks currently waiting for tick-batch dispatch. */
    fun pendingAttackCount(): Int = pendingAttacks.size

    /**
     * Main-thread tick hook:
     * 1. Advances tick counter.
     * 2. Dispatches up to `chromoly.max-attacks-per-tick` queued attacks through Chromoly.
     * 3. Runs timed VL decay every 20 ticks (1 second).
     */
    fun onTick() {
        val tick = tickCounter.incrementAndGet()
        dispatchPendingAttacks()
        if (tick % 20L == 0L) {
            violationPipeline.decayAll(settingsMap())
        }
    }

    private fun dispatchPendingAttacks() {
        val budget = config.chromoly.maxAttacksPerTick
        var sent = 0
        while (sent < budget) {
            val req = pendingAttacks.pollFirst() ?: break
            sent++
            batchesDispatched.incrementAndGet()
            val future = chromolyBridge.submitAttackProbe(req)
            future.whenComplete { result, error ->
                if (error != null || result == null) {
                    logger.fine("Attack probe ${req.requestId} failed: ${error?.message}")
                    return@whenComplete
                }
                mainThreadExecutor(Runnable { processAttackResult(result) })
            }
        }
        if (sent > 0) {
            chromolyBridge.drainCompletions()
        }
    }

    /** Evaluates Reach, Hitbox, and WallHit against a completed [AttackProbeResult]. */
    fun processAttackResult(result: AttackProbeResult) {
        val req = result.request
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
                profile = req.profile,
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
                profile = req.profile,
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
                profile = req.profile,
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
}
