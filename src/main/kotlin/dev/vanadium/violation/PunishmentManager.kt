package dev.vanadium.violation

import dev.vanadium.config.PunishmentProviderMode
import dev.vanadium.config.PunishmentsConfig
import java.util.SortedMap
import java.util.logging.Logger

/**
 * Resolves the active [PunishmentProvider] and executes configured VL ladder commands.
 */
class PunishmentManager(
    @Volatile private var config: PunishmentsConfig,
    private val consoleProvider: PunishmentProvider,
    private val liteBansProvider: PunishmentProvider,
    private val logger: Logger = Logger.getLogger("Vanadium"),
) {
    /** Returns the currently active [PunishmentProvider] according to mode and plugin availability. */
    fun activeProvider(): PunishmentProvider = when (config.provider) {
        PunishmentProviderMode.CONSOLE -> consoleProvider
        PunishmentProviderMode.LITEBANS -> if (liteBansProvider.isAvailable()) liteBansProvider else consoleProvider
        PunishmentProviderMode.AUTO -> if (liteBansProvider.isAvailable()) liteBansProvider else consoleProvider
    }

    /** Hot-reloads punishment settings. */
    fun updateConfig(newConfig: PunishmentsConfig) {
        config = newConfig
    }

    /**
     * Checks if [ladder] has an exact command list for [context.vl] and dispatches each command
     * when global punishments are enabled.
     *
     * Returns the number of commands successfully dispatched.
     */
    fun triggerIfMatched(context: PunishmentContext, ladder: SortedMap<Int, List<String>>): Int {
        if (!config.enabled || ladder.isEmpty()) return 0
        val commands = ladder[context.vl] ?: return 0
        if (commands.isEmpty()) return 0

        val provider = activeProvider()
        var executed = 0
        for (cmd in commands) {
            if (provider.execute(context, cmd)) {
                executed++
            }
        }
        if (executed > 0) {
            logger.info(
                "Executed $executed punishment command(s) via ${provider.name} " +
                    "for ${context.playerName} (${context.checkId} ${context.vl}/${context.maxVl}).",
            )
        }
        return executed
    }
}
