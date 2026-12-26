package dev.vanadium.command

import dev.vanadium.alert.AlertManager
import dev.vanadium.check.CheckRunner
import dev.vanadium.chromoly.ChromolyBridge
import dev.vanadium.config.ReloadResult
import dev.vanadium.config.VanadiumConfig
import dev.vanadium.profile.ClientProfileFlags
import dev.vanadium.profile.ClientProfileTracker
import dev.vanadium.violation.PunishmentManager
import dev.vanadium.violation.ViolationPipeline
import net.kyori.adventure.text.minimessage.MiniMessage
import org.bukkit.Bukkit
import org.bukkit.command.Command
import org.bukkit.command.CommandExecutor
import org.bukkit.command.CommandSender
import org.bukkit.command.TabCompleter
import org.bukkit.entity.Player

/**
 * `/vanadium` command handler with MiniMessage formatting and tab completion.
 *
 * Permissions:
 * - `vanadium.alerts` — `/vanadium`, `/vanadium alerts`
 * - `vanadium.admin`  — `/vanadium status|profile|check|reload`
 */
class VanadiumCommand(
    private val version: String,
    private val configProvider: () -> VanadiumConfig,
    private val alertManager: AlertManager,
    private val profileTracker: ClientProfileTracker,
    private val chromolyBridge: ChromolyBridge,
    private val punishmentManager: PunishmentManager,
    private val violationPipeline: ViolationPipeline,
    private val checkRunner: CheckRunner,
    private val toggleCheckAction: (String, Boolean) -> Boolean,
    private val reloadAction: () -> ReloadResult,
) : CommandExecutor, TabCompleter {
    private val mm = MiniMessage.miniMessage()

    override fun onCommand(
        sender: CommandSender,
        command: Command,
        label: String,
        args: Array<out String>,
    ): Boolean {
        if (!sender.hasPermission(AlertManager.PERM_ALERTS) && !sender.hasPermission(AlertManager.PERM_ADMIN)) {
            sender.sendMessage(alertManager.formatMessage("<red>You do not have permission to use this command.</red>"))
            return true
        }

        val sub = args.firstOrNull()?.lowercase() ?: "help"
        when (sub) {
            "help" -> sendHelp(sender, label)
            "alerts" -> handleAlerts(sender)
            "status" -> if (requireAdmin(sender)) handleStatus(sender)
            "reload" -> if (requireAdmin(sender)) handleReload(sender)
            "profile" -> if (requireAdmin(sender)) handleProfile(sender, args, label)
            "check" -> if (requireAdmin(sender)) handleCheck(sender, args, label)
            else -> sendHelp(sender, label)
        }
        return true
    }

    private fun requireAdmin(sender: CommandSender): Boolean {
        if (sender.hasPermission(AlertManager.PERM_ADMIN)) return true
        sender.sendMessage(alertManager.formatMessage("<red>Requires permission <white>${AlertManager.PERM_ADMIN}</white>.</red>"))
        return false
    }

    private fun sendHelp(sender: CommandSender, label: String) {
        val prefix = configProvider().alerts.prefix
        sender.sendMessage(mm.deserialize("$prefix <gray>v$version commands</gray>"))
        if (sender.hasPermission(AlertManager.PERM_ALERTS)) {
            sender.sendMessage(mm.deserialize("  <aqua>/$label alerts</aqua> <dark_gray>—</dark_gray> <gray>Toggle violation alerts</gray>"))
        }
        if (sender.hasPermission(AlertManager.PERM_ADMIN)) {
            sender.sendMessage(mm.deserialize("  <aqua>/$label status</aqua> <dark_gray>—</dark_gray> <gray>View runtime health and check summary</gray>"))
            sender.sendMessage(mm.deserialize("  <aqua>/$label profile <player> [set <flags>|clear]</aqua> <dark_gray>—</dark_gray> <gray>Inspect or override ClientProfile</gray>"))
            sender.sendMessage(mm.deserialize("  <aqua>/$label check <id> <enable|disable|status></aqua> <dark_gray>—</dark_gray> <gray>Manage a check live</gray>"))
            sender.sendMessage(mm.deserialize("  <aqua>/$label reload</aqua> <dark_gray>—</dark_gray> <gray>Hot-reload config.yml</gray>"))
        }
    }

    private fun handleAlerts(sender: CommandSender) {
        if (sender !is Player) {
            sender.sendMessage(alertManager.formatMessage("<yellow>Console alert logging is controlled via <white>alerts.log-to-console</white> in config.yml.</yellow>"))
            return
        }
        if (!sender.hasPermission(AlertManager.PERM_ALERTS)) {
            sender.sendMessage(alertManager.formatMessage("<red>Requires permission <white>${AlertManager.PERM_ALERTS}</white>.</red>"))
            return
        }
        val enabled = alertManager.toggleAlerts(sender.uniqueId)
        if (enabled) {
            sender.sendMessage(alertManager.formatMessage("<green>Violation alerts enabled.</green>"))
        } else {
            sender.sendMessage(alertManager.formatMessage("<gray>Violation alerts muted.</gray>"))
        }
    }

    private fun handleStatus(sender: CommandSender) {
        val cfg = configProvider()
        val bridgeReady = chromolyBridge.isReady()
        val bridgeColor = if (bridgeReady) "green" else "red"
        val provider = punishmentManager.activeProvider()
        val punishMode = if (cfg.punishments.enabled) "<green>Enabled</green>" else "<yellow>Alert-Only</yellow>"
        val eaglerCount = profileTracker.countWithFlag(ClientProfileFlags.CLIENT_EAGLER)
        val legacyCount = profileTracker.countWithFlag(
            ClientProfileFlags.CLIENT_LEGACY_1_8 or ClientProfileFlags.CLIENT_LEGACY_1_12,
        )

        sender.sendMessage(mm.deserialize("${cfg.alerts.prefix} <gray>Status (v$version)</gray>"))
        sender.sendMessage(
            mm.deserialize(
                "  <gray>Bridge:</gray> <$bridgeColor>${chromolyBridge.backendName()}</$bridgeColor>" +
                    " <dark_gray>·</dark_gray> <gray>Batches:</gray> <white>${checkRunner.batchesDispatched.get()}</white>" +
                    " <dark_gray>·</dark_gray> <gray>Pending:</gray> <white>${checkRunner.pendingAttackCount()}</white>" +
                    " <dark_gray>·</dark_gray> <gray>Deferred:</gray> <white>${checkRunner.backpressureDefers.get()}</white>" +
                    " <dark_gray>·</dark_gray> <gray>Dropped:</gray> <white>${checkRunner.backpressureDrops.get()}</white>",
            ),
        )
        chromolyBridge.telemetry()?.let { tel ->
            val ringColor = if (tel.isUnderPressure) "yellow" else "green"
            val usedMb = tel.residentUsedBytes / (1024.0 * 1024.0)
            val capMb = tel.residentCapBytes / (1024.0 * 1024.0)
            sender.sendMessage(
                mm.deserialize(
                    "  <gray>Rings:</gray> <$ringColor>cmd ${tel.cmdUsed}/${tel.cmdCapacity} (${"%.1f".format(tel.cmdUtilizationPct)}%, pk ${"%.1f".format(tel.cmdPeakPct)}%)</$ringColor>" +
                        " <dark_gray>·</dark_gray> <gray>cpl</gray> <white>${tel.cplUsed}/${tel.cplCapacity}</white> <gray>(${"%.1f".format(tel.cplUtilizationPct)}%)</gray>" +
                        " <dark_gray>·</dark_gray> <gray>drops:</gray> <white>${tel.chromolyFullRingDrops + tel.localBackpressureEvents}</white>",
                ),
            )
            sender.sendMessage(
                mm.deserialize(
                    "  <gray>Resident:</gray> <white>${"%.2f".format(usedMb)}/${"%.0f".format(capMb)} MB</white>" +
                        " <dark_gray>(</dark_gray><gray>rej:</gray> <white>${tel.residentRejectedAllocs}</white><dark_gray>)</dark_gray>" +
                        " <dark_gray>·</dark_gray> <gray>epoch:</gray> <white>${tel.currentEpoch}</white>" +
                        " <dark_gray>·</dark_gray> <gray>stale:</gray> <white>${tel.chromolyStaleFrames + checkRunner.staleVerdictDrops.get()}</white>",
                ),
            )
        }
        sender.sendMessage(
            mm.deserialize("  <gray>Punishments:</gray> $punishMode <dark_gray>(</dark_gray><white>${provider.name}</white><dark_gray>)</dark_gray> <dark_gray>·</dark_gray> <gray>Flags:</gray> <white>${violationPipeline.totalFlags()}</white>"),
        )
        sender.sendMessage(
            mm.deserialize("  <gray>Profiles:</gray> <white>${profileTracker.trackedCount()}</white> <gray>online</gray> <dark_gray>(</dark_gray><aqua>$eaglerCount</aqua> <gray>Eagler</gray><dark_gray>,</dark_gray> <yellow>$legacyCount</yellow> <gray>Legacy</gray><dark_gray>)</dark_gray>"),
        )
        val checksSummary = checkRunner.allChecks().joinToString(" <dark_gray>·</dark_gray> ") { check ->
            val color = if (check.settings().enabled) "green" else "red"
            "<$color>${check.displayName}</$color>"
        }
        sender.sendMessage(mm.deserialize("  <gray>Checks:</gray> $checksSummary"))
    }

    private fun handleReload(sender: CommandSender) {
        val result = reloadAction()
        if (result.success) {
            sender.sendMessage(alertManager.formatMessage("<green>Configuration reloaded successfully.</green>"))
        } else {
            sender.sendMessage(alertManager.formatMessage("<red>Reload failed:</red> <white>${result.error ?: "unknown error"}</white>"))
        }
    }

    private fun handleProfile(sender: CommandSender, args: Array<out String>, label: String) {
        if (args.size < 2) {
            sender.sendMessage(alertManager.formatMessage("<yellow>Usage: /$label profile <player> [set <flags...>|clear]</yellow>"))
            return
        }
        val target = Bukkit.getPlayerExact(args[1]) ?: Bukkit.getPlayer(args[1])
        if (target == null) {
            sender.sendMessage(alertManager.formatMessage("<red>Player not online:</red> <white>${args[1]}</white>"))
            return
        }

        if (args.size == 2) {
            val profile = profileTracker.getProfile(target.uniqueId)
            val flags = profile.flagNames().ifEmpty { listOf("NONE") }.joinToString(", ")
            val brand = profile.brand ?: "unknown"
            val proto = profile.protocolVersion?.toString() ?: "n/a"
            val tol = profileTracker.getTolerance(target.uniqueId)
            sender.sendMessage(alertManager.formatMessage("<white>${target.name}</white> <dark_gray>—</dark_gray> <aqua>${profile.shortLabel()}</aqua>"))
            sender.sendMessage(mm.deserialize("  <gray>Flags:</gray> <white>$flags</white> <dark_gray>(0x${profile.bits.toString(16)})</dark_gray>"))
            sender.sendMessage(mm.deserialize("  <gray>Brand:</gray> <white>$brand</white> <dark_gray>·</dark_gray> <gray>Proto:</gray> <white>$proto</white> <dark_gray>·</dark_gray> <gray>MoveBuf:</gray> <white>${"%.2f".format(tol.movementBufferMultiplier)}x</white> <dark_gray>·</dark_gray> <gray>CombatBuf:</gray> <white>${"%.2f".format(tol.combatBufferMultiplier)}x</white>"))
            return
        }

        when (args[2].lowercase()) {
            "clear" -> {
                val cleared = profileTracker.clearSessionOverride(target.uniqueId, target)
                sender.sendMessage(alertManager.formatMessage("<green>Cleared override for <white>${target.name}</white> -> <aqua>${cleared.shortLabel()}</aqua>.</green>"))
            }
            "set" -> {
                if (args.size < 4) {
                    sender.sendMessage(alertManager.formatMessage("<yellow>Specify flags: CLIENT_EAGLER, CLIENT_LEGACY_1_8, CLIENT_LEGACY_1_12, or NONE.</yellow>"))
                    return
                }
                var mask = ClientProfileFlags.NONE
                for (i in 3 until args.size) {
                    val parsed = ClientProfileFlags.parse(args[i])
                    if (parsed == null) {
                        sender.sendMessage(alertManager.formatMessage("<red>Unknown flag:</red> <white>${args[i]}</white>"))
                        return
                    }
                    mask = mask or parsed
                }
                val updated = profileTracker.setSessionOverride(target.uniqueId, mask, target.name)
                sender.sendMessage(alertManager.formatMessage("<green>Updated profile for <white>${target.name}</white> -> <aqua>${updated.shortLabel()}</aqua>.</green>"))
            }
            else -> sender.sendMessage(alertManager.formatMessage("<yellow>Usage: /$label profile <player> [set <flags...>|clear]</yellow>"))
        }
    }

    private fun handleCheck(sender: CommandSender, args: Array<out String>, label: String) {
        if (args.size < 2) {
            sender.sendMessage(alertManager.formatMessage("<yellow>Usage: /$label check <id> <enable|disable|status></yellow>"))
            return
        }
        val checkId = args[1].lowercase()
        val check = checkRunner.allChecks().firstOrNull { it.id.equals(checkId, ignoreCase = true) }
        if (check == null) {
            val valid = checkRunner.allChecks().joinToString(", ") { it.id }
            sender.sendMessage(alertManager.formatMessage("<red>Unknown check:</red> <white>$checkId</white> <gray>($valid)</gray>"))
            return
        }

        val action = args.getOrNull(2)?.lowercase() ?: "status"
        when (action) {
            "status" -> {
                val cfg = check.settings()
                val state = if (cfg.enabled) "<green>enabled</green>" else "<red>disabled</red>"
                sender.sendMessage(
                    alertManager.formatMessage(
                        "<aqua>${check.displayName}</aqua> ($state) <dark_gray>·</dark_gray> " +
                            "<gray>maxVL:</gray> <white>${cfg.maxVl}</white> <dark_gray>·</dark_gray> " +
                            "<gray>buf:</gray> <white>${"%.2f".format(cfg.bufferThreshold)}</white> <dark_gray>·</dark_gray> " +
                            "<gray>decay:</gray> <white>-${cfg.vlDecayAmount}/${cfg.vlDecayIntervalSeconds}s</white>",
                    ),
                )
            }
            "enable", "on" -> {
                if (toggleCheckAction(check.id, true)) {
                    sender.sendMessage(alertManager.formatMessage("<green>Enabled check <aqua>${check.displayName}</aqua>.</green>"))
                } else {
                    sender.sendMessage(alertManager.formatMessage("<yellow>Check <white>${check.displayName}</white> is controlled externally.</yellow>"))
                }
            }
            "disable", "off" -> {
                if (toggleCheckAction(check.id, false)) {
                    sender.sendMessage(alertManager.formatMessage("<gray>Disabled check <aqua>${check.displayName}</aqua>.</gray>"))
                } else {
                    sender.sendMessage(alertManager.formatMessage("<yellow>Check <white>${check.displayName}</white> is controlled externally.</yellow>"))
                }
            }
            else -> sender.sendMessage(alertManager.formatMessage("<yellow>Usage: /$label check <id> <enable|disable|status></yellow>"))
        }
    }

    override fun onTabComplete(
        sender: CommandSender,
        command: Command,
        alias: String,
        args: Array<out String>,
    ): List<String> {
        val isAdmin = sender.hasPermission(AlertManager.PERM_ADMIN)
        val hasAlerts = sender.hasPermission(AlertManager.PERM_ALERTS)
        if (!isAdmin && !hasAlerts) return emptyList()

        return when (args.size) {
            1 -> buildList {
                if (hasAlerts) add("alerts")
                if (isAdmin) {
                    add("status")
                    add("profile")
                    add("check")
                    add("reload")
                }
                add("help")
            }.filter { it.startsWith(args[0], ignoreCase = true) }

            2 -> when (args[0].lowercase()) {
                "profile" -> if (isAdmin) {
                    Bukkit.getOnlinePlayers().map { it.name }.filter { it.startsWith(args[1], ignoreCase = true) }
                } else {
                    emptyList()
                }
                "check" -> if (isAdmin) {
                    checkRunner.allChecks().map { it.id }.filter { it.startsWith(args[1], ignoreCase = true) }
                } else {
                    emptyList()
                }
                else -> emptyList()
            }

            3 -> when (args[0].lowercase()) {
                "profile" -> if (isAdmin) {
                    listOf("set", "clear").filter { it.startsWith(args[2], ignoreCase = true) }
                } else {
                    emptyList()
                }
                "check" -> if (isAdmin) {
                    listOf("status", "enable", "disable").filter { it.startsWith(args[2], ignoreCase = true) }
                } else {
                    emptyList()
                }
                else -> emptyList()
            }

            else -> if (isAdmin && args[0].equals("profile", true) && args[2].equals("set", true)) {
                listOf("CLIENT_EAGLER", "CLIENT_LEGACY_1_8", "CLIENT_LEGACY_1_12", "NONE")
                    .filter { it.startsWith(args.last(), ignoreCase = true) }
            } else {
                emptyList()
            }
        }
    }
}
