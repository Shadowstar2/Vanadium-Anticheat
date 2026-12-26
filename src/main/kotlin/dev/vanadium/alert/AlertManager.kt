package dev.vanadium.alert

import dev.vanadium.config.AlertsConfig
import dev.vanadium.violation.ViolationEvent
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.minimessage.MiniMessage
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer
import org.bukkit.Server
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.logging.Logger

/**
 * Formats and delivers MiniMessage violation alerts to staff holding `vanadium.alerts`
 * and optionally to the server console.
 */
class AlertManager(
    @Volatile private var config: AlertsConfig,
    private val server: Server,
    private val logger: Logger = Logger.getLogger("Vanadium"),
) {
    private val miniMessage: MiniMessage = MiniMessage.miniMessage()
    private val plainSerializer: PlainTextComponentSerializer = PlainTextComponentSerializer.plainText()

    /** Players who explicitly muted their own alerts via `/vanadium alerts`. */
    private val mutedStaff = ConcurrentHashMap.newKeySet<UUID>()

    fun updateConfig(newConfig: AlertsConfig) {
        config = newConfig
    }

    /** Toggles alerts for [uuid]. Returns `true` if alerts are now enabled for the player. */
    fun toggleAlerts(uuid: UUID): Boolean {
        return if (mutedStaff.remove(uuid)) {
            true
        } else {
            mutedStaff.add(uuid)
            false
        }
    }

    fun isReceivingAlerts(uuid: UUID): Boolean = uuid !in mutedStaff

    fun onQuit(uuid: UUID) {
        mutedStaff.remove(uuid)
    }

    fun render(event: ViolationEvent): Component {
        val raw = config.format
            .replace("{prefix}", config.prefix)
            .replace("{player}", escapeMiniMessage(event.playerName))
            .replace("{check}", escapeMiniMessage(event.checkDisplayName))
            .replace("{category}", escapeMiniMessage(event.category.displayName))
            .replace("{vl}", event.vl.toString())
            .replace("{max_vl}", event.maxVl.toString())
            .replace("{buffer}", "%.2f".format(event.buffer))
            .replace("{detail}", escapeMiniMessage(event.detail))
            .replace("{profile}", escapeMiniMessage(event.profile.shortLabel()))
        return miniMessage.deserialize(raw)
    }

    fun formatMessage(body: String): Component =
        miniMessage.deserialize("${config.prefix} $body")

    fun dispatch(event: ViolationEvent) {
        val component = render(event)
        for (player in server.onlinePlayers) {
            if (!player.hasPermission(PERM_ALERTS)) continue
            if (player.uniqueId in mutedStaff) continue
            player.sendMessage(component)
        }
        if (config.logToConsole) {
            logger.info(plainSerializer.serialize(component))
        }
    }

    companion object {
        const val PERM_ALERTS: String = "vanadium.alerts"
        const val PERM_ADMIN: String = "vanadium.admin"

        private fun escapeMiniMessage(input: String): String =
            input.replace("<", "\\<").replace(">", "\\>")
    }
}
