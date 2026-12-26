package dev.vanadium.config

import dev.vanadium.profile.ClientProfileFlags
import dev.vanadium.profile.ClientProfileMultipliers
import dev.vanadium.profile.ProfileTolerance
import org.bukkit.configuration.ConfigurationSection
import java.util.SortedMap
import java.util.TreeMap
import java.util.UUID

/**
 * Hot-reloadable alert formatting and throttling settings.
 */
data class AlertsConfig(
    val prefix: String = DEFAULT_PREFIX,
    val format: String = DEFAULT_FORMAT,
    val logToConsole: Boolean = true,
    val cooldownMs: Long = 250L,
) {
    fun validate() {
        require(prefix.isNotBlank()) { "alerts.prefix must not be blank" }
        require(format.isNotBlank()) { "alerts.format must not be blank" }
        require(cooldownMs in 0L..60_000L) { "alerts.cooldown-ms must be between 0 and 60000 (got $cooldownMs)" }
    }

    companion object {
        const val DEFAULT_PREFIX: String =
            "<dark_gray>[</dark_gray><gradient:#38bdf8:#818cf8><b>Vanadium</b></gradient><dark_gray>]</dark_gray>"
        const val DEFAULT_FORMAT: String =
            "{prefix} <white>{player}</white> <dark_gray>failed</dark_gray> <aqua>{check}</aqua> " +
                "<dark_gray>(</dark_gray><yellow>{vl}/{max_vl}</yellow><dark_gray>)</dark_gray> " +
                "<gray>{detail}</gray> <dark_gray>[{profile}]</dark_gray>"
    }
}

/**
 * Punishment provider mode.
 */
enum class PunishmentProviderMode {
    AUTO,
    LITEBANS,
    CONSOLE,
    ;

    companion object {
        fun parse(raw: String?): PunishmentProviderMode = when (raw?.trim()?.lowercase()) {
            "litebans" -> LITEBANS
            "console" -> CONSOLE
            else -> AUTO
        }
    }
}

/**
 * Hot-reloadable global punishment execution settings.
 */
data class PunishmentsConfig(
    val provider: PunishmentProviderMode = PunishmentProviderMode.AUTO,
    val enabled: Boolean = true,
)

/**
 * Hot-reloadable settings controlling how Vanadium batches raycasts through Chromoly.
 */
data class ChromolyBridgeConfig(
    val maxAttacksPerTick: Int = 128,
    val occluderSearchMargin: Double = 0.5,
    val maxOccludersPerAttack: Int = 64,
    val allowKotlinFallback: Boolean = true,
) {
    fun validate() {
        require(maxAttacksPerTick in 1..2048) {
            "chromoly.max-attacks-per-tick must be between 1 and 2048 (got $maxAttacksPerTick)"
        }
        require(occluderSearchMargin in 0.0..4.0) {
            "chromoly.occluder-search-margin must be between 0.0 and 4.0 (got $occluderSearchMargin)"
        }
        require(maxOccludersPerAttack in 0..512) {
            "chromoly.max-occluders-per-attack must be between 0 and 512 (got $maxOccludersPerAttack)"
        }
    }
}

/**
 * Hot-reloadable Eaglercraft / legacy client profile detection & override settings.
 */
data class ClientProfileConfig(
    val eaglerBrandTokens: List<String> = listOf("eaglercraft", "eagler"),
    val detectViaVersion: Boolean = true,
    val multipliers: ClientProfileMultipliers = ClientProfileMultipliers(),
    val uuidOverrides: Map<UUID, Int> = emptyMap(),
    val nameOverrides: Map<String, Int> = emptyMap(),
) {
    fun validate() {
        multipliers.validate()
    }

    /** Looks up an explicit config override by UUID first, then lowercase username. */
    fun findOverride(uuid: UUID, name: String): Int? =
        uuidOverrides[uuid] ?: nameOverrides[name.lowercase()]
}

/**
 * Per-check buffer, VL decay, and punishment ladder configuration.
 */
data class CheckSettings(
    val id: String,
    val enabled: Boolean = true,
    val maxVl: Int = 20,
    val bufferThreshold: Double = 3.0,
    val bufferIncrement: Double = 1.0,
    val bufferDecay: Double = 0.35,
    val vlDecayIntervalSeconds: Long = 30L,
    val vlDecayAmount: Int = 1,
    val punishments: SortedMap<Int, List<String>> = TreeMap(),
) {
    val vlDecayIntervalMs: Long
        get() = vlDecayIntervalSeconds * 1000L

    fun validate() {
        require(maxVl in 1..1000) { "checks.$id.max-vl must be between 1 and 1000 (got $maxVl)" }
        require(bufferThreshold in 0.0..100.0) {
            "checks.$id.buffer-threshold must be between 0.0 and 100.0 (got $bufferThreshold)"
        }
        require(bufferIncrement > 0.0 && bufferIncrement <= 100.0) {
            "checks.$id.buffer-increment must be in (0.0, 100.0] (got $bufferIncrement)"
        }
        require(bufferDecay in 0.0..100.0) {
            "checks.$id.buffer-decay must be between 0.0 and 100.0 (got $bufferDecay)"
        }
        require(vlDecayIntervalSeconds in 0L..86_400L) {
            "checks.$id.vl-decay-interval-seconds must be between 0 and 86400 (got $vlDecayIntervalSeconds)"
        }
        require(vlDecayAmount in 0..100) {
            "checks.$id.vl-decay-amount must be between 0 and 100 (got $vlDecayAmount)"
        }
        for ((vl, cmds) in punishments) {
            require(vl >= 1) { "checks.$id.punishments key must be >= 1 (got $vl)" }
            require(cmds.all { it.isNotBlank() }) { "checks.$id.punishments[$vl] contains a blank command" }
        }
    }
}

/**
 * Specific parameters for the Reach check.
 */
data class ReachCheckConfig(
    val base: CheckSettings = CheckSettings(id = "reach", maxVl = 20, bufferThreshold = 3.0, bufferDecay = 0.35),
    val baseTolerance: Double = 0.25,
    val pingTolerancePer100ms: Double = 0.12,
    val pingToleranceCap: Double = 0.45,
) {
    fun validate() {
        base.validate()
        require(baseTolerance in 0.0..3.0) { "checks.reach.base-tolerance must be in [0.0, 3.0]" }
        require(pingTolerancePer100ms in 0.0..1.0) { "checks.reach.ping-tolerance-per-100ms must be in [0.0, 1.0]" }
        require(pingToleranceCap in 0.0..3.0) { "checks.reach.ping-tolerance-cap must be in [0.0, 3.0]" }
    }
}

/**
 * Specific parameters for the Hitbox check.
 */
data class HitboxCheckConfig(
    val base: CheckSettings = CheckSettings(id = "hitbox", maxVl = 20, bufferThreshold = 4.0, bufferDecay = 0.45),
    val baseExpand: Double = 0.18,
    val pingExpandPer100ms: Double = 0.08,
    val pingExpandCap: Double = 0.30,
) {
    fun validate() {
        base.validate()
        require(baseExpand in 0.0..2.0) { "checks.hitbox.base-expand must be in [0.0, 2.0]" }
        require(pingExpandPer100ms in 0.0..1.0) { "checks.hitbox.ping-expand-per-100ms must be in [0.0, 1.0]" }
        require(pingExpandCap in 0.0..2.0) { "checks.hitbox.ping-expand-cap must be in [0.0, 2.0]" }
    }
}

/**
 * Specific parameters for the WallHit / through-blocks check.
 */
data class WallHitCheckConfig(
    val base: CheckSettings = CheckSettings(
        id = "wallhit",
        maxVl = 15,
        bufferThreshold = 2.0,
        bufferDecay = 0.30,
        vlDecayIntervalSeconds = 45L,
    ),
    val minOcclusionMargin: Double = 0.15,
) {
    fun validate() {
        base.validate()
        require(minOcclusionMargin in 0.0..2.0) { "checks.wallhit.min-occlusion-margin must be in [0.0, 2.0]" }
    }
}

/**
 * Specific parameters for the BadPackets sanity check.
 */
data class BadPacketsCheckConfig(
    val base: CheckSettings = CheckSettings(
        id = "badpackets",
        maxVl = 10,
        bufferThreshold = 1.0,
        bufferDecay = 0.25,
        vlDecayIntervalSeconds = 60L,
    ),
    val maxHorizontalDelta: Double = 12.0,
    val maxVerticalDelta: Double = 10.0,
    val maxAbsPitch: Double = 90.05,
    val cancelOnFlag: Boolean = false,
) {
    fun validate() {
        base.validate()
        require(maxHorizontalDelta in 1.0..256.0) { "checks.badpackets.max-horizontal-delta must be in [1.0, 256.0]" }
        require(maxVerticalDelta in 1.0..256.0) { "checks.badpackets.max-vertical-delta must be in [1.0, 256.0]" }
        require(maxAbsPitch in 90.0..95.0) { "checks.badpackets.max-abs-pitch must be in [90.0, 95.0]" }
    }
}

/**
 * Complete validated snapshot of `config.yml`.
 */
data class VanadiumConfig(
    val alerts: AlertsConfig = AlertsConfig(),
    val punishments: PunishmentsConfig = PunishmentsConfig(),
    val chromoly: ChromolyBridgeConfig = ChromolyBridgeConfig(),
    val clientProfiles: ClientProfileConfig = ClientProfileConfig(),
    val reach: ReachCheckConfig = ReachCheckConfig(),
    val hitbox: HitboxCheckConfig = HitboxCheckConfig(),
    val wallHit: WallHitCheckConfig = WallHitCheckConfig(),
    val badPackets: BadPacketsCheckConfig = BadPacketsCheckConfig(),
) {
    fun validate(): VanadiumConfig {
        alerts.validate()
        chromoly.validate()
        clientProfiles.validate()
        reach.validate()
        hitbox.validate()
        wallHit.validate()
        badPackets.validate()
        return this
    }

    fun checkSettingsById(id: String): CheckSettings? = when (id.lowercase()) {
        "reach" -> reach.base
        "hitbox" -> hitbox.base
        "wallhit" -> wallHit.base
        "badpackets" -> badPackets.base
        else -> null
    }

    fun allCheckSettings(): List<CheckSettings> = listOf(
        reach.base,
        hitbox.base,
        wallHit.base,
        badPackets.base,
    )

    companion object {
        fun fromSection(root: ConfigurationSection): VanadiumConfig {
            val alerts = AlertsConfig(
                prefix = root.getString("alerts.prefix") ?: AlertsConfig.DEFAULT_PREFIX,
                format = root.getString("alerts.format") ?: AlertsConfig.DEFAULT_FORMAT,
                logToConsole = root.getBoolean("alerts.log-to-console", true),
                cooldownMs = root.getLong("alerts.cooldown-ms", 250L),
            )

            val punishments = PunishmentsConfig(
                provider = PunishmentProviderMode.parse(root.getString("punishments.provider")),
                enabled = root.getBoolean("punishments.enabled", true),
            )

            val chromoly = ChromolyBridgeConfig(
                maxAttacksPerTick = root.getInt("chromoly.max-attacks-per-tick", 128),
                occluderSearchMargin = root.getDouble("chromoly.occluder-search-margin", 0.5),
                maxOccludersPerAttack = root.getInt("chromoly.max-occluders-per-attack", 64),
                allowKotlinFallback = root.getBoolean("chromoly.allow-kotlin-fallback", true),
            )

            val clientProfiles = parseClientProfiles(root.getConfigurationSection("client-profiles"))

            val reachDefault = ReachCheckConfig()
            val reachBase = parseCheckSettings(root.getConfigurationSection("checks.reach"), reachDefault.base)
            val reach = ReachCheckConfig(
                base = reachBase,
                baseTolerance = root.getDouble("checks.reach.base-tolerance", reachDefault.baseTolerance),
                pingTolerancePer100ms = root.getDouble(
                    "checks.reach.ping-tolerance-per-100ms",
                    reachDefault.pingTolerancePer100ms,
                ),
                pingToleranceCap = root.getDouble("checks.reach.ping-tolerance-cap", reachDefault.pingToleranceCap),
            )

            val hitboxDefault = HitboxCheckConfig()
            val hitboxBase = parseCheckSettings(root.getConfigurationSection("checks.hitbox"), hitboxDefault.base)
            val hitbox = HitboxCheckConfig(
                base = hitboxBase,
                baseExpand = root.getDouble("checks.hitbox.base-expand", hitboxDefault.baseExpand),
                pingExpandPer100ms = root.getDouble(
                    "checks.hitbox.ping-expand-per-100ms",
                    hitboxDefault.pingExpandPer100ms,
                ),
                pingExpandCap = root.getDouble("checks.hitbox.ping-expand-cap", hitboxDefault.pingExpandCap),
            )

            val wallHitDefault = WallHitCheckConfig()
            val wallHitBase = parseCheckSettings(root.getConfigurationSection("checks.wallhit"), wallHitDefault.base)
            val wallHit = WallHitCheckConfig(
                base = wallHitBase,
                minOcclusionMargin = root.getDouble(
                    "checks.wallhit.min-occlusion-margin",
                    wallHitDefault.minOcclusionMargin,
                ),
            )

            val badPacketsDefault = BadPacketsCheckConfig()
            val badPacketsBase = parseCheckSettings(
                root.getConfigurationSection("checks.badpackets"),
                badPacketsDefault.base,
            )
            val badPackets = BadPacketsCheckConfig(
                base = badPacketsBase,
                maxHorizontalDelta = root.getDouble(
                    "checks.badpackets.max-horizontal-delta",
                    badPacketsDefault.maxHorizontalDelta,
                ),
                maxVerticalDelta = root.getDouble(
                    "checks.badpackets.max-vertical-delta",
                    badPacketsDefault.maxVerticalDelta,
                ),
                maxAbsPitch = root.getDouble("checks.badpackets.max-abs-pitch", badPacketsDefault.maxAbsPitch),
                cancelOnFlag = root.getBoolean("checks.badpackets.cancel-on-flag", badPacketsDefault.cancelOnFlag),
            )

            return VanadiumConfig(
                alerts = alerts,
                punishments = punishments,
                chromoly = chromoly,
                clientProfiles = clientProfiles,
                reach = reach,
                hitbox = hitbox,
                wallHit = wallHit,
                badPackets = badPackets,
            ).validate()
        }

        private fun parseClientProfiles(section: ConfigurationSection?): ClientProfileConfig {
            if (section == null) return ClientProfileConfig()
            val defaults = ClientProfileMultipliers()
            val tokens = section.getStringList("eagler-brand-tokens").ifEmpty { listOf("eaglercraft", "eagler") }
            val detectVia = section.getBoolean("detect-via-version", true)

            val multSection = section.getConfigurationSection("multipliers")
            val multipliers = ClientProfileMultipliers(
                eagler = parseTolerance(multSection?.getConfigurationSection("eagler"), defaults.eagler),
                legacy18 = parseTolerance(multSection?.getConfigurationSection("legacy-1-8"), defaults.legacy18),
                legacy112 = parseTolerance(multSection?.getConfigurationSection("legacy-1-12"), defaults.legacy112),
            )

            val uuidOverrides = LinkedHashMap<UUID, Int>()
            val nameOverrides = LinkedHashMap<String, Int>()
            val ovSection = section.getConfigurationSection("overrides")
            if (ovSection != null) {
                for (key in ovSection.getKeys(false)) {
                    val rawFlags = ovSection.getStringList(key)
                    var mask = ClientProfileFlags.NONE
                    for (flagName in rawFlags) {
                        val parsed = ClientProfileFlags.parse(flagName)
                            ?: throw IllegalArgumentException(
                                "Unknown ClientProfile flag '$flagName' in client-profiles.overrides.$key",
                            )
                        mask = mask or parsed
                    }
                    val parsedUuid = runCatching { UUID.fromString(key) }.getOrNull()
                    if (parsedUuid != null) {
                        uuidOverrides[parsedUuid] = mask
                    } else {
                        nameOverrides[key.lowercase()] = mask
                    }
                }
            }

            return ClientProfileConfig(
                eaglerBrandTokens = tokens,
                detectViaVersion = detectVia,
                multipliers = multipliers,
                uuidOverrides = uuidOverrides,
                nameOverrides = nameOverrides,
            )
        }

        private fun parseTolerance(section: ConfigurationSection?, fallback: ProfileTolerance): ProfileTolerance {
            if (section == null) return fallback
            return ProfileTolerance(
                combatBufferMultiplier = section.getDouble("combat-buffer", fallback.combatBufferMultiplier),
                movementBufferMultiplier = section.getDouble("movement-buffer", fallback.movementBufferMultiplier),
                hitboxExpand = section.getDouble("hitbox-expand", fallback.hitboxExpand),
                reachTolerance = section.getDouble("reach-tolerance", fallback.reachTolerance),
            )
        }

        private fun parseCheckSettings(section: ConfigurationSection?, fallback: CheckSettings): CheckSettings {
            if (section == null) return fallback
            val punishments = TreeMap<Int, List<String>>()
            val punishSection = section.getConfigurationSection("punishments")
            if (punishSection != null) {
                for (key in punishSection.getKeys(false)) {
                    val vl = key.toIntOrNull()
                        ?: throw IllegalArgumentException(
                            "Invalid VL threshold '$key' in checks.${fallback.id}.punishments (must be an integer)",
                        )
                    val cmds = punishSection.getStringList(key).filter { it.isNotBlank() }
                    if (cmds.isNotEmpty()) {
                        punishments[vl] = cmds
                    }
                }
            }

            return CheckSettings(
                id = fallback.id,
                enabled = section.getBoolean("enabled", fallback.enabled),
                maxVl = section.getInt("max-vl", fallback.maxVl),
                bufferThreshold = section.getDouble("buffer-threshold", fallback.bufferThreshold),
                bufferIncrement = section.getDouble("buffer-increment", fallback.bufferIncrement),
                bufferDecay = section.getDouble("buffer-decay", fallback.bufferDecay),
                vlDecayIntervalSeconds = section.getLong("vl-decay-interval-seconds", fallback.vlDecayIntervalSeconds),
                vlDecayAmount = section.getInt("vl-decay-amount", fallback.vlDecayAmount),
                punishments = punishments,
            )
        }
    }
}

/** Outcome returned by `/vanadium reload`. */
data class ReloadResult(
    val success: Boolean,
    val error: String? = null,
)
