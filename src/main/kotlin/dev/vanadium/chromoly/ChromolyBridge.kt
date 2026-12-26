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
 */
data class AttackProbeResult(
    val request: AttackProbeRequest,
    val lookRayHit: ProbeRayHit,
    val centerRayHit: ProbeRayHit,
    val usedFallback: Boolean,
)

/**
 * Abstraction over Chromoly's batched off-heap raycast service.
 * Allows combat checks and unit tests to run cleanly without live FFM memory.
 */
interface ChromolyBridge {
    /** Returns `true` when the live Chromoly runtime is started and accepting batches. */
    fun isReady(): Boolean

    /** Human-readable backend status shown in `/vanadium status`. */
    fun backendName(): String

    /**
     * Submits a single [AttackProbeRequest] (look ray + center ray against target AABB
     * plus solid block occluders) and completes with [AttackProbeResult].
     *
     * Must be invoked from Paper's main tick thread.
     */
    fun submitAttackProbe(request: AttackProbeRequest): CompletableFuture<AttackProbeResult>

    /** Optionally drains ready completions on the current tick. */
    fun drainCompletions(): Int = 0
}
