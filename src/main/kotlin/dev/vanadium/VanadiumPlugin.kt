package dev.vanadium

import dev.chromoly.ChromolyPlugin
import dev.vanadium.alert.AlertManager
import dev.vanadium.check.CheckRunner
import dev.vanadium.check.combat.OccluderCollector
import dev.vanadium.check.movement.MovementFrame
import dev.vanadium.check.packet.PacketMoveSample
import dev.vanadium.chromoly.AttackProbeRequest
import dev.vanadium.chromoly.ChromolyAdapter
import dev.vanadium.chromoly.WorldAabb
import dev.vanadium.command.VanadiumCommand
import dev.vanadium.config.ReloadResult
import dev.vanadium.config.VanadiumConfig
import dev.vanadium.profile.ClientProfileTracker
import dev.vanadium.violation.ConsoleCommandPunishmentProvider
import dev.vanadium.violation.LiteBansPunishmentProvider
import dev.vanadium.violation.PunishmentManager
import dev.vanadium.violation.ViolationPipeline
import org.bukkit.GameMode
import org.bukkit.attribute.Attribute
import org.bukkit.entity.LivingEntity
import org.bukkit.entity.Player
import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority
import org.bukkit.event.Listener
import org.bukkit.event.entity.EntityDamageByEntityEvent
import org.bukkit.event.player.PlayerJoinEvent
import org.bukkit.event.player.PlayerMoveEvent
import org.bukkit.event.player.PlayerQuitEvent
import org.bukkit.event.player.PlayerRespawnEvent
import org.bukkit.event.player.PlayerTeleportEvent
import org.bukkit.event.player.PlayerVelocityEvent
import org.bukkit.plugin.java.JavaPlugin
import org.bukkit.plugin.messaging.PluginMessageListener
import org.bukkit.scheduler.BukkitTask
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.min

/**
 * Vanadium Anticheat v1.0.0 Paper 1.21+ entrypoint.
 *
 * Uses Chromoly strictly as a runtime `compileOnly` dependency (`depend: [Chromoly]`)
 * to offload combat reach/hitbox/occlusion raycasts, with optional LiteBans soft-depend
 * punishment routing and per-player Eaglercraft / legacy [dev.vanadium.profile.ClientProfile] flags.
 */
class VanadiumPlugin : JavaPlugin(), Listener, PluginMessageListener {
    @Volatile
    var activeConfig: VanadiumConfig = VanadiumConfig()
        private set

    lateinit var profileTracker: ClientProfileTracker
        private set

    lateinit var alertManager: AlertManager
        private set

    lateinit var punishmentManager: PunishmentManager
        private set

    lateinit var violationPipeline: ViolationPipeline
        private set

    lateinit var chromolyAdapter: ChromolyAdapter
        private set

    lateinit var checkRunner: CheckRunner
        private set

    private var tickTask: BukkitTask? = null

    /** Brief grace windows (in tick numbers) preventing false delta flags after teleports/knockback. */
    private val teleportGraceUntilTick = ConcurrentHashMap<UUID, Long>()
    private val velocityGraceUntilTick = ConcurrentHashMap<UUID, Long>()

    override fun onEnable() {
        saveDefaultConfig()
        activeConfig = loadConfigSafely()

        val chromolyPlugin = resolveChromolyPlugin()
        if (chromolyPlugin == null) {
            logger.warning("Chromoly plugin not active; combat raycasts will rely on Kotlin fallback if enabled.")
        }

        profileTracker = ClientProfileTracker(activeConfig.clientProfiles, logger)
        alertManager = AlertManager(activeConfig.alerts, server, logger)

        val consoleProvider = ConsoleCommandPunishmentProvider(
            commandDispatcher = { cmd -> server.dispatchCommand(server.consoleSender, cmd) },
            logger = logger,
        )
        val liteBansProvider = LiteBansPunishmentProvider.forServer(server, consoleProvider, logger)
        punishmentManager = PunishmentManager(
            config = activeConfig.punishments,
            consoleProvider = consoleProvider,
            liteBansProvider = liteBansProvider,
            logger = logger,
        )

        violationPipeline = ViolationPipeline(
            punishmentManager = punishmentManager,
            alertCooldownMsProvider = { activeConfig.alerts.cooldownMs },
            alertSink = { event -> alertManager.dispatch(event) },
        )

        chromolyAdapter = ChromolyAdapter(
            chromolyProvider = { resolveChromolyPlugin() },
            allowFallbackProvider = { activeConfig.chromoly.allowKotlinFallback },
            logger = logger,
        )

        checkRunner = CheckRunner(
            config = activeConfig,
            chromolyBridge = chromolyAdapter,
            profileTracker = profileTracker,
            violationPipeline = violationPipeline,
            mainThreadExecutor = { task ->
                if (server.isPrimaryThread) {
                    task.run()
                } else {
                    server.scheduler.runTask(this, task)
                }
            },
            logger = logger,
        )

        // Track already-online players (supports plugman/dev reloads gracefully).
        for (player in server.onlinePlayers) {
            profileTracker.onJoin(player)
        }

        // Register brand channels for Eaglercraft detection.
        runCatching {
            server.messenger.registerIncomingPluginChannel(this, ClientProfileTracker.MODERN_BRAND_CHANNEL, this)
        }
        runCatching {
            server.messenger.registerIncomingPluginChannel(this, ClientProfileTracker.LEGACY_BRAND_CHANNEL, this)
        }

        // Register events and main tick batch pump.
        server.pluginManager.registerEvents(this, this)
        tickTask = server.scheduler.runTaskTimer(this, Runnable { checkRunner.onTick() }, 1L, 1L)

        // Register /vanadium command.
        val cmdExecutor = VanadiumCommand(
            version = pluginMeta.version,
            configProvider = { activeConfig },
            alertManager = alertManager,
            profileTracker = profileTracker,
            chromolyBridge = chromolyAdapter,
            punishmentManager = punishmentManager,
            violationPipeline = violationPipeline,
            checkRunner = checkRunner,
            toggleCheckAction = { id, enabled -> toggleCheckLive(id, enabled) },
            reloadAction = { reloadVanadiumConfig() },
        )
        getCommand("vanadium")?.let { cmd ->
            cmd.setExecutor(cmdExecutor)
            cmd.tabCompleter = cmdExecutor
        } ?: logger.severe("Command 'vanadium' missing from plugin.yml!")

        val providerName = punishmentManager.activeProvider().name
        logger.info(
            "Vanadium v${pluginMeta.version} enabled (bridge=${chromolyAdapter.backendName()}, punishments=$providerName).",
        )
    }

    override fun onDisable() {
        tickTask?.cancel()
        tickTask = null

        runCatching {
            server.messenger.unregisterIncomingPluginChannel(this, ClientProfileTracker.MODERN_BRAND_CHANNEL, this)
        }
        runCatching {
            server.messenger.unregisterIncomingPluginChannel(this, ClientProfileTracker.LEGACY_BRAND_CHANNEL, this)
        }

        teleportGraceUntilTick.clear()
        velocityGraceUntilTick.clear()
        violationPipeline.clearAll()
        logger.info(
            "Vanadium disabled (batches=${checkRunner.batchesDispatched.get()}, evaluated=${checkRunner.attacksEvaluated.get()}, flags=${violationPipeline.totalFlags()}).",
        )
    }

    /** Hot-reloads `config.yml` and pushes updated snapshots to all subsystems. */
    fun reloadVanadiumConfig(): ReloadResult {
        return try {
            reloadConfig()
            val updated = VanadiumConfig.fromSection(config)
            activeConfig = updated
            alertManager.updateConfig(updated.alerts)
            punishmentManager.updateConfig(updated.punishments)
            profileTracker.updateConfig(updated.clientProfiles, server.onlinePlayers)
            checkRunner.updateConfig(updated)
            ReloadResult(success = true)
        } catch (t: Throwable) {
            logger.warning("Failed to reload config.yml: ${t.message}")
            ReloadResult(success = false, error = t.message ?: t::class.simpleName)
        }
    }

    private fun toggleCheckLive(checkId: String, enabled: Boolean): Boolean {
        val current = activeConfig
        val updated = when (checkId.lowercase()) {
            "reach" -> current.copy(reach = current.reach.copy(base = current.reach.base.copy(enabled = enabled)))
            "hitbox" -> current.copy(hitbox = current.hitbox.copy(base = current.hitbox.base.copy(enabled = enabled)))
            "wallhit" -> current.copy(wallHit = current.wallHit.copy(base = current.wallHit.base.copy(enabled = enabled)))
            "badpackets" -> current.copy(badPackets = current.badPackets.copy(base = current.badPackets.base.copy(enabled = enabled)))
            else -> return false
        }
        activeConfig = updated
        checkRunner.updateConfig(updated)
        return true
    }

    private fun loadConfigSafely(): VanadiumConfig = try {
        VanadiumConfig.fromSection(config)
    } catch (t: Throwable) {
        logger.severe("Invalid config.yml (${t.message}); falling back to safe defaults.")
        VanadiumConfig()
    }

    private fun resolveChromolyPlugin(): ChromolyPlugin? {
        val plugin = server.pluginManager.getPlugin("Chromoly") ?: return null
        return if (plugin.isEnabled && plugin is ChromolyPlugin) plugin else null
    }

    override fun onPluginMessageReceived(channel: String, player: Player, message: ByteArray) {
        if (channel == ClientProfileTracker.MODERN_BRAND_CHANNEL ||
            channel == ClientProfileTracker.LEGACY_BRAND_CHANNEL
        ) {
            val profile = profileTracker.onBrandMessage(player, message)
            logger.fine("Updated ClientProfile for ${player.name} via $channel -> ${profile.shortLabel()}")
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    fun onJoin(event: PlayerJoinEvent) {
        val player = event.player
        val profile = profileTracker.onJoin(player)
        grantTeleportGrace(player.uniqueId, ticks = 40L)
        logger.fine("Player ${player.name} joined with ClientProfile=${profile.shortLabel()}")
    }

    @EventHandler(priority = EventPriority.MONITOR)
    fun onQuit(event: PlayerQuitEvent) {
        val uuid = event.player.uniqueId
        profileTracker.onQuit(uuid)
        alertManager.onQuit(uuid)
        violationPipeline.clearPlayer(uuid)
        checkRunner.onQuit(uuid)
        teleportGraceUntilTick.remove(uuid)
        velocityGraceUntilTick.remove(uuid)
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onTeleport(event: PlayerTeleportEvent) {
        grantTeleportGrace(event.player.uniqueId, ticks = 20L)
    }

    @EventHandler(priority = EventPriority.MONITOR)
    fun onRespawn(event: PlayerRespawnEvent) {
        grantTeleportGrace(event.player.uniqueId, ticks = 40L)
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onVelocity(event: PlayerVelocityEvent) {
        val uuid = event.player.uniqueId
        val until = checkRunner.currentTick() + 15L
        velocityGraceUntilTick.merge(uuid, until) { a, b -> maxOf(a, b) }
    }

    private fun grantTeleportGrace(uuid: UUID, ticks: Long) {
        val until = checkRunner.currentTick() + ticks
        teleportGraceUntilTick.merge(uuid, until) { a, b -> maxOf(a, b) }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onEntityDamage(event: EntityDamageByEntityEvent) {
        val attacker = event.damager as? Player ?: return
        val target = event.entity as? LivingEntity ?: return
        if (attacker.world != target.world) return

        val eyeLoc = attacker.eyeLocation
        val dir = eyeLoc.direction
        val interactionRange = attacker.getAttribute(Attribute.PLAYER_ENTITY_INTERACTION_RANGE)?.value
            ?: DEFAULT_ENTITY_INTERACTION_RANGE

        val profile = profileTracker.getProfile(attacker.uniqueId)
        val tolerance = profileTracker.getTolerance(attacker.uniqueId)
        val pingMs = attacker.ping.coerceAtLeast(0)

        val hitboxCfg = activeConfig.hitbox
        val pingExpand = min(
            (pingMs / 100.0) * hitboxCfg.pingExpandPer100ms,
            hitboxCfg.pingExpandCap,
        )
        val totalExpand = hitboxCfg.baseExpand + pingExpand + tolerance.hitboxExpand

        val bb = target.boundingBox
        val rawBox = WorldAabb(
            minX = bb.minX,
            minY = bb.minY,
            minZ = bb.minZ,
            maxX = bb.maxX,
            maxY = bb.maxY,
            maxZ = bb.maxZ,
            targetId = WorldAabb.TARGET_ENTITY_ID,
        )
        val expandedBox = rawBox.expand(totalExpand)

        val chromolyCfg = activeConfig.chromoly
        val occluders = if (activeConfig.wallHit.base.enabled || activeConfig.hitbox.base.enabled) {
            OccluderCollector.collectAlongCorridor(
                world = attacker.world,
                eyeX = eyeLoc.x,
                eyeY = eyeLoc.y,
                eyeZ = eyeLoc.z,
                targetBox = expandedBox,
                margin = chromolyCfg.occluderSearchMargin,
                maxOccluders = chromolyCfg.maxOccludersPerAttack,
            )
        } else {
            emptyList()
        }

        val reachCfg = activeConfig.reach
        val probeMaxDistance = maxOf(
            interactionRange + reachCfg.baseTolerance + reachCfg.pingToleranceCap + tolerance.reachTolerance + 3.0,
            rawBox.distanceToPoint(eyeLoc.x, eyeLoc.y, eyeLoc.z) + 1.5,
        )

        checkRunner.enqueueAttack(
            AttackProbeRequest(
                requestId = checkRunner.nextRequestId(),
                attackerUuid = attacker.uniqueId,
                attackerName = attacker.name,
                targetUuid = target.uniqueId,
                eyeX = eyeLoc.x,
                eyeY = eyeLoc.y,
                eyeZ = eyeLoc.z,
                lookDirX = dir.x,
                lookDirY = dir.y,
                lookDirZ = dir.z,
                interactionRange = interactionRange,
                probeMaxDistance = probeMaxDistance,
                targetRawBox = rawBox,
                targetExpandedBox = expandedBox,
                occluders = occluders,
                pingMs = pingMs,
                profile = profile,
                isCreative = attacker.gameMode == GameMode.CREATIVE || attacker.gameMode == GameMode.SPECTATOR,
                tick = checkRunner.currentTick(),
            ),
        )
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    fun onMove(event: PlayerMoveEvent) {
        val player = event.player
        val from = event.from
        val to = event.to
        val uuid = player.uniqueId
        val tick = checkRunner.currentTick()

        val hasTpGrace = tick < (teleportGraceUntilTick[uuid] ?: 0L)
        val hasVelGrace = tick < (velocityGraceUntilTick[uuid] ?: 0L)

        val cancelBadPacket = checkRunner.processPacketMove(
            playerUuid = uuid,
            playerName = player.name,
            sample = PacketMoveSample(
                fromX = from.x,
                fromY = from.y,
                fromZ = from.z,
                toX = to.x,
                toY = to.y,
                toZ = to.z,
                yaw = to.yaw,
                pitch = to.pitch,
                isFlying = player.isFlying || player.allowFlight,
                isGliding = player.isGliding,
                isInVehicle = player.isInsideVehicle,
                isRiptiding = player.isRiptiding,
                hasTeleportGrace = hasTpGrace,
                hasVelocityGrace = hasVelGrace,
            ),
        )

        val movementChecks = checkRunner.registeredMovementChecks()
        val movementSetback = if (movementChecks.isNotEmpty() && !hasTpGrace) {
            val vel = player.velocity
            checkRunner.processMovementFrame(
                MovementFrame(
                    playerUuid = uuid,
                    playerName = player.name,
                    fromX = from.x,
                    fromY = from.y,
                    fromZ = from.z,
                    toX = to.x,
                    toY = to.y,
                    toZ = to.z,
                    velX = vel.x,
                    velY = vel.y,
                    velZ = vel.z,
                    yaw = to.yaw,
                    pitch = to.pitch,
                    onGround = player.isOnGround,
                    isGliding = player.isGliding,
                    isFlying = player.isFlying || player.allowFlight,
                    isInVehicle = player.isInsideVehicle,
                    isRiptiding = player.isRiptiding,
                    pingMs = player.ping.coerceAtLeast(0),
                    profile = profileTracker.getProfile(uuid),
                    tick = tick,
                ),
            )
        } else {
            false
        }

        if (cancelBadPacket || movementSetback) {
            event.isCancelled = true
        }
    }

    companion object {
        private const val DEFAULT_ENTITY_INTERACTION_RANGE: Double = 3.0
    }
}
