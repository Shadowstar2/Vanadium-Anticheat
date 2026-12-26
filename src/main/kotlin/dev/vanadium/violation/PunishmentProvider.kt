package dev.vanadium.violation

import dev.vanadium.profile.ClientProfile
import org.bukkit.Bukkit
import org.bukkit.Server
import java.util.UUID
import java.util.logging.Logger

/**
 * Context passed to a [PunishmentProvider] when a VL punishment threshold triggers.
 */
data class PunishmentContext(
    val playerUuid: UUID,
    val playerName: String,
    val checkId: String,
    val vl: Int,
    val maxVl: Int,
    val detail: String,
    val profile: ClientProfile,
) {
    /** Substitutes standard Vanadium placeholders inside a configured punishment command. */
    fun formatCommand(template: String): String = template
        .replace("{player}", playerName)
        .replace("{uuid}", playerUuid.toString())
        .replace("{check}", checkId)
        .replace("{vl}", vl.toString())
        .replace("{max_vl}", maxVl.toString())
        .replace("{detail}", detail)
        .replace("{profile}", profile.shortLabel())
}

/**
 * Strategy interface for executing punishments triggered by [ViolationPipeline].
 */
interface PunishmentProvider {
    /** Human-readable provider name shown in `/vanadium status`. */
    val name: String

    /** Returns `true` when this provider is ready to dispatch commands. */
    fun isAvailable(): Boolean

    /**
     * Executes a single configured punishment command template for [context].
     * Must be invoked on Paper's main tick thread.
     */
    fun execute(context: PunishmentContext, commandTemplate: String): Boolean
}

/**
 * Default punishment provider that dispatches commands via the Bukkit console sender.
 */
class ConsoleCommandPunishmentProvider(
    private val commandDispatcher: (String) -> Boolean = { cmd ->
        Bukkit.dispatchCommand(Bukkit.getConsoleSender(), cmd)
    },
    private val logger: Logger = Logger.getLogger("Vanadium"),
) : PunishmentProvider {
    override val name: String = "Console"

    override fun isAvailable(): Boolean = true

    override fun execute(context: PunishmentContext, commandTemplate: String): Boolean {
        val formatted = context.formatCommand(commandTemplate).trimStart('/')
        if (formatted.isBlank()) return false
        return try {
            val ok = commandDispatcher(formatted)
            if (!ok) {
                logger.warning("Console punishment command returned false: /$formatted")
            }
            ok
        } catch (t: Throwable) {
            logger.warning("Failed to dispatch punishment command '/$formatted': ${t.message}")
            false
        }
    }
}

/**
 * Optional soft-depend hook for LiteBans.
 *
 * Uses reflection against `litebans.api.Database` when present so Vanadium requires
 * zero compile-time dependency on LiteBans. Routes standard moderation verbs
 * (`ban`, `tempban`, `kick`, `mute`, `warn`) to `litebans:<verb>` and falls back
 * cleanly to [delegate] for any other command or if LiteBans is disabled.
 */
class LiteBansPunishmentProvider(
    private val availabilityCheck: () -> Boolean,
    private val delegate: PunishmentProvider,
    private val commandDispatcher: (String) -> Boolean = { cmd ->
        Bukkit.dispatchCommand(Bukkit.getConsoleSender(), cmd)
    },
    private val logger: Logger = Logger.getLogger("Vanadium"),
) : PunishmentProvider {
    override val name: String = "LiteBans"

    override fun isAvailable(): Boolean = availabilityCheck()

    override fun execute(context: PunishmentContext, commandTemplate: String): Boolean {
        if (!isAvailable()) {
            return delegate.execute(context, commandTemplate)
        }

        val formatted = context.formatCommand(commandTemplate).trimStart('/')
        if (formatted.isBlank()) return false

        val normalized = namespaceLiteBansCommand(formatted)
        return try {
            val ok = commandDispatcher(normalized)
            if (!ok && normalized != formatted) {
                logger.fine("LiteBans command '/$normalized' returned false; retrying '/$formatted'.")
                commandDispatcher(formatted)
            } else {
                ok
            }
        } catch (t: Throwable) {
            logger.warning("LiteBans dispatch failed for '/$normalized' (${t.message}); falling back to console.")
            delegate.execute(context, commandTemplate)
        }
    }

    /**
     * Reflection-safe query checking whether [uuid] currently has an active LiteBans ban.
     * Returns `null` if LiteBans API is unavailable.
     */
    fun isPlayerBanned(uuid: UUID): Boolean? {
        if (!isAvailable()) return null
        return runCatching {
            val dbClass = Class.forName("litebans.api.Database")
            val instance = dbClass.getMethod("get").invoke(null) ?: return@runCatching null
            val method = instance.javaClass.getMethod(
                "isPlayerBanned",
                UUID::class.java,
                String::class.java,
            )
            method.invoke(instance, uuid, null) as? Boolean
        }.getOrNull()
    }

    companion object {
        private val LITEBANS_VERBS = setOf(
            "ban",
            "tempban",
            "ipban",
            "tempipban",
            "kick",
            "mute",
            "tempmute",
            "warn",
        )

        /** Prefixes bare moderation verbs with `litebans:` when not already namespaced. */
        fun namespaceLiteBansCommand(command: String): String {
            val trimmed = command.trimStart('/')
            val spaceIdx = trimmed.indexOf(' ')
            val verb = if (spaceIdx >= 0) trimmed.substring(0, spaceIdx) else trimmed
            if (verb.contains(':')) return trimmed
            return if (verb.lowercase() in LITEBANS_VERBS) {
                "litebans:$trimmed"
            } else {
                trimmed
            }
        }

        fun forServer(server: Server, delegate: PunishmentProvider, logger: Logger): LiteBansPunishmentProvider =
            LiteBansPunishmentProvider(
                availabilityCheck = { server.pluginManager.getPlugin("LiteBans")?.isEnabled == true },
                delegate = delegate,
                commandDispatcher = { cmd -> server.dispatchCommand(server.consoleSender, cmd) },
                logger = logger,
            )
    }
}
