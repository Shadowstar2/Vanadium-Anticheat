package dev.vanadium.check.combat

import dev.vanadium.chromoly.WorldAabb
import org.bukkit.World
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

/**
 * Minimal main-thread collector for solid occluding block collision boxes along
 * the attacker-to-target bounding corridor.
 *
 * Only collects opaque, solid, non-passable blocks with non-empty collision shapes
 * so fences, glass panes, doors, carpets, and tall grass do not cause false positives.
 */
object OccluderCollector {
    fun collectAlongCorridor(
        world: World,
        eyeX: Double,
        eyeY: Double,
        eyeZ: Double,
        targetBox: WorldAabb,
        margin: Double,
        maxOccluders: Int,
    ): List<WorldAabb> {
        if (maxOccluders <= 0) return emptyList()

        val minX = floor(min(eyeX, targetBox.minX) - margin).toInt()
        val maxX = ceil(max(eyeX, targetBox.maxX) + margin).toInt()
        val minY = floor(min(eyeY, targetBox.minY) - margin).toInt().coerceAtLeast(world.minHeight)
        val maxY = ceil(max(eyeY, targetBox.maxY) + margin).toInt().coerceAtMost(world.maxHeight - 1)
        val minZ = floor(min(eyeZ, targetBox.minZ) - margin).toInt()
        val maxZ = ceil(max(eyeZ, targetBox.maxZ) + margin).toInt()

        val result = ArrayList<WorldAabb>(min(maxOccluders, 16))
        var nextId = WorldAabb.OCCLUDER_ID_BASE

        for (x in minX..maxX) {
            for (y in minY..maxY) {
                for (z in minZ..maxZ) {
                    if (result.size >= maxOccluders) return result
                    if (!world.isChunkLoaded(x shr 4, z shr 4)) continue

                    val block = world.getBlockAt(x, y, z)
                    val type = block.type
                    if (!type.isSolid || !type.isOccluding || block.isPassable) continue

                    val shape = block.collisionShape
                    for (bb in shape.boundingBoxes) {
                        if (result.size >= maxOccluders) return result
                        result.add(
                            WorldAabb(
                                minX = x + bb.minX,
                                minY = y + bb.minY,
                                minZ = z + bb.minZ,
                                maxX = x + bb.maxX,
                                maxY = y + bb.maxY,
                                maxZ = z + bb.maxZ,
                                targetId = nextId++,
                            ),
                        )
                    }
                }
            }
        }
        return result
    }
}
