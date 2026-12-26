package dev.vanadium.profile

/**
 * Bitflag constants identifying client variants and legacy protocol physics.
 *
 * Bits 8..10 are intentionally chosen to avoid colliding with Chromoly's existing
 * `FrameHeader.flags` bits (e.g., `FLAG_SCENE_MULTI_AABB = 1 << 0`).
 * These flags can be embedded directly into `RayInput.mask` today and passed into
 * future Chromoly movement/simulation frame headers without renumbering.
 */
object ClientProfileFlags {
    const val NONE: Int = 0
    const val CLIENT_EAGLER: Int = 1 shl 8
    const val CLIENT_LEGACY_1_8: Int = 1 shl 9
    const val CLIENT_LEGACY_1_12: Int = 1 shl 10

    const val ALL_KNOWN_MASK: Int = CLIENT_EAGLER or CLIENT_LEGACY_1_8 or CLIENT_LEGACY_1_12

    fun parse(raw: String): Int? = when (raw.trim().uppercase()) {
        "NONE", "VANILLA", "MODERN" -> NONE
        "CLIENT_EAGLER", "EAGLER", "EAGLERCRAFT" -> CLIENT_EAGLER
        "CLIENT_LEGACY_1_8", "LEGACY_1_8", "1.8", "1_8" -> CLIENT_LEGACY_1_8
        "CLIENT_LEGACY_1_12", "LEGACY_1_12", "1.12", "1_12" -> CLIENT_LEGACY_1_12
        else -> null
    }

    fun formatNames(bits: Int): List<String> {
        val names = ArrayList<String>(3)
        if ((bits and CLIENT_EAGLER) != 0) names.add("CLIENT_EAGLER")
        if ((bits and CLIENT_LEGACY_1_8) != 0) names.add("CLIENT_LEGACY_1_8")
        if ((bits and CLIENT_LEGACY_1_12) != 0) names.add("CLIENT_LEGACY_1_12")
        return names
    }
}

/**
 * Tunable buffer multipliers and combat margins applied per client profile flag.
 * Modern vanilla clients always receive 1.0x buffers and 0.0 extra margin.
 */
data class ProfileTolerance(
    val combatBufferMultiplier: Double = 1.0,
    val movementBufferMultiplier: Double = 1.0,
    val hitboxExpand: Double = 0.0,
    val reachTolerance: Double = 0.0,
) {
    fun validate(sectionName: String) {
        require(combatBufferMultiplier in 1.0..10.0) {
            "$sectionName.combat-buffer must be between 1.0 and 10.0 (got $combatBufferMultiplier)"
        }
        require(movementBufferMultiplier in 1.0..10.0) {
            "$sectionName.movement-buffer must be between 1.0 and 10.0 (got $movementBufferMultiplier)"
        }
        require(hitboxExpand in 0.0..2.0) {
            "$sectionName.hitbox-expand must be between 0.0 and 2.0 (got $hitboxExpand)"
        }
        require(reachTolerance in 0.0..2.0) {
            "$sectionName.reach-tolerance must be between 0.0 and 2.0 (got $reachTolerance)"
        }
    }

    companion object {
        val VANILLA = ProfileTolerance()
    }
}

/**
 * Resolved tolerance multipliers for all recognized client profile flags.
 */
data class ClientProfileMultipliers(
    val eagler: ProfileTolerance = ProfileTolerance(
        combatBufferMultiplier = 1.25,
        movementBufferMultiplier = 1.60,
        hitboxExpand = 0.12,
        reachTolerance = 0.15,
    ),
    val legacy18: ProfileTolerance = ProfileTolerance(
        combatBufferMultiplier = 1.15,
        movementBufferMultiplier = 1.50,
        hitboxExpand = 0.10,
        reachTolerance = 0.10,
    ),
    val legacy112: ProfileTolerance = ProfileTolerance(
        combatBufferMultiplier = 1.10,
        movementBufferMultiplier = 1.35,
        hitboxExpand = 0.05,
        reachTolerance = 0.05,
    ),
) {
    fun validate() {
        eagler.validate("client-profiles.multipliers.eagler")
        legacy18.validate("client-profiles.multipliers.legacy-1-8")
        legacy112.validate("client-profiles.multipliers.legacy-1-12")
    }

    /**
     * Resolves effective tolerance for a [ClientProfile] bitmask.
     * When multiple flags are set (e.g., Eaglercraft + 1.8), takes the highest
     * multiplier/margin per axis rather than compounding multiplicatively to infinity.
     */
    fun resolve(profile: ClientProfile): ProfileTolerance {
        if (profile.bits == ClientProfileFlags.NONE) return ProfileTolerance.VANILLA

        var combatBuf = 1.0
        var moveBuf = 1.0
        var hitbox = 0.0
        var reach = 0.0

        fun merge(t: ProfileTolerance) {
            if (t.combatBufferMultiplier > combatBuf) combatBuf = t.combatBufferMultiplier
            if (t.movementBufferMultiplier > moveBuf) moveBuf = t.movementBufferMultiplier
            if (t.hitboxExpand > hitbox) hitbox = t.hitboxExpand
            if (t.reachTolerance > reach) reach = t.reachTolerance
        }

        if (profile.isEagler) merge(eagler)
        if (profile.isLegacy18) merge(legacy18)
        if (profile.isLegacy112) merge(legacy112)

        return ProfileTolerance(
            combatBufferMultiplier = combatBuf,
            movementBufferMultiplier = moveBuf,
            hitboxExpand = hitbox,
            reachTolerance = reach,
        )
    }
}

/**
 * Immutable per-player client profile wrapping a 32-bit bitflag mask.
 */
data class ClientProfile(
    val bits: Int = ClientProfileFlags.NONE,
    val brand: String? = null,
    val protocolVersion: Int? = null,
    val isOverride: Boolean = false,
) {
    val isEagler: Boolean
        get() = (bits and ClientProfileFlags.CLIENT_EAGLER) != 0

    val isLegacy18: Boolean
        get() = (bits and ClientProfileFlags.CLIENT_LEGACY_1_8) != 0

    val isLegacy112: Boolean
        get() = (bits and ClientProfileFlags.CLIENT_LEGACY_1_12) != 0

    val isLegacy: Boolean
        get() = isLegacy18 || isLegacy112

    val isVanillaModern: Boolean
        get() = (bits and ClientProfileFlags.ALL_KNOWN_MASK) == 0

    /** Returns a copy with [flag] enabled. */
    fun withFlag(flag: Int): ClientProfile = copy(bits = bits or flag)

    /** Returns a copy with [flag] cleared. */
    fun withoutFlag(flag: Int): ClientProfile = copy(bits = bits and flag.inv())

    /**
     * Bitflags formatted for Chromoly `RayInput.mask` (currently ignored safely by
     * Chromoly v1.0.0's Rust kernel; reserved for native client-profile kernels).
     */
    fun toChromolyRayMask(): Int = bits and ClientProfileFlags.ALL_KNOWN_MASK

    /**
     * Bitflags prepared for future Chromoly movement/simulation `FrameHeader.flags`.
     */
    fun toChromolyFrameFlags(): Int = bits and ClientProfileFlags.ALL_KNOWN_MASK

    /** Compact human-readable tag for alerts and `/vanadium profile`. */
    fun shortLabel(): String {
        val parts = ArrayList<String>(3)
        if (isEagler) parts.add("EAGLER")
        if (isLegacy18) parts.add("1.8")
        if (isLegacy112) parts.add("1.12")
        if (parts.isEmpty()) return "MODERN"
        return parts.joinToString("+") + if (isOverride) "*" else ""
    }

    /** Full flag names (e.g. `[CLIENT_EAGLER, CLIENT_LEGACY_1_8]`). */
    fun flagNames(): List<String> = ClientProfileFlags.formatNames(bits)

    companion object {
        val DEFAULT = ClientProfile()

        /**
         * Derives legacy protocol flags from a Minecraft protocol version number
         * (e.g., 47 = 1.8.x, 340 = 1.12.2).
         */
        fun legacyFlagForProtocol(protocolVersion: Int): Int = when {
            protocolVersion <= 0 -> ClientProfileFlags.NONE
            protocolVersion <= 47 -> ClientProfileFlags.CLIENT_LEGACY_1_8
            protocolVersion <= 340 -> ClientProfileFlags.CLIENT_LEGACY_1_12
            else -> ClientProfileFlags.NONE
        }
    }
}
