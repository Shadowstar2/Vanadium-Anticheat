package dev.vanadium.chromoly

import dev.chromoly.ChromolyPlugin
import dev.chromoly.compute.RayHit
import dev.chromoly.compute.RayInput
import dev.chromoly.compute.RaycastService
import dev.chromoly.protocol.ProtocolConstants
import dev.chromoly.protocol.ProtocolLayouts
import java.lang.foreign.MemorySegment
import java.util.concurrent.CompletableFuture
import java.util.concurrent.atomic.AtomicLong
import java.util.logging.Logger

/**
 * Production [ChromolyBridge] wrapping Chromoly's `RaycastService.submitEntityBatch`.
 *
 * Chromoly's Shadow JAR relocates Kotlin stdlib to `dev.chromoly.shaded.kotlin.*`, so
 * the entity-writer lambda implements `dev.chromoly.shaded.kotlin.jvm.functions.Function2`
 * directly to match Chromoly's compiled bytecode signature without shading Chromoly.
 */
class ChromolyAdapter(
    private val chromolyProvider: () -> ChromolyPlugin?,
    private val allowFallbackProvider: () -> Boolean,
    private val logger: Logger = Logger.getLogger("Vanadium"),
) : ChromolyBridge {
    val submittedToChromoly = AtomicLong(0L)
    val fallbackCount = AtomicLong(0L)

    override fun isReady(): Boolean {
        val plugin = chromolyProvider() ?: return false
        val rt = plugin.runtime ?: return false
        return plugin.raycastService != null && !rt.isShuttingDown()
    }

    override fun backendName(): String =
        if (isReady()) "Chromoly (Rust/Rayon)" else "Offline"

    override fun submitAttackProbe(request: AttackProbeRequest): CompletableFuture<AttackProbeResult> {
        val service = chromolyProvider()?.raycastService
        if (service == null || !isReady()) {
            return handleFallbackOrFail(request, IllegalStateException("Chromoly RaycastService is not ready"))
        }

        val entityCount = 1 + request.occluders.size
        val maxRays = service.maxRaysPerEntityBatch(entityCount)
        if (maxRays < 2) {
            return handleFallbackOrFail(
                request,
                IllegalStateException("Chromoly slab partition too small for $entityCount AABBs"),
            )
        }

        val rays = buildRays(request)
        val writer = EntityAabbWriter(request.targetExpandedBox, request.occluders)

        return try {
            val future = service.submitEntityBatch(rays, entityCount, writer)
            submittedToChromoly.incrementAndGet()
            future.handle { hits, error ->
                if (error != null || hits == null || hits.size < 2) {
                    if (allowFallbackProvider()) {
                        fallbackCount.incrementAndGet()
                        FallbackRaycastEngine.evaluateProbe(request)
                    } else {
                        throw (error ?: IllegalStateException("Incomplete Chromoly raycast response"))
                    }
                } else {
                    decodeAttackResult(request, hits)
                }
            }
        } catch (t: Throwable) {
            handleFallbackOrFail(request, t)
        }
    }

    override fun drainCompletions(): Int =
        chromolyProvider()?.raycastService?.drainCompletions() ?: 0

    private fun handleFallbackOrFail(
        request: AttackProbeRequest,
        cause: Throwable,
    ): CompletableFuture<AttackProbeResult> {
        return if (allowFallbackProvider()) {
            fallbackCount.incrementAndGet()
            logger.fine("Using Kotlin raycast fallback (${cause.message})")
            CompletableFuture.completedFuture(FallbackRaycastEngine.evaluateProbe(request))
        } else {
            CompletableFuture.failedFuture(cause)
        }
    }

    /**
     * Bridges Vanadium's `WorldAabb` packing into Chromoly's shaded Kotlin `Function2`
     * callback, writing flat 56-byte `#[repr(C)] EntityAabb` structs directly into
     * Chromoly's off-heap slab partition.
     */
    private class EntityAabbWriter(
        private val target: WorldAabb,
        private val occluders: List<WorldAabb>,
    ) : dev.chromoly.shaded.kotlin.jvm.functions.Function2<
        MemorySegment,
        Long,
        dev.chromoly.shaded.kotlin.Unit,
        > {
        override fun invoke(
            segment: MemorySegment,
            baseOffset: Long,
        ): dev.chromoly.shaded.kotlin.Unit {
            var offset = baseOffset
            writeEntityAabb(segment, offset, target)
            offset += ProtocolConstants.ENTITY_AABB_SIZE
            for (i in occluders.indices) {
                writeEntityAabb(segment, offset, occluders[i])
                offset += ProtocolConstants.ENTITY_AABB_SIZE
            }
            return dev.chromoly.shaded.kotlin.Unit.INSTANCE
        }
    }

    companion object {
        const val RAY_ID_LOOK: Int = 0
        const val RAY_ID_CENTER: Int = 1

        /** Builds the paired look + center [RayInput] list with ClientProfile bits in `mask`. */
        fun buildRays(request: AttackProbeRequest): List<RayInput> {
            val mask = request.profile.toChromolyRayMask()
            val maxDist = request.probeMaxDistance.toFloat()

            // Positional args: Chromoly's Shadow JAR relocates kotlin.Metadata so javac-style interop applies.
            val lookRay = RayInput(
                request.eyeX,
                request.eyeY,
                request.eyeZ,
                request.lookDirX.toFloat(),
                request.lookDirY.toFloat(),
                request.lookDirZ.toFloat(),
                maxDist,
                RAY_ID_LOOK,
                mask,
            )

            val centerRay = RayInput(
                request.eyeX,
                request.eyeY,
                request.eyeZ,
                (request.targetRawBox.centerX - request.eyeX).toFloat(),
                (request.targetRawBox.centerY - request.eyeY).toFloat(),
                (request.targetRawBox.centerZ - request.eyeZ).toFloat(),
                maxDist,
                RAY_ID_CENTER,
                mask,
            )

            return listOf(lookRay, centerRay)
        }

        /** Writes one 56-byte little-endian `EntityAabb` matching `rust-core/src/lib.rs`. */
        fun writeEntityAabb(segment: MemorySegment, offset: Long, box: WorldAabb) {
            val layouts = ProtocolLayouts.INSTANCE
            val leDouble = layouts.getLE_DOUBLE()
            val leInt = layouts.getLE_INT()
            val leByte = layouts.getLE_BYTE()
            val activeOffset = layouts.getENTITY_ACTIVE()
            segment.set(leDouble, offset + layouts.getENTITY_MIN_X(), box.minX)
            segment.set(leDouble, offset + layouts.getENTITY_MIN_Y(), box.minY)
            segment.set(leDouble, offset + layouts.getENTITY_MIN_Z(), box.minZ)
            segment.set(leDouble, offset + layouts.getENTITY_MAX_X(), box.maxX)
            segment.set(leDouble, offset + layouts.getENTITY_MAX_Y(), box.maxY)
            segment.set(leDouble, offset + layouts.getENTITY_MAX_Z(), box.maxZ)
            segment.set(leInt, offset + layouts.getENTITY_TARGET_ID(), box.targetId)
            segment.set(leByte, offset + activeOffset, 1.toByte())
            segment.set(leByte, offset + activeOffset + 1L, 0.toByte())
            segment.set(leByte, offset + activeOffset + 2L, 0.toByte())
            segment.set(leByte, offset + activeOffset + 3L, 0.toByte())
        }

        /** Converts a Chromoly `RayHit` pair into a Vanadium [AttackProbeResult]. */
        fun decodeAttackResult(request: AttackProbeRequest, hits: List<RayHit>): AttackProbeResult {
            val look = hits.firstOrNull { it.rayId == RAY_ID_LOOK } ?: hits[0]
            val center = hits.firstOrNull { it.rayId == RAY_ID_CENTER } ?: hits[1]
            return AttackProbeResult(
                request = request,
                lookRayHit = look.toProbeRayHit(),
                centerRayHit = center.toProbeRayHit(),
                usedFallback = false,
            )
        }

        private fun RayHit.toProbeRayHit(): ProbeRayHit = ProbeRayHit(
            hit = hit,
            targetId = blockX,
            distance = distance.toDouble(),
            hitX = hitX,
            hitY = hitY,
            hitZ = hitZ,
            face = face,
        )
    }
}
