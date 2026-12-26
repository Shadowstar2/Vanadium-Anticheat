package dev.vanadium.chromoly

import dev.chromoly.ChromolyPlugin
import dev.chromoly.compute.RayHit
import dev.chromoly.compute.RayInput
import dev.chromoly.protocol.ProtocolConstants
import dev.chromoly.protocol.ProtocolLayouts
import java.lang.foreign.MemorySegment
import java.util.concurrent.CancellationException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.atomic.AtomicLong
import java.util.logging.Logger

/**
 * Production [ChromolyBridge] wrapping Chromoly's non-blocking async APIs:
 * - `RaycastService.submitEntityBatchAsync(...)`
 * - `RaycastService.drainCompletions(maxFrames)`
 * - `ChromolyRuntime.ringStats()` / `residentMemoryStats()` / `epochTracker`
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
    val backpressureCount = AtomicLong(0L)
    val staleEpochDrops = AtomicLong(0L)

    override fun isReady(): Boolean {
        val plugin = chromolyProvider() ?: return false
        val rt = plugin.runtime ?: return false
        return plugin.raycastService != null && !rt.isShuttingDown()
    }

    override fun backendName(): String =
        if (isReady()) "Chromoly (Rust/Rayon)" else "Offline"

    override fun currentEpoch(): Long =
        chromolyProvider()?.runtime?.epochTracker?.current() ?: 0L

    override fun submitAttackProbeAsync(request: AttackProbeRequest): SubmitOutcome {
        val plugin = chromolyProvider()
        val rt = plugin?.runtime
        val service = plugin?.raycastService
        if (rt == null || service == null || rt.isShuttingDown()) {
            return handleOffline(request, "Chromoly RaycastService is not ready")
        }

        val entityCount = 1 + request.occluders.size
        val maxRays = service.maxRaysPerEntityBatch(entityCount)
        if (maxRays < 2) {
            backpressureCount.incrementAndGet()
            return SubmitOutcome.Deferred("Chromoly slab partition too small for $entityCount AABBs")
        }

        // Snapshot epoch_gen and ClientProfile for the async round-trip.
        val epoch = rt.epochTracker.current()
        val stampedRequest = request.copy(epochGen = epoch)
        val rays = buildRays(stampedRequest)
        val writer = EntityAabbWriter(stampedRequest.targetExpandedBox, stampedRequest.occluders)

        val rawFuture = try {
            service.submitEntityBatchAsync(rays, entityCount, writer)
        } catch (t: Throwable) {
            val msg = t.message ?: t::class.simpleName ?: "submit error"
            return if (isBackpressureError(msg)) {
                backpressureCount.incrementAndGet()
                SubmitOutcome.Deferred(msg)
            } else {
                SubmitOutcome.Rejected(msg)
            }
        }

        // ChromolyRuntime returns a synchronously failed CompletableFuture on full ring /
        // exhausted slab / inactive runtime—classify immediately without blocking or throwing.
        if (rawFuture.isCompletedExceptionally) {
            val reason = extractFailureMessage(rawFuture)
            return if (rawFuture.isCancelled) {
                staleEpochDrops.incrementAndGet()
                SubmitOutcome.Rejected("Cancelled due to epoch change")
            } else if (isBackpressureError(reason)) {
                backpressureCount.incrementAndGet()
                SubmitOutcome.Deferred(reason)
            } else {
                SubmitOutcome.Rejected(reason)
            }
        }

        submittedToChromoly.incrementAndGet()
        val mapped = CompletableFuture<AttackProbeResult>()
        rawFuture.whenComplete { hits, error ->
            if (error != null) {
                val cause = error.cause ?: error
                if (rawFuture.isCancelled || cause is CancellationException) {
                    staleEpochDrops.incrementAndGet()
                    mapped.cancel(false)
                } else {
                    val msg = cause.message ?: cause::class.simpleName ?: "async worker error"
                    if (isBackpressureError(msg)) {
                        backpressureCount.incrementAndGet()
                    }
                    mapped.completeExceptionally(cause)
                }
                return@whenComplete
            }

            if (hits == null || hits.size < 2) {
                mapped.completeExceptionally(IllegalStateException("Incomplete Chromoly raycast response"))
                return@whenComplete
            }

            // Re-check epoch validity on completion before exposing the verdict.
            val currentRt = chromolyProvider()?.runtime
            if (currentRt == null || !currentRt.epochTracker.isCurrent(epoch)) {
                staleEpochDrops.incrementAndGet()
                mapped.cancel(false)
                return@whenComplete
            }

            mapped.complete(decodeAttackResult(stampedRequest, hits))
        }
        return SubmitOutcome.Accepted(mapped)
    }

    override fun drainCompletions(maxFrames: Int): Int =
        chromolyProvider()?.raycastService?.drainCompletions(maxFrames) ?: 0

    override fun telemetry(): BridgeTelemetry? {
        val rt = chromolyProvider()?.runtime ?: return null
        val ring = rt.ringStats()
        val resident = rt.residentMemoryStats()
        return BridgeTelemetry(
            cmdUsed = ring.cmdUsed,
            cmdCapacity = ring.cmdCapacity,
            cmdUtilizationPct = ring.cmdUtilizationPct,
            cmdPeakPct = ring.cmdPeakPct,
            cplUsed = ring.cplUsed,
            cplCapacity = ring.cplCapacity,
            cplUtilizationPct = ring.cplUtilizationPct,
            cplPeakPct = ring.cplPeakPct,
            chromolyFullRingDrops = ring.fullRingDrops,
            chromolyStaleFrames = rt.droppedStaleFrames(),
            residentUsedBytes = resident.usedBytes,
            residentPeakBytes = resident.peakBytes,
            residentCapBytes = resident.capBytes,
            residentRejectedAllocs = resident.rejectedAllocs,
            currentEpoch = rt.epochTracker.current(),
            localBackpressureEvents = backpressureCount.get(),
            localStaleDrops = staleEpochDrops.get(),
            fallbackCount = fallbackCount.get(),
        )
    }

    private fun handleOffline(request: AttackProbeRequest, reason: String): SubmitOutcome {
        return if (allowFallbackProvider()) {
            fallbackCount.incrementAndGet()
            logger.fine("Using Kotlin raycast fallback ($reason)")
            SubmitOutcome.Accepted(
                CompletableFuture.completedFuture(FallbackRaycastEngine.evaluateProbe(request)),
            )
        } else {
            SubmitOutcome.Rejected(reason)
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

        /** Classifies Chromoly backpressure / capacity errors without blocking. */
        fun isBackpressureError(message: String): Boolean {
            val lower = message.lowercase()
            return lower.contains("ring is full") ||
                lower.contains("slab exhausted") ||
                lower.contains("batch too large") ||
                lower.contains("resident rust memory cap") ||
                lower.contains("resident limit")
        }

        private fun extractFailureMessage(future: CompletableFuture<*>): String {
            var msg = "rejected"
            future.whenComplete { _, err ->
                val cause = err?.cause ?: err
                if (cause != null) {
                    msg = cause.message ?: cause::class.simpleName ?: msg
                }
            }
            return msg
        }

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

        /** Converts a Chromoly `RayHit` pair into a Vanadium [AttackProbeResult], preserving epoch and profile. */
        fun decodeAttackResult(request: AttackProbeRequest, hits: List<RayHit>): AttackProbeResult {
            val look = hits.firstOrNull { it.rayId == RAY_ID_LOOK } ?: hits[0]
            val center = hits.firstOrNull { it.rayId == RAY_ID_CENTER } ?: hits[1]
            return AttackProbeResult(
                request = request,
                lookRayHit = look.toProbeRayHit(),
                centerRayHit = center.toProbeRayHit(),
                usedFallback = false,
                epochGen = request.epochGen,
                profile = request.profile,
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
