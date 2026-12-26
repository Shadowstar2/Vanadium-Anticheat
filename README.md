# Vanadium Anticheat

**Vanadium Anticheat v1.0.0** is a modular Paper 1.21+ anticheat written in **Kotlin 2.1**, powered by **Chromoly** as a `compileOnly` off-heap Rust/Rayon compute bridge (`depend: [Chromoly]`, `softdepend: [LiteBans]`).

> **Scope (v1.0.0):** Paper 1.21+ only. Zero `.java` source files. Chromoly is never shaded into the Vanadium JAR.

## Features (v1.0.0)

- **Chromoly Off-Heap Raycast Bridge (`ChromolyAdapter`):**
  - Batches combat checks once per server tick via `RaycastService.submitEntityBatch`, pairing a look ray and a target-center ray against the target hitbox plus solid occluding block collision boxes.
  - Passes per-player `ClientProfile` bitflags in `RayInput.mask` (non-conflicting bits `8..10`, clear of Chromoly's `FLAG_SCENE_MULTI_AABB = 1 << 0`).
  - Uses pure-Kotlin `FallbackRaycastEngine` only if Chromoly's ring/slab is temporarily unavailable (`chromoly.allow-kotlin-fallback: true`).
- **Tier 1 Checks:**
  - **Reach (`reach`):** Uses live `Attribute.PLAYER_ENTITY_INTERACTION_RANGE` + ping margin + `ClientProfile` tolerance.
  - **Hitbox (`hitbox`):** Checks look-ray intersection against the ping- and profile-expanded target AABB (defers to WallHit when occluded).
  - **WallHit (`wallhit`):** Flags only when both the look ray and center ray hit solid, opaque, non-passable block collision boxes before the target.
  - **BadPackets (`badpackets`):** Detects non-finite coordinates/rotations, invalid pitch (`|pitch| > 90.05`), and impossible single-tick position deltas (with teleport/velocity/elytra/vehicle/flight grace).
- **Future Movement Hook (`MovementCheck`):**
  - Plug-in extension SPI (`CheckRunner.registerMovementCheck`) with `MovementFrame` carrying primitive kinematics, `ClientProfile` frame flags, and automatic movement buffer scaling — ready for Fly, Speed, NoFall, and Phase without rewriting the Chromoly bridge.
- **Violation & Punishment Pipeline:**
  - Per-`(player, check)` **buffer** absorbs minor blips before incrementing a **VL counter** (e.g., `1/20`) with timed decay.
  - `PunishmentProvider` strategy interface with a default `ConsoleCommandPunishmentProvider` and an optional reflection-safe `LiteBansPunishmentProvider` soft-depend hook.
  - Defaults to alert-only (empty punishment ladders) until configured.
- **ClientProfile Awareness (Eaglercraft & Legacy):**
  - Per-player bitflags: `CLIENT_EAGLER`, `CLIENT_LEGACY_1_8`, `CLIENT_LEGACY_1_12`.
  - Automatic detection via `minecraft:brand` / `MC|Brand` plugin messaging and optional reflection-safe ViaVersion protocol lookup, plus `config.yml` and live `/vanadium profile` overrides.
  - Higher movement/combat buffers and margins apply **only** to flagged clients.

## Build & Deploy

Requires **JDK 21+** and **Gradle 8.9+**, with a built Chromoly JAR (`../Chromoly/build/libs/chromoly-1.0.0.jar` by default, or pass `-PchromolyJar=/path/to/chromoly.jar`).

```powershell
# Compile, run unit tests, and produce the Shadow JAR
gradle clean build

# Override Chromoly JAR location if needed
gradle clean build "-PchromolyJar=C:\path\to\chromoly-1.0.0.jar"
```

Drop both `chromoly-1.0.0.jar` and `build/libs/vanadium-anticheat-1.0.0.jar` into your Paper 1.21+ server's `plugins/` folder.

## Commands & Permissions

| Command | Permission | Description |
|---|---|---|
| `/vanadium` (aliases `/va`, `/vdm`) | `vanadium.alerts` | Shows available commands. |
| `/vanadium alerts` | `vanadium.alerts` | Toggle personal MiniMessage violation alerts. |
| `/vanadium status` | `vanadium.admin` | Runtime health, Chromoly bridge state, active punishment provider, profiles, and check states. |
| `/vanadium profile <player> [set <flags...>|clear]` | `vanadium.admin` | Inspect or override a player's `ClientProfile` bitflags live. |
| `/vanadium check <id> <status|enable|disable>` | `vanadium.admin` | Inspect or toggle a check live. |
| `/vanadium reload` | `vanadium.admin` | Hot-reload `config.yml`. |

Permission nodes:
- `vanadium.*` (`default: op`): grants `vanadium.alerts` and `vanadium.admin`.
- `vanadium.alerts` (`default: op`): receive and toggle violation alerts.
- `vanadium.admin` (`default: op`): administrative commands and config reload.

## Configuration

`plugins/Vanadium/config.yml` is generated automatically on first startup and hot-reloaded via `/vanadium reload`:
- `alerts`: MiniMessage prefix, alert format, console logging, and per-(player, check) cooldown.
- `punishments`: provider mode (`auto` | `litebans` | `console`) and global enable switch.
- `chromoly`: per-tick attack batch budget, occluder search margin/cap, and fallback toggle.
- `client-profiles`: Eaglercraft brand tokens, ViaVersion detection, per-flag buffer multipliers, and UUID/name overrides.
- `checks.<id>`: `enabled`, `max-vl`, `buffer-threshold`, `buffer-increment`, `buffer-decay`, `vl-decay-interval-seconds`, `vl-decay-amount`, check-specific thresholds, and `punishments` VL ladders.

## Conventions

- **Conventional Commits** (`feat:`, `fix:`, `chore:`, `test:`, `docs:`).
- Minimal main-thread work: events capture primitive snapshots and tick-batch raycasts through Chromoly.
