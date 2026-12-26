# Changelog

All notable changes to **Vanadium Anticheat** will be documented in this file.

## [1.0.0] - 2026-12-25

### Added
- Gradle Kotlin DSL build targeting Paper 1.21+ and Kotlin 2.1 with `compileOnly` Chromoly dependency (never shaded) and Shadow JAR relocating Kotlin stdlib to `dev.vanadium.shaded.kotlin`.
- `plugin.yml` declaring `depend: [Chromoly]`, `softdepend: [LiteBans]`, `/vanadium` command (aliases `/va`, `/vdm`), and `vanadium.*` / `vanadium.alerts` / `vanadium.admin` permissions.
- Hot-reloadable `config.yml` with per-check flags, VL thresholds, buffer settings, decay timers, punishment ladders (default alert-only), client-profile multipliers/overrides, and MiniMessage alert formatting.
- Buffer -> VL -> alert -> punishment pipeline (`ViolationState`, `ViolationPipeline`, `PunishmentManager`).
- `PunishmentProvider` interface with `ConsoleCommandPunishmentProvider` and optional reflection-safe `LiteBansPunishmentProvider`.
- Per-player `ClientProfile` bitflags (`CLIENT_EAGLER`, `CLIENT_LEGACY_1_8`, `CLIENT_LEGACY_1_12`) with brand channel detection, optional ViaVersion protocol detection, config overrides, live `/vanadium profile` overrides, and higher buffers for flagged clients.
- `ChromolyAdapter` wrapping `RaycastService.submitEntityBatch` with paired look/center ray probes, solid occluder box collection, `ClientProfile` bits in `RayInput.mask`, and `FallbackRaycastEngine`.
- Tier 1 checks: `ReachCheck` (live `PLAYER_ENTITY_INTERACTION_RANGE`), `HitboxCheck`, `WallHitCheck`, and `BadPacketsCheck`.
- Extensible `MovementCheck` / `MovementFrame` SPI inside `CheckRunner` for future Fly, Speed, NoFall, and Phase simulation checks.
- MiniMessage `AlertManager` and `/vanadium` command suite.
- JUnit 5 unit test suite covering profiles, config validation, violation pipeline, punishment routing, combat/packet checks, Chromoly ABI contract, and movement hook extensibility.
