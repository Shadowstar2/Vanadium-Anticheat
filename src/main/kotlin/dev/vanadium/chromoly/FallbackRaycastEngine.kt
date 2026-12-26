package dev.vanadium.chromoly

import dev.chromoly.compute.BlockFace
import kotlin.math.sqrt

/**
 * Pure Kotlin slab ray-AABB intersection matching Chromoly Rust's `raycast_dynamic_entities_single`.
 *
 * Used strictly as a safety fallback when Chromoly's off-heap slab/ring is temporarily saturated
 * (and `chromoly.allow-kotlin-fallback: true`), and for deterministic JVM unit tests.
 */
object FallbackRaycastEngine {
    private const val DOUBLE_EPSILON: Double = 2.220446049250313E-16

    fun trace(
        originX: Double,
        originY: Double,
        originZ: Double,
        dirX: Double,
        dirY: Double,
        dirZ: Double,
        maxDistance: Double,
        boxes: List<WorldAabb>,
    ): ProbeRayHit {
        if (!maxDistance.isFinite() || maxDistance <= 0.0) return ProbeRayHit.MISS
        if (!originX.isFinite() || !originY.isFinite() || !originZ.isFinite()) return ProbeRayHit.MISS

        val lenSq = dirX * dirX + dirY * dirY + dirZ * dirZ
        if (!lenSq.isFinite() || lenSq <= DOUBLE_EPSILON) return ProbeRayHit.MISS

        val invLen = 1.0 / sqrt(lenSq)
        val ndx = dirX * invLen
        val ndy = dirY * invLen
        val ndz = dirZ * invLen

        var bestT = maxDistance
        var bestTarget = -1
        var bestFace = BlockFace.NONE

        for (box in boxes) {
            var tMin = 0.0
            var tMax = bestT
            var hitFace = BlockFace.NONE

            // X slab
            if (ndx == 0.0) {
                if (originX < box.minX || originX > box.maxX) continue
            } else {
                val inv = 1.0 / ndx
                val t1 = (box.minX - originX) * inv
                val t2 = (box.maxX - originX) * inv
                val near: Double
                val far: Double
                val face: BlockFace
                if (t1 <= t2) {
                    near = t1; far = t2; face = BlockFace.WEST
                } else {
                    near = t2; far = t1; face = BlockFace.EAST
                }
                if (near > tMin) {
                    tMin = near; hitFace = face
                }
                if (far < tMax) tMax = far
                if (tMin > tMax) continue
            }

            // Y slab
            if (ndy == 0.0) {
                if (originY < box.minY || originY > box.maxY) continue
            } else {
                val inv = 1.0 / ndy
                val t1 = (box.minY - originY) * inv
                val t2 = (box.maxY - originY) * inv
                val near: Double
                val far: Double
                val face: BlockFace
                if (t1 <= t2) {
                    near = t1; far = t2; face = BlockFace.DOWN
                } else {
                    near = t2; far = t1; face = BlockFace.UP
                }
                if (near > tMin) {
                    tMin = near; hitFace = face
                }
                if (far < tMax) tMax = far
                if (tMin > tMax) continue
            }

            // Z slab
            if (ndz == 0.0) {
                if (originZ < box.minZ || originZ > box.maxZ) continue
            } else {
                val inv = 1.0 / ndz
                val t1 = (box.minZ - originZ) * inv
                val t2 = (box.maxZ - originZ) * inv
                val near: Double
                val far: Double
                val face: BlockFace
                if (t1 <= t2) {
                    near = t1; far = t2; face = BlockFace.NORTH
                } else {
                    near = t2; far = t1; face = BlockFace.SOUTH
                }
                if (near > tMin) {
                    tMin = near; hitFace = face
                }
                if (far < tMax) tMax = far
                if (tMin > tMax) continue
            }

            if (tMax >= 0.0 && tMin >= 0.0 && tMin <= bestT) {
                if (bestTarget == -1 || tMin < bestT) {
                    bestT = tMin
                    bestTarget = box.targetId
                    bestFace = hitFace
                }
            }
        }

        if (bestTarget < 0) return ProbeRayHit.MISS
        return ProbeRayHit(
            hit = true,
            targetId = bestTarget,
            distance = bestT,
            hitX = originX + ndx * bestT,
            hitY = originY + ndy * bestT,
            hitZ = originZ + ndz * bestT,
            face = bestFace,
        )
    }

    fun evaluateProbe(request: AttackProbeRequest): AttackProbeResult {
        val boxes = ArrayList<WorldAabb>(1 + request.occluders.size)
        boxes.add(request.targetExpandedBox)
        boxes.addAll(request.occluders)

        val lookHit = trace(
            originX = request.eyeX,
            originY = request.eyeY,
            originZ = request.eyeZ,
            dirX = request.lookDirX,
            dirY = request.lookDirY,
            dirZ = request.lookDirZ,
            maxDistance = request.probeMaxDistance,
            boxes = boxes,
        )

        val cx = request.targetRawBox.centerX - request.eyeX
        val cy = request.targetRawBox.centerY - request.eyeY
        val cz = request.targetRawBox.centerZ - request.eyeZ
        val centerHit = trace(
            originX = request.eyeX,
            originY = request.eyeY,
            originZ = request.eyeZ,
            dirX = cx,
            dirY = cy,
            dirZ = cz,
            maxDistance = request.probeMaxDistance,
            boxes = boxes,
        )

        return AttackProbeResult(
            request = request,
            lookRayHit = lookHit,
            centerRayHit = centerHit,
            usedFallback = true,
        )
    }
}
