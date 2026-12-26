package dev.vanadium.profile

import dev.vanadium.config.ClientProfileConfig
import org.bukkit.entity.Player
import java.nio.charset.StandardCharsets
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.logging.Logger

/**
 * Tracks per-player [ClientProfile] bitflags across join, brand channel updates,
 * optional ViaVersion protocol lookups, and hot-reloadable config overrides.
 */
class ClientProfileTracker(
    @Volatile private var config: ClientProfileConfig,
    private val logger: Logger = Logger.getLogger("Vanadium"),
) {
    private val profiles = ConcurrentHashMap<UUID, ClientProfile>()

    /** Runtime override map modified via `/vanadium profile` without touching disk config. */
    private val sessionOverrides = ConcurrentHashMap<UUID, Int>()

    /** Updates the tracker config (called on `/vanadium reload`) and refreshes active overrides. */
    fun updateConfig(newConfig: ClientProfileConfig, onlinePlayers: Collection<Player>) {
        config = newConfig
        for (player in onlinePlayers) {
            refresh(player)
        }
    }

    /** Initializes and returns a player's [ClientProfile] when they join. */
    fun onJoin(player: Player): ClientProfile {
        val profile = evaluate(player, existingBrand = readClientBrandSafe(player))
        profiles[player.uniqueId] = profile
        return profile
    }

    /** Re-evaluates an online player's profile (e.g. after brand packet or reload). */
    fun refresh(player: Player): ClientProfile {
        val existing = profiles[player.uniqueId]
        val brand = readClientBrandSafe(player) ?: existing?.brand
        val profile = evaluate(player, existingBrand = brand)
        profiles[player.uniqueId] = profile
        return profile
    }

    /**
     * Handles raw `minecraft:brand` / `MC|Brand` plugin messaging bytes and updates
     * [ClientProfileFlags.CLIENT_EAGLER] if any configured brand token matches.
     */
    fun onBrandMessage(player: Player, message: ByteArray): ClientProfile {
        val brand = decodeBrandPayload(message)
        val profile = evaluate(player, existingBrand = brand)
        profiles[player.uniqueId] = profile
        return profile
    }

    /** Explicitly overrides a player's flags for the current session. */
    fun setSessionOverride(uuid: UUID, flags: Int, playerName: String? = null): ClientProfile {
        val masked = flags and ClientProfileFlags.ALL_KNOWN_MASK
        sessionOverrides[uuid] = masked
        val current = profiles[uuid] ?: ClientProfile.DEFAULT
        val updated = current.copy(bits = masked, isOverride = true)
        profiles[uuid] = updated
        if (playerName != null) {
            logger.fine("Set ClientProfile override for $playerName ($uuid) -> ${updated.shortLabel()}")
        }
        return updated
    }

    /** Clears a session override and re-evaluates from brand/protocol/config if online. */
    fun clearSessionOverride(uuid: UUID, player: Player? = null): ClientProfile {
        sessionOverrides.remove(uuid)
        return if (player != null) {
            refresh(player)
        } else {
            val cleared = (profiles[uuid] ?: ClientProfile.DEFAULT).copy(
                bits = ClientProfileFlags.NONE,
                isOverride = false,
            )
            profiles[uuid] = cleared
            cleared
        }
    }

    /** Removes a player's cached profile on quit. */
    fun onQuit(uuid: UUID) {
        profiles.remove(uuid)
    }

    /** Returns the cached [ClientProfile] for [uuid], or [ClientProfile.DEFAULT]. */
    fun getProfile(uuid: UUID): ClientProfile = profiles[uuid] ?: ClientProfile.DEFAULT

    /** Returns effective tolerance multipliers for [uuid]. */
    fun getTolerance(uuid: UUID): ProfileTolerance =
        config.multipliers.resolve(getProfile(uuid))

    /** Snapshot count of currently tracked online players. */
    fun trackedCount(): Int = profiles.size

    /** Counts how many tracked online players have a specific [flag] bit set. */
    fun countWithFlag(flag: Int): Int =
        profiles.values.count { (it.bits and flag) != 0 }

    private fun evaluate(player: Player, existingBrand: String?): ClientProfile {
        val uuid = player.uniqueId
        val proto = if (config.detectViaVersion) readViaVersionProtocol(uuid) else null

        // Priority 1: live session override (/vanadium profile)
        sessionOverrides[uuid]?.let { overrideBits ->
            return ClientProfile(
                bits = overrideBits and ClientProfileFlags.ALL_KNOWN_MASK,
                brand = existingBrand,
                protocolVersion = proto,
                isOverride = true,
            )
        }

        // Priority 2: explicit config override by UUID or lowercase username
        config.findOverride(uuid, player.name)?.let { overrideBits ->
            return ClientProfile(
                bits = overrideBits and ClientProfileFlags.ALL_KNOWN_MASK,
                brand = existingBrand,
                protocolVersion = proto,
                isOverride = true,
            )
        }

        // Priority 3: automatic detection from brand string and optional ViaVersion protocol
        var bits = ClientProfileFlags.NONE
        if (existingBrand != null && matchesEaglerBrand(existingBrand, config.eaglerBrandTokens)) {
            bits = bits or ClientProfileFlags.CLIENT_EAGLER
        }
        if (proto != null) {
            bits = bits or ClientProfile.legacyFlagForProtocol(proto)
        }

        return ClientProfile(
            bits = bits,
            brand = existingBrand,
            protocolVersion = proto,
            isOverride = false,
        )
    }

    private fun readClientBrandSafe(player: Player): String? = runCatching {
        player.clientBrandName
    }.getOrNull()

    /**
     * Reflection-safe optional lookup against ViaVersion (`com.viaversion.viaversion.api.Via`).
     * Returns `null` when ViaVersion is not installed or lookup fails.
     */
    private fun readViaVersionProtocol(uuid: UUID): Int? {
        if (!viaVersionResolved) {
            viaVersionResolved = true
            viaApiMethod = runCatching {
                val viaClass = Class.forName("com.viaversion.viaversion.api.Via")
                val api = viaClass.getMethod("getAPI").invoke(null) ?: return@runCatching null
                val method = api.javaClass.getMethod("getPlayerVersion", UUID::class.java)
                viaApiInstance = api
                method
            }.getOrNull()
        }
        val instance = viaApiInstance ?: return null
        val method = viaApiMethod ?: return null
        return runCatching {
            (method.invoke(instance, uuid) as? Number)?.toInt()
        }.getOrNull()
    }

    companion object {
        const val MODERN_BRAND_CHANNEL: String = "minecraft:brand"
        const val LEGACY_BRAND_CHANNEL: String = "MC|Brand"

        @Volatile
        private var viaVersionResolved: Boolean = false
        private var viaApiInstance: Any? = null
        private var viaApiMethod: java.lang.reflect.Method? = null

        fun matchesEaglerBrand(brand: String, tokens: List<String>): Boolean {
            val lower = brand.lowercase()
            return tokens.any { token -> token.isNotEmpty() && lower.contains(token.lowercase()) }
        }

        /**
         * Decodes a Minecraft VarInt-length-prefixed brand payload into a trimmed UTF-8 string.
         * Falls back to raw UTF-8 decoding if the payload is not VarInt-prefixed.
         */
        fun decodeBrandPayload(bytes: ByteArray): String? {
            if (bytes.isEmpty()) return null
            var idx = 0
            var numRead = 0
            var length = 0
            var validVarInt = true
            while (idx < bytes.size) {
                val read = bytes[idx].toInt()
                length = length or ((read and 0x7F) shl (7 * numRead))
                numRead++
                idx++
                if (numRead > 5) {
                    validVarInt = false
                    break
                }
                if ((read and 0x80) == 0) break
            }

            val start: Int
            val count: Int
            if (validVarInt && length in 1..(bytes.size - idx)) {
                start = idx
                count = length
            } else {
                start = 0
                count = bytes.size
            }
            return String(bytes, start, count, StandardCharsets.UTF_8)
                .trim { it <= ' ' || it == '\u0000' }
                .takeIf { it.isNotEmpty() }
        }
    }
}
