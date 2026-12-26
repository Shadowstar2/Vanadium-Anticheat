package dev.vanadium.chromoly

import dev.chromoly.compute.BlockFace
import dev.vanadium.profile.ClientProfile
import java.util.UUID
import java.util.concurrent.CompletableFuture

/**
 * Axis-aligned bounding box snapshot in world coordinates (primitive-only, thread-safe).
 */
data class WorldAabb(
    val minX: Double,
    val minY: Double,
    val minZ: Double,
    val maxX: Double,
    val maxY: Double,
    val maxZ: Double,
    val targetId: Int,
) {
    val centerX: Double get() = (minX + maxX) * 0.5
    val centerY: Double get() = (minY + maxY) * 0.5
    val centerZ: Double get() = (minZ + maxZ) * 0.5

    /** Returns a copy expanded uniformly on all three axes by [margin]. */
    fun expand(margin: Double): WorldAabb = if (margin == 0.0) {
        this
    } else {
        WorldAabb(
            minX = minX - margin,
            minY = minY - margin,
            minZ = minZ - margin,
            maxX = maxX + margin,
            maxY = maxY + margin,
            maxZ = maxZ + margin,
            targetId = targetId,
        )
    }

    /** Exact Euclidean distance from point `(px, py, pz)` to the closest point on this AABB. */
    fun distanceToPoint(px: Double, py: Double, pz: Double): Double {
        val cx = px.coerceIn(minX, maxX)
        val cy = py.coerceIn(minY, maxY)
        val cz = pz.coerceIn(minZ, maxZ)
        val dx = px - cx
        val dy = py - cy
        val dz = pz - cz
        return kotlin.math.sqrt(dx * dx + dy * dy + dz * dz)
    }

    companion object {
        const val TARGET_ENTITY_ID: Int = 1
        const val OCCLUDER_ID_BASE: Int = 10_000
    }
}

/**
 * Immutable attack snapshot captured minimally on Paper's main tick thread and
 * submitted to Chromoly (off-heap Rust/Rayon) for Reach, Hitbox, and WallHit raycasting.
 */
data class AttackProbeRequest(
    val requestId: Long,
    val attackerUuid: UUID,
    val attackerName: String,
    val targetUuid: UUID,
    val eyeX: Double,
    val eyeY: Double,
    val eyeZ: Double,
    val lookDirX: Double,
    val lookDirY: Double,
    val lookDirZ: Double,
    /** Live `Attribute.PLAYER_ENTITY_INTERACTION_RANGE` value for the attacker. */
    val interactionRange: Double,
    /** Maximum ray length submitted to Chromoly (covers range + margin + detection window). */
    val probeMaxDistance: Double,
    val targetRawBox: WorldAabb,
    val targetExpandedBox: WorldAabb,
    val occluders: List<WorldAabb>,
    val pingMs: Int,
    val profile: ClientProfile,
    val isCreative: Boolean,
    val tick: Long,
    /** Chromoly `epoch_gen` captured when queued/submitted (0 if Chromoly is offline). */
    val epochGen: Long = 0L,
    /** Number of times this request has been deferred due to ring/slab backpressure. */
    val deferCount: Int = 0,
) {
    /** Exact closest-point distance from attacker eye to unexpanded target bounding box. */
    fun rawEyeToBoxDistance(): Double = targetRawBox.distanceToPoint(eyeX, eyeY, eyeZ)
}

/**
 * Primitive ray hit result decoupled from Chromoly's off-heap slab lifetime.
 */
data class ProbeRayHit(
    val hit: Boolean,
    val targetId: Int,
    val distance: Double,
    val hitX: Double,
    val hitY: Double,
    val hitZ: Double,
    val face: BlockFace,
) {
    val hitTarget: Boolean
        get() = hit && targetId == WorldAabb.TARGET_ENTITY_ID

    val hitOccluder: Boolean
        get() = hit && targetId >= WorldAabb.OCCLUDER_ID_BASE

    companion object {
        val MISS = ProbeRayHit(
            hit = false,
            targetId = -1,
            distance = 0.0,
            hitX = 0.0,
            hitY = 0.0,
            hitZ = 0.0,
            face = BlockFace.NONE,
        )
    }
}

/**
 * Paired raycast outcome for a single [AttackProbeRequest]:
 * - [lookRayHit]: attacker's eye along their exact look direction.
 * - [centerRayHit]: attacker's eye aimed at the target AABB center (for wall occlusion cross-check).
 * - [epochGen]: Chromoly `epoch_gen` associated with the submitted frame.
 * - [profile]: attacker [ClientProfile] preserved across the async round-trip.
 */
data class AttackProbeResult(
    val request: AttackProbeRequest,
    val lookRayHit: ProbeRayHit,
    val centerRayHit: ProbeRayHit,
    val usedFallback: Boolean,
    val epochGen: Long = request.epochGen,
    val profile: ClientProfile = request.profile,
)

/**
 * Non-blocking outcome of submitting an [AttackProbeRequest] to Chromoly.
 */
sealed interface SubmitOutcome {
    /** Request accepted into Chromoly's async ring (or completed via offline fallback). */
    data class Accepted(val future: CompletableFuture<AttackProbeResult>) : SubmitOutcome

    /** Temporary backpressure (command ring full, payload slab exhausted, or resident cap hit). */
    data class Deferred(val reason: String) : SubmitOutcome

    /** Request rejected without retry (runtime shutting down, inactive, or malformed). */
    data class Rejected(val reason: String) : SubmitOutcome
}

/**
 * Snapshot of Chromoly ring utilization, auto-scaled resident memory, and stale/drop counters.
 */
data class BridgeTelemetry(
    val cmdUsed: Long,
    val cmdCapacity: Int,
    val cmdUtilizationPct: Double,
    val cmdPeakPct: Double,
    val cplUsed: Long,
    val cplCapacity: Int,
    val cplUtilizationPct: Double,
    val cplPeakPct: Double,
    val chromolyFullRingDrops: Long,
    val chromolyStaleFrames: Long,
    val residentUsedBytes: Long,
    val residentPeakBytes: Long,
    val residentCapBytes: Long,
    val residentRejectedAllocs: Long,
    val currentEpoch: Long,
    val localBackpressureEvents: Long,
    val localStaleDrops: Long,
    val fallbackCount: Long,
) {
    val isUnderPressure: Boolean
        get() = cmdUtilizationPct >= 80.0 ||
            cplUtilizationPct >= 80.0 ||
            chromolyFullRingDrops > 0L ||
            residentRejectedAllocs > 0L ||
            localBackpressureEvents > 0L
}

/**
 * Abstraction over Chromoly's non-blocking async off-heap raycast service.
 * Allows combat checks and unit tests to run cleanly without live FFM memory.
 */
interface ChromolyBridge {
    /** Returns `true` when the live Chromoly runtime is started and accepting batches. */
    fun isReady(): Boolean

    /** Human-readable backend status shown in `/vanadium status`. */
    fun backendName(): String

    /** Returns Chromoly's active `epoch_gen` (0 if unavailable). */
    fun currentEpoch(): Long = 0L

    /**
     * Submits a single [AttackProbeRequest] non-blockingly on Paper's main tick thread.
     * Never blocks, sleeps, or throws on ring backpressure.
     */
    fun submitAttackProbeAsync(request: AttackProbeRequest): SubmitOutcome

    /** Drains up to [maxFrames] ready verdicts non-blockingly on the current tick. */
    fun drainCompletions(maxFrames: Int = Int.MAX_VALUE): Int = 0

    /** Returns live bridge ring/resident/backpressure telemetry when available. */
    fun telemetry(): BridgeTelemetry? = null
}
