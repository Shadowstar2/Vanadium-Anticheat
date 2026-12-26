package dev.vanadium.violation

import dev.vanadium.config.PunishmentProviderMode
import dev.vanadium.config.PunishmentsConfig
import dev.vanadium.profile.ClientProfile
import org.junit.jupiter.api.Test
import java.util.TreeMap
import java.util.UUID
import kotlin.test.assertEquals

class PunishmentManagerTest {
    private val sampleContext = PunishmentContext(
        playerUuid = UUID.fromString("aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee"),
        playerName = "Cheater",
        checkId = "wallhit",
        vl = 10,
        maxVl = 15,
        detail = "blocked",
        profile = ClientProfile.DEFAULT,
    )

    @Test
    fun `auto mode prefers LiteBans when available and falls back to console otherwise`() {
        val dispatched = mutableListOf<String>()
        val console = ConsoleCommandPunishmentProvider(commandDispatcher = { dispatched.add("console:$it"); true })

        var liteBansEnabled = true
        val liteBans = LiteBansPunishmentProvider(
            availabilityCheck = { liteBansEnabled },
            delegate = console,
            commandDispatcher = { dispatched.add("lb:$it"); true },
        )

        val manager = PunishmentManager(
            config = PunishmentsConfig(PunishmentProviderMode.AUTO, enabled = true),
            consoleProvider = console,
            liteBansProvider = liteBans,
        )

        val ladder = TreeMap<Int, List<String>>().apply {
            put(10, listOf("tempban {player} 1h {check} ({vl}/{max_vl})"))
        }

        assertEquals("LiteBans", manager.activeProvider().name)
        assertEquals(1, manager.triggerIfMatched(sampleContext, ladder))
        assertEquals(listOf("lb:litebans:tempban Cheater 1h wallhit (10/15)"), dispatched)

        // LiteBans unavailable -> automatic fallback to console
        liteBansEnabled = false
        assertEquals("Console", manager.activeProvider().name)
        assertEquals(1, manager.triggerIfMatched(sampleContext, ladder))
        assertEquals("console:tempban Cheater 1h wallhit (10/15)", dispatched.last())
    }

    @Test
    fun `disabled punishments stay strictly alert-only`() {
        val dispatched = mutableListOf<String>()
        val console = ConsoleCommandPunishmentProvider(commandDispatcher = { dispatched.add(it); true })
        val manager = PunishmentManager(
            config = PunishmentsConfig(PunishmentProviderMode.CONSOLE, enabled = false),
            consoleProvider = console,
            liteBansProvider = console,
        )
        val ladder = TreeMap<Int, List<String>>().apply {
            put(10, listOf("ban {player}"))
        }
        assertEquals(0, manager.triggerIfMatched(sampleContext, ladder))
        assertEquals(emptyList(), dispatched)
    }

    @Test
    fun `LiteBans namespacing preserves already-namespaced and custom commands`() {
        assertEquals("litebans:kick Steve test", LiteBansPunishmentProvider.namespaceLiteBansCommand("/kick Steve test"))
        assertEquals("litebans:ban Steve test", LiteBansPunishmentProvider.namespaceLiteBansCommand("litebans:ban Steve test"))
        assertEquals("say alert Steve", LiteBansPunishmentProvider.namespaceLiteBansCommand("say alert Steve"))
    }
}
