package dev.vanadium.config

import dev.vanadium.profile.ClientProfileFlags
import org.bukkit.configuration.file.YamlConfiguration
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.io.InputStreamReader
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class VanadiumConfigTest {
    @Test
    fun `bundled default config_yml parses cleanly and defaults to alert-only ladders`() {
        val stream = javaClass.classLoader.getResourceAsStream("config.yml")
            ?: error("config.yml missing from test classpath")
        val yaml = YamlConfiguration.loadConfiguration(InputStreamReader(stream, Charsets.UTF_8))
        val cfg = VanadiumConfig.fromSection(yaml)

        assertEquals(PunishmentProviderMode.AUTO, cfg.punishments.provider)
        assertTrue(cfg.reach.base.enabled)
        assertTrue(cfg.hitbox.base.enabled)
        assertTrue(cfg.wallHit.base.enabled)
        assertTrue(cfg.badPackets.base.enabled)
        assertEquals(20, cfg.reach.base.maxVl)
        assertEquals(15, cfg.wallHit.base.maxVl)
        assertEquals(10, cfg.badPackets.base.maxVl)

        for (check in cfg.allCheckSettings()) {
            assertTrue(check.punishments.isEmpty(), "Check ${check.id} should default to alert-only")
        }
    }

    @Test
    fun `parses client profile overrides and punishment ladders`() {
        val uuid = UUID.fromString("11111111-2222-3333-4444-555555555555")
        val raw = """
            punishments:
              provider: litebans
              enabled: true
            client-profiles:
              overrides:
                "$uuid":
                  - CLIENT_EAGLER
                  - CLIENT_LEGACY_1_8
                "RetroUser":
                  - CLIENT_LEGACY_1_12
            checks:
              reach:
                enabled: true
                max-vl: 12
                punishments:
                  5:
                    - "warn {player} Reach ({vl}/{max_vl})"
                  12:
                    - "kick {player} Unfair advantage"
        """.trimIndent()
        val yaml = YamlConfiguration()
        yaml.loadFromString(raw)

        val cfg = VanadiumConfig.fromSection(yaml)
        assertEquals(PunishmentProviderMode.LITEBANS, cfg.punishments.provider)
        assertEquals(
            ClientProfileFlags.CLIENT_EAGLER or ClientProfileFlags.CLIENT_LEGACY_1_8,
            cfg.clientProfiles.findOverride(uuid, "Anything"),
        )
        assertEquals(
            ClientProfileFlags.CLIENT_LEGACY_1_12,
            cfg.clientProfiles.findOverride(UUID.randomUUID(), "retrouser"),
        )
        assertEquals(12, cfg.reach.base.maxVl)
        assertEquals(listOf("warn {player} Reach ({vl}/{max_vl})"), cfg.reach.base.punishments[5])
        assertEquals(listOf("kick {player} Unfair advantage"), cfg.reach.base.punishments[12])
    }

    @Test
    fun `rejects invalid unknown ClientProfile flag or non-integer punishment threshold`() {
        val badFlag = YamlConfiguration()
        badFlag.loadFromString(
            """
            client-profiles:
              overrides:
                "Someone":
                  - CLIENT_INVALID
            """.trimIndent(),
        )
        assertThrows<IllegalArgumentException> { VanadiumConfig.fromSection(badFlag) }

        val badThreshold = YamlConfiguration()
        badThreshold.loadFromString(
            """
            checks:
              reach:
                punishments:
                  abc:
                    - "kick {player}"
            """.trimIndent(),
        )
        assertThrows<IllegalArgumentException> { VanadiumConfig.fromSection(badThreshold) }
    }
}
