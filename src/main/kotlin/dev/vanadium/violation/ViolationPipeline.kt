package dev.vanadium.violation

import dev.vanadium.check.CheckCategory
import dev.vanadium.config.CheckSettings
import dev.vanadium.profile.ClientProfile
import dev.vanadium.profile.ProfileTolerance
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Snapshot emitted when a player's buffer crosses the check threshold and increments VL.
 */
data class ViolationEvent(
    val playerUuid: UUID,
    val playerName: String,
    val checkId: String,
    val checkDisplayName: String,
    val category: CheckCategory,
    val vl: Int,
    val maxVl: Int,
    val buffer: Double,
    val detail: String,
    val profile: ClientProfile,
    val shouldAlert: Boolean,
    val commandsExecuted: Int,
)

/**
 * Central buffer -> VL -> alert -> punishment pipeline.
 *
 * Tracks a [ViolationState] per `(playerUuid, checkId)` pair, scales buffer thresholds
 * by the player's [ClientProfile] tolerance (combat vs. movement), decays stale VLs
 * on a timer, and triggers punishment ladder commands via [PunishmentManager].
 */
class ViolationPipeline(
    private val punishmentManager: PunishmentManager,
    private val alertCooldownMsProvider: () -> Long,
    private val alertSink: (ViolationEvent) -> Unit,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
) {
    private val states = ConcurrentHashMap<UUID, ConcurrentHashMap<String, ViolationState>>()

    /**
     * Records a failed check sample. Absorbs blips inside the buffer until the
     * profile-scaled threshold is met, then increments VL, notifies [alertSink],
     * and dispatches matching punishment ladder commands.
     *
     * Returns the emitted [ViolationEvent], or `null` if absorbed by the buffer or disabled.
     */
    fun flag(
        playerUuid: UUID,
        playerName: String,
        settings: CheckSettings,
        displayName: String,
        category: CheckCategory,
        detail: String,
        profile: ClientProfile,
        tolerance: ProfileTolerance,
        bufferMultiplierOverride: Double? = null,
    ): ViolationEvent? {
        if (!settings.enabled) return null

        val now = clockMs()
        val state = getOrCreateState(playerUuid, settings.id, now)
        state.applyTimedDecay(settings.vlDecayIntervalMs, settings.vlDecayAmount, now)

        val multiplier = bufferMultiplierOverride ?: when (category) {
            CheckCategory.MOVEMENT -> tolerance.movementBufferMultiplier
            CheckCategory.COMBAT -> tolerance.combatBufferMultiplier
            CheckCategory.PACKET -> 1.0
        }
        val effectiveThreshold = settings.bufferThreshold * multiplier.coerceAtLeast(1.0)

        val flagged = state.recordFailure(
            increment = settings.bufferIncrement,
            threshold = effectiveThreshold,
            maxVl = settings.maxVl,
            nowMs = now,
        )
        if (!flagged) return null

        val context = PunishmentContext(
            playerUuid = playerUuid,
            playerName = playerName,
            checkId = settings.id,
            vl = state.vl,
            maxVl = settings.maxVl,
            detail = detail,
            profile = profile,
        )
        val commandsExecuted = punishmentManager.triggerIfMatched(context, settings.punishments)
        val shouldAlert = state.tryAcquireAlertSlot(alertCooldownMsProvider(), now)

        val event = ViolationEvent(
            playerUuid = playerUuid,
            playerName = playerName,
            checkId = settings.id,
            checkDisplayName = displayName,
            category = category,
            vl = state.vl,
            maxVl = settings.maxVl,
            buffer = state.buffer,
            detail = detail,
            profile = profile,
            shouldAlert = shouldAlert,
            commandsExecuted = commandsExecuted,
        )
        if (shouldAlert) {
            alertSink(event)
        }
        return event
    }

    /** Gently decays a player's buffer for [checkId] after a clean sample. */
    fun reward(playerUuid: UUID, settings: CheckSettings) {
        val state = states[playerUuid]?.get(settings.id) ?: return
        state.reward(settings.bufferDecay)
    }

    /** Runs timed VL decay across all active states for the provided check settings. */
    fun decayAll(settingsById: Map<String, CheckSettings>) {
        val now = clockMs()
        for (playerMap in states.values) {
            for ((checkId, state) in playerMap) {
                val cfg = settingsById[checkId] ?: continue
                state.applyTimedDecay(cfg.vlDecayIntervalMs, cfg.vlDecayAmount, now)
            }
        }
    }

    /** Returns the current [ViolationState] for `(playerUuid, checkId)` if present. */
    fun getState(playerUuid: UUID, checkId: String): ViolationState? =
        states[playerUuid]?.get(checkId)

    /** Returns a copy of all non-zero VL counts for [playerUuid]. */
    fun getPlayerVls(playerUuid: UUID): Map<String, Int> {
        val playerMap = states[playerUuid] ?: return emptyMap()
        return playerMap.entries
            .filter { it.value.vl > 0 }
            .associate { it.key to it.value.vl }
    }

    /** Total violation flags recorded across all currently tracked players. */
    fun totalFlags(): Long {
        var total = 0L
        for (playerMap in states.values) {
            for (state in playerMap.values) {
                total += state.totalFlags
            }
        }
        return total
    }

    /** Removes all state for a player on quit. */
    fun clearPlayer(playerUuid: UUID) {
        states.remove(playerUuid)
    }

    /** Clears all tracked player violation states. */
    fun clearAll() {
        states.clear()
    }

    private fun getOrCreateState(playerUuid: UUID, checkId: String, nowMs: Long): ViolationState {
        val playerMap = states.computeIfAbsent(playerUuid) { ConcurrentHashMap() }
        return playerMap.computeIfAbsent(checkId) { ViolationState(initialTimeMs = nowMs) }
    }
}
