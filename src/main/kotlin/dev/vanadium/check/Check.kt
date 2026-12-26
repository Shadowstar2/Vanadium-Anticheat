package dev.vanadium.check

import dev.vanadium.config.CheckSettings

/**
 * Logical grouping of Vanadium checks.
 *
 * [MOVEMENT] is reserved in v1.0.0 so simulation-based movement checks
 * (Fly, Speed, NoFall, Phase) plug directly into [CheckRunner] without
 * changing the Chromoly bridge or violation pipeline.
 */
enum class CheckCategory(val displayName: String) {
    COMBAT("Combat"),
    PACKET("Packet"),
    MOVEMENT("Movement"),
}

/**
 * Base metadata contract implemented by all Vanadium checks.
 */
interface Check {
    /** Stable lowercase identifier matching `checks.<id>` in `config.yml`. */
    val id: String

    /** Human-readable name shown in alerts and `/vanadium status`. */
    val displayName: String

    /** Check family category. */
    val category: CheckCategory

    /** Current hot-reloaded settings snapshot for this check. */
    fun settings(): CheckSettings
}
