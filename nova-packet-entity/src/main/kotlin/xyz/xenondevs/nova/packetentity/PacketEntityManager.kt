package xyz.xenondevs.nova.packetentity

import it.unimi.dsi.fastutil.ints.IntArrayList
import net.minecraft.network.protocol.game.ClientboundBundlePacket
import net.minecraft.network.protocol.game.ClientboundRemoveEntitiesPacket
import net.minecraft.world.InteractionHand
import net.minecraft.world.level.block.state.BlockState
import net.minecraft.world.phys.Vec3
import org.bukkit.Bukkit
import org.bukkit.Chunk
import org.bukkit.GameMode
import org.bukkit.Location
import org.bukkit.World
import org.bukkit.craftbukkit.CraftEquipmentSlot
import org.bukkit.craftbukkit.CraftWorld
import org.bukkit.entity.Player
import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority
import org.bukkit.event.Listener
import org.bukkit.event.player.PlayerGameModeChangeEvent
import org.bukkit.event.player.PlayerJoinEvent
import org.bukkit.event.player.PlayerMoveEvent
import org.bukkit.event.player.PlayerQuitEvent
import org.bukkit.event.player.PlayerRespawnEvent
import org.bukkit.event.player.PlayerTeleportEvent
import org.bukkit.event.world.ChunkLoadEvent
import org.bukkit.event.world.ChunkUnloadEvent
import org.bukkit.event.world.WorldUnloadEvent
import org.bukkit.plugin.java.JavaPlugin
import org.joml.Vector3d
import org.slf4j.Logger
import xyz.xenondevs.nova.network.event.PacketHandler
import xyz.xenondevs.nova.network.event.PacketListener
import xyz.xenondevs.nova.network.event.registerPacketListener
import xyz.xenondevs.nova.network.event.serverbound.ServerboundAttackPacketEvent
import xyz.xenondevs.nova.network.event.serverbound.ServerboundInteractPacketEvent
import xyz.xenondevs.nova.network.event.serverbound.ServerboundPickItemFromEntityPacketEvent
import xyz.xenondevs.nova.network.send
import xyz.xenondevs.nova.world.InteractionResult
import java.util.*
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.LockSupport
import kotlin.math.floor

private enum class TrackingBucket {
    STANDARD_CULLED,
    STANDARD_UNCULLED,
    NEAR
}

private val PacketEntityImpl<*>.trackingBucket: TrackingBucket
    get() = when (visibility) {
        PacketEntityVisibility.NEAR -> TrackingBucket.NEAR
        PacketEntityVisibility.STANDARD -> if (occlusionCulled) TrackingBucket.STANDARD_CULLED else TrackingBucket.STANDARD_UNCULLED
    }

private data class PlayerViewRegion(
    val sectionCenter: TrackingCell,
    val nearCenter: TrackingCell,
    val range: Int
) {

    fun center(visibility: PacketEntityVisibility): TrackingCell =
        if (visibility == PacketEntityVisibility.NEAR) nearCenter else sectionCenter

    fun maxRange(visibility: PacketEntityVisibility): Int =
        minOf(visibility.maxRange, range)

}

private data class PlayerViewSnapshot(
    val viewRegion: PlayerViewRegion,
    val eyeBlockX: Int,
    val eyeBlockY: Int,
    val eyeBlockZ: Int,
    val feetBlockX: Int,
    val feetBlockY: Int,
    val feetBlockZ: Int,
    val spectatorBypass: Boolean
)

private class PlayerTrackingState(
    var viewRegion: PlayerViewRegion,
    var eyeBlockX: Int,
    var eyeBlockY: Int,
    var eyeBlockZ: Int,
    var feetBlockX: Int,
    var feetBlockY: Int,
    var feetBlockZ: Int,
    var spectatorBypass: Boolean,
    var effectiveBypass: Boolean,
    var startExitFaceMask: Int,
    var occludedVisibleSections: HashSet<TrackingCell>?
) {

    fun updatePositionFrom(snapshot: PlayerViewSnapshot) {
        eyeBlockX = snapshot.eyeBlockX
        eyeBlockY = snapshot.eyeBlockY
        eyeBlockZ = snapshot.eyeBlockZ
        feetBlockX = snapshot.feetBlockX
        feetBlockY = snapshot.feetBlockY
        feetBlockZ = snapshot.feetBlockZ
        spectatorBypass = snapshot.spectatorBypass
    }

}

private fun Location.playerViewRegion(range: Int): PlayerViewRegion =
    PlayerViewRegion(
        trackingCell(PacketEntityVisibility.STANDARD),
        trackingCell(PacketEntityVisibility.NEAR),
        range
    )

private fun Player.viewSnapshot(
    location: Location = this.location,
    range: Int = this.packetEntityRenderDistance,
    gameMode: GameMode = this.gameMode
): PlayerViewSnapshot = PlayerViewSnapshot(
    viewRegion = location.playerViewRegion(range),
    eyeBlockX = location.blockX,
    eyeBlockY = floor(location.y + eyeHeight).toInt(),
    eyeBlockZ = location.blockZ,
    feetBlockX = location.blockX,
    feetBlockY = location.blockY,
    feetBlockZ = location.blockZ,
    spectatorBypass = gameMode == GameMode.SPECTATOR
)

private data class PlayerViewChange(val player: Player, val to: PlayerViewSnapshot?)

private sealed interface WorldOcclusionEvent {
    class ChunkLoad(val snapshot: ChunkOcclusionSnapshot) : WorldOcclusionEvent
    class ChunkUnload(val chunkX: Int, val chunkZ: Int) : WorldOcclusionEvent
    class BlockChange(val x: Int, val y: Int, val z: Int, val opaque: Boolean) : WorldOcclusionEvent
    class ConfigUpdate(val config: PacketEntityCullingConfig) : WorldOcclusionEvent
    data object ClearIndex : WorldOcclusionEvent
}

internal class PacketEntityManager(private val world: World) {

    private val sectionViewers = HashMap<TrackingCell, HashSet<Player>>()
    private val occludedSectionViewers = HashMap<TrackingCell, HashSet<Player>>()
    private val nearViewers = HashMap<TrackingCell, HashSet<Player>>()
    private val playerStates = HashMap<Player, PlayerTrackingState>()
    private val trackingCellEntities =
        EnumMap<TrackingBucket, HashMap<TrackingCell, HashSet<PacketEntityImpl<*>>>>(TrackingBucket::class.java)
    private val entitiesById = ConcurrentHashMap<Int, PacketEntityNodeImpl<*>>()

    private val occlusionIndex = SectionOcclusionIndex()
    private val occlusionCuller = SectionOcclusionCuller()
    private var localCullingConfig: PacketEntityCullingConfig = cullingConfig

    private val entityUpdateQueue = ConcurrentLinkedQueue<PacketEntityImpl<*>>()
    private val viewChangeQueue = ConcurrentLinkedQueue<PlayerViewChange>()
    private val occlusionEventQueue = ConcurrentLinkedQueue<WorldOcclusionEvent>()
    private val statsRequestQueue = ConcurrentLinkedQueue<() -> Unit>()

    @Volatile
    private var isRunning = true
    private val workerThread = Thread(this::tick, "Nova PacketEntityManager - ${world.key.asString()}").apply {
        start()
    }

    fun queueUpdate(entity: PacketEntityImpl<*>) {
        check(isRunning) { "PacketEntityManager for world ${world.key.asString()} was shut down" }
        entityUpdateQueue += entity
        LockSupport.unpark(workerThread)
    }

    private fun queueViewChange(change: PlayerViewChange) {
        viewChangeQueue += change
        LockSupport.unpark(workerThread)
    }

    private fun queueOcclusionEvent(event: WorldOcclusionEvent) {
        occlusionEventQueue += event
        LockSupport.unpark(workerThread)
    }

    private fun <T> queryWorker(action: PacketEntityManager.() -> T): T? {
        if (!isRunning)
            return null
        val future = CompletableFuture<T>()
        statsRequestQueue += {
            try {
                future.complete(action(this))
            } catch (t: Throwable) {
                future.completeExceptionally(t)
            }
        }
        LockSupport.unpark(workerThread)
        return runCatching { future.get(2, TimeUnit.SECONDS) }.getOrNull()
    }

    fun getEntity(entityId: Int): PacketEntityNodeImpl<*>? =
        entitiesById[entityId]

    fun shutdown() {
        isRunning = false
        LockSupport.unpark(workerThread)
    }

    private fun tick() {
        while (isRunning && !Bukkit.isStopping()) {
            try {
                var processed: Boolean
                do {
                    processed = false
                    if (drainOcclusionEvents())
                        processed = true
                    while (true) {
                        val entity = entityUpdateQueue.poll() ?: break
                        processed = true
                        handleEntityUpdate(entity)
                    }
                    while (true) {
                        val change = viewChangeQueue.poll() ?: break
                        processed = true
                        handlePlayerViewChange(change.player, change.to)
                    }
                    while (true) {
                        val statsRequest = statsRequestQueue.poll() ?: break
                        processed = true
                        statsRequest()
                    }
                } while (processed)
            } catch (t: Throwable) {
                logger.error("Exception in PacketEntityManager tick", t)
            }
            if (
                isRunning && !Bukkit.isStopping() &&
                occlusionEventQueue.isEmpty() &&
                entityUpdateQueue.isEmpty() &&
                viewChangeQueue.isEmpty() &&
                statsRequestQueue.isEmpty()
            ) {
                LockSupport.parkNanos(50_000_000L)
            }
        }
    }

    private fun drainOcclusionEvents(): Boolean {
        val first = occlusionEventQueue.poll() ?: return false

        val touchedSections = HashSet<TrackingCell>()
        val dirtyVisibilitySections = HashSet<TrackingCell>()
        var refreshAllPlayers = false

        fun process(event: WorldOcclusionEvent) {
            when (event) {
                is WorldOcclusionEvent.ChunkLoad -> {
                    occlusionIndex.applyChunkSnapshot(event.snapshot, dirtyVisibilitySections)
                }

                is WorldOcclusionEvent.ChunkUnload -> {
                    occlusionIndex.unloadChunk(event.chunkX, event.chunkZ, dirtyVisibilitySections)
                }

                is WorldOcclusionEvent.BlockChange -> {
                    occlusionIndex.applyBlockChange(event.x, event.y, event.z, event.opaque, touchedSections)
                }

                is WorldOcclusionEvent.ConfigUpdate -> {
                    if (localCullingConfig != event.config) {
                        localCullingConfig = event.config
                        refreshAllPlayers = true
                    }
                }

                WorldOcclusionEvent.ClearIndex -> {
                    occlusionIndex.clear()
                    touchedSections.clear()
                    dirtyVisibilitySections.clear()
                    refreshAllPlayers = true
                }
            }
        }

        process(first)
        while (true) {
            val next = occlusionEventQueue.poll() ?: break
            process(next)
        }

        if (touchedSections.isNotEmpty()) {
            occlusionIndex.recomputeTouchedSections(touchedSections, dirtyVisibilitySections)
        }

        if (refreshAllPlayers) {
            for ([player, state] in playerStates) {
                recomputePlayerOcclusion(player, state)
            }
            return true
        }

        if (!localCullingConfig.sectionOcclusionEnabled)
            return true

        if (dirtyVisibilitySections.isEmpty() && touchedSections.isEmpty())
            return true

        val affectedPlayers = HashSet<Player>()
        for (cell in dirtyVisibilitySections) {
            sectionViewers[cell]?.let(affectedPlayers::addAll)
        }
        if (touchedSections.isNotEmpty()) {
            for ([player, state] in playerStates) {
                if (!state.effectiveBypass && state.viewRegion.sectionCenter in touchedSections) {
                    affectedPlayers += player
                }
            }
        }

        for (player in affectedPlayers) {
            val state = playerStates[player] ?: continue
            if (!state.effectiveBypass) {
                recomputePlayerOcclusion(player, state)
            }
        }

        return true
    }

    private fun handleEntityUpdate(entity: PacketEntityImpl<*>) {
        entity.markUpdateDequeued()

        val shouldBeSpawned = entity.shouldBeSpawned
        when {
            shouldBeSpawned && !entity.isSpawned -> {
                entity.observe(entity)
                entity.applyChangesWithoutPackets()
                handleSpawn(entity)
                entity.isSpawned = true
            }

            !shouldBeSpawned && entity.isSpawned -> {
                handleDespawn(entity)
                entity.isSpawned = false
                entity.unobserve()
                entity.applyChangesWithoutPackets()
            }

            shouldBeSpawned -> handleFlush(entity)
            else -> entity.applyChangesWithoutPackets()
        }
    }

    private fun handleDespawn(entity: PacketEntityImpl<*>) {
        val bucket = entity.trackingBucket
        val pos = entity.actualLocation.trackingCell(entity.visibility)
        val removePacket = entity.graphRemovePacket
        viewersByCell(bucket)[pos]?.forEach { viewer ->
            if (isAllowedViewer(entity.actualViewerWhitelist, entity.actualViewerBlacklist, viewer)) {
                viewer.send(removePacket)
                entity.runDespawnHandlers(viewer)
            }
        }
        entity.graphEntities.forEach { entitiesById -= it.id }
        removeTrackingCellEntity(bucket, pos, entity)
    }

    private fun handleSpawn(entity: PacketEntityImpl<*>) {
        val bucket = entity.trackingBucket
        val pos = entity.actualLocation.trackingCell(entity.visibility)
        val spawnPacket = entity.spawnBundlePacket
        entitiesByCell(bucket).getOrPut(pos, ::HashSet) += entity
        entity.graphEntities.forEach { entitiesById[it.id] = it }
        viewersByCell(bucket)[pos]?.forEach { viewer ->
            if (isAllowedViewer(entity.actualViewerWhitelist, entity.actualViewerBlacklist, viewer)) {
                viewer.send(spawnPacket)
                entity.runSpawnHandlers(viewer)
            }
        }
    }

    private fun handleFlush(entity: PacketEntityImpl<*>) {
        val bucket = entity.trackingBucket
        val fromPos = entity.actualLocation.trackingCell(entity.visibility)
        val fromViewerWhitelist = entity.actualViewerWhitelist
        val fromViewerBlacklist = entity.actualViewerBlacklist
        val packets = entity.flush()
        val toPos = entity.actualLocation.trackingCell(entity.visibility)
        val removePacket = entity.graphRemovePacket
        var spawnPacket: ClientboundBundlePacket? = null

        if (toPos != fromPos)
            moveTrackingCellEntity(bucket, entity, fromPos, toPos)

        val viewersByCell = viewersByCell(bucket)
        val fromViewers = viewersByCell[fromPos]
        val toViewers = viewersByCell[toPos]
        val candidates = HashSet<Player>()
        fromViewers?.let(candidates::addAll)
        toViewers?.let(candidates::addAll)
        for (viewer in candidates) {
            val wasVisible = (fromViewers != null && viewer in fromViewers) &&
                    isAllowedViewer(fromViewerWhitelist, fromViewerBlacklist, viewer)
            val isVisible = (toViewers != null && viewer in toViewers) &&
                    isAllowedViewer(entity.actualViewerWhitelist, entity.actualViewerBlacklist, viewer)
            when {
                wasVisible && !isVisible -> {
                    viewer.send(removePacket)
                    entity.runDespawnHandlers(viewer)
                }

                !wasVisible && isVisible -> {
                    viewer.send(spawnPacket ?: entity.spawnBundlePacket.also { spawnPacket = it })
                    entity.runSpawnHandlers(viewer)
                }

                wasVisible && packets.isNotEmpty() -> viewer.send(packets)
            }
        }
    }

    private fun handlePlayerViewChange(player: Player, to: PlayerViewSnapshot?) {
        val oldState = playerStates[player]
        if (oldState == null && to == null)
            return

        if (to == null) {
            val removedIds = IntArrayList()
            val despawnedEntities = ArrayList<PacketEntityImpl<*>>()

            updateViewerIndex(
                player,
                sectionViewers,
                oldState!!.viewRegion.sectionCenter,
                oldState.viewRegion.range,
                null,
                0
            )
            updateViewerIndex(
                player,
                nearViewers,
                oldState.viewRegion.nearCenter,
                oldState.viewRegion.maxRange(PacketEntityVisibility.NEAR),
                null,
                0
            )

            forEachVisibleTrackingCellDifference(oldState.viewRegion, null, PacketEntityVisibility.NEAR) { cell ->
                collectDespawns(TrackingBucket.NEAR, cell, player, removedIds, despawnedEntities)
            }
            forEachVisibleTrackingCellDifference(oldState.viewRegion, null, PacketEntityVisibility.STANDARD) { cell ->
                collectDespawns(TrackingBucket.STANDARD_UNCULLED, cell, player, removedIds, despawnedEntities)
            }
            forEachRemovedCulledCell(oldState, null, true, null) { cell ->
                removeTrackingCellViewer(occludedSectionViewers, cell, player)
                collectDespawns(TrackingBucket.STANDARD_CULLED, cell, player, removedIds, despawnedEntities)
            }

            flushDespawns(player, removedIds, despawnedEntities)
            playerStates -= player
            return
        }

        val newBypass = to.spectatorBypass || !localCullingConfig.sectionOcclusionEnabled
        val newStartExitMask = if (newBypass) {
            ALL_FACES_MASK
        } else {
            occlusionIndex.computeStartExitFaces(
                to.viewRegion.sectionCenter,
                to.eyeBlockX, to.eyeBlockY, to.eyeBlockZ,
                to.feetBlockX, to.feetBlockY, to.feetBlockZ
            )
        }

        if (
            oldState != null &&
            oldState.viewRegion == to.viewRegion &&
            oldState.effectiveBypass == newBypass &&
            oldState.startExitFaceMask == newStartExitMask
        ) {
            oldState.updatePositionFrom(to)
            return
        }

        val oldRegion = oldState?.viewRegion
        val newRegion = to.viewRegion

        if (oldRegion != newRegion) {
            updateViewerIndex(
                player,
                sectionViewers,
                oldRegion?.sectionCenter,
                oldRegion?.range ?: 0,
                newRegion.sectionCenter,
                newRegion.range
            )
            updateViewerIndex(
                player,
                nearViewers,
                oldRegion?.nearCenter,
                oldRegion?.maxRange(PacketEntityVisibility.NEAR) ?: 0,
                newRegion.nearCenter,
                newRegion.maxRange(PacketEntityVisibility.NEAR)
            )
        }

        val newOccludedVisible = if (newBypass) {
            null
        } else {
            occlusionCuller.computeVisibleSections(
                occlusionIndex,
                newRegion.sectionCenter,
                newRegion.maxRange(PacketEntityVisibility.STANDARD),
                newStartExitMask,
                localCullingConfig.alwaysVisibleRadius
            )
        }

        val removedIds = IntArrayList()
        val despawnedEntities = ArrayList<PacketEntityImpl<*>>()

        if (oldRegion != newRegion) {
            forEachVisibleTrackingCellDifference(oldRegion, newRegion, PacketEntityVisibility.NEAR) { cell ->
                collectDespawns(TrackingBucket.NEAR, cell, player, removedIds, despawnedEntities)
            }
            forEachVisibleTrackingCellDifference(oldRegion, newRegion, PacketEntityVisibility.STANDARD) { cell ->
                collectDespawns(TrackingBucket.STANDARD_UNCULLED, cell, player, removedIds, despawnedEntities)
            }
        }

        forEachRemovedCulledCell(oldState, newRegion, newBypass, newOccludedVisible) { cell ->
            removeTrackingCellViewer(occludedSectionViewers, cell, player)
            collectDespawns(TrackingBucket.STANDARD_CULLED, cell, player, removedIds, despawnedEntities)
        }

        flushDespawns(player, removedIds, despawnedEntities)

        if (oldRegion != newRegion) {
            forEachVisibleTrackingCellDifference(newRegion, oldRegion, PacketEntityVisibility.NEAR) { cell ->
                spawnBucketEntities(TrackingBucket.NEAR, cell, player)
            }
            forEachVisibleTrackingCellDifference(newRegion, oldRegion, PacketEntityVisibility.STANDARD) { cell ->
                spawnBucketEntities(TrackingBucket.STANDARD_UNCULLED, cell, player)
            }
        }

        forEachAddedCulledCell(oldState, newRegion, newBypass, newOccludedVisible) { cell ->
            occludedSectionViewers.getOrPut(cell, ::HashSet) += player
            spawnBucketEntities(TrackingBucket.STANDARD_CULLED, cell, player)
        }

        if (oldState == null) {
            playerStates[player] = PlayerTrackingState(
                viewRegion = newRegion,
                eyeBlockX = to.eyeBlockX,
                eyeBlockY = to.eyeBlockY,
                eyeBlockZ = to.eyeBlockZ,
                feetBlockX = to.feetBlockX,
                feetBlockY = to.feetBlockY,
                feetBlockZ = to.feetBlockZ,
                spectatorBypass = to.spectatorBypass,
                effectiveBypass = newBypass,
                startExitFaceMask = newStartExitMask,
                occludedVisibleSections = newOccludedVisible
            )
        } else {
            oldState.viewRegion = newRegion
            oldState.updatePositionFrom(to)
            oldState.effectiveBypass = newBypass
            oldState.startExitFaceMask = newStartExitMask
            oldState.occludedVisibleSections = newOccludedVisible
        }
    }

    private fun recomputePlayerOcclusion(player: Player, state: PlayerTrackingState) {
        val newBypass = state.spectatorBypass || !localCullingConfig.sectionOcclusionEnabled
        val newStartExitMask = if (newBypass) {
            ALL_FACES_MASK
        } else {
            occlusionIndex.computeStartExitFaces(
                state.viewRegion.sectionCenter,
                state.eyeBlockX, state.eyeBlockY, state.eyeBlockZ,
                state.feetBlockX, state.feetBlockY, state.feetBlockZ
            )
        }

        if (state.effectiveBypass && newBypass)
            return

        val newOccludedVisible = if (newBypass) {
            null
        } else {
            occlusionCuller.computeVisibleSections(
                occlusionIndex,
                state.viewRegion.sectionCenter,
                state.viewRegion.maxRange(PacketEntityVisibility.STANDARD),
                newStartExitMask,
                localCullingConfig.alwaysVisibleRadius
            )
        }

        val removedIds = IntArrayList()
        val despawnedEntities = ArrayList<PacketEntityImpl<*>>()

        forEachRemovedCulledCell(state, state.viewRegion, newBypass, newOccludedVisible) { cell ->
            removeTrackingCellViewer(occludedSectionViewers, cell, player)
            collectDespawns(TrackingBucket.STANDARD_CULLED, cell, player, removedIds, despawnedEntities)
        }

        flushDespawns(player, removedIds, despawnedEntities)

        forEachAddedCulledCell(state, state.viewRegion, newBypass, newOccludedVisible) { cell ->
            occludedSectionViewers.getOrPut(cell, ::HashSet) += player
            spawnBucketEntities(TrackingBucket.STANDARD_CULLED, cell, player)
        }

        state.effectiveBypass = newBypass
        state.startExitFaceMask = newStartExitMask
        state.occludedVisibleSections = newOccludedVisible
    }

    private fun forEachRemovedCulledCell(
        oldState: PlayerTrackingState?,
        newRegion: PlayerViewRegion?,
        newBypass: Boolean,
        newVisible: HashSet<TrackingCell>?,
        action: (TrackingCell) -> Unit
    ) {
        if (oldState == null)
            return

        if (!oldState.effectiveBypass) {
            val oldVisible = oldState.occludedVisibleSections ?: return
            for (cell in oldVisible) {
                val stillVisible = when {
                    newRegion == null -> false
                    newBypass -> cell.isVisibleFrom(
                        newRegion.sectionCenter,
                        PacketEntityVisibility.STANDARD,
                        newRegion.range
                    )

                    else -> cell in newVisible!!
                }
                if (!stillVisible)
                    action(cell)
            }
        } else {
            when {
                newRegion == null ->
                    forEachVisibleTrackingCellDifference(
                        oldState.viewRegion,
                        null,
                        PacketEntityVisibility.STANDARD,
                        action
                    )

                newBypass ->
                    forEachVisibleTrackingCellDifference(
                        oldState.viewRegion,
                        newRegion,
                        PacketEntityVisibility.STANDARD,
                        action
                    )

                else -> {
                    val range = oldState.viewRegion.maxRange(PacketEntityVisibility.STANDARD)
                    forEachTrackingCellInRange(oldState.viewRegion.sectionCenter, range) { cell ->
                        if (cell !in newVisible!!)
                            action(cell)
                    }
                }
            }
        }
    }

    private fun forEachAddedCulledCell(
        oldState: PlayerTrackingState?,
        newRegion: PlayerViewRegion?,
        newBypass: Boolean,
        newVisible: HashSet<TrackingCell>?,
        action: (TrackingCell) -> Unit
    ) {
        if (newRegion == null)
            return

        if (!newBypass) {
            val visible = newVisible ?: return
            for (cell in visible) {
                val wasVisible = when {
                    oldState == null -> false
                    oldState.effectiveBypass -> cell.isVisibleFrom(
                        oldState.viewRegion.sectionCenter,
                        PacketEntityVisibility.STANDARD,
                        oldState.viewRegion.range
                    )

                    else -> cell in oldState.occludedVisibleSections!!
                }
                if (!wasVisible)
                    action(cell)
            }
        } else {
            when {
                oldState == null ->
                    forEachVisibleTrackingCellDifference(newRegion, null, PacketEntityVisibility.STANDARD, action)

                oldState.effectiveBypass ->
                    forEachVisibleTrackingCellDifference(
                        newRegion,
                        oldState.viewRegion,
                        PacketEntityVisibility.STANDARD,
                        action
                    )

                else -> {
                    val oldVisible = oldState.occludedVisibleSections!!
                    val range = newRegion.maxRange(PacketEntityVisibility.STANDARD)
                    forEachTrackingCellInRange(newRegion.sectionCenter, range) { cell ->
                        if (cell !in oldVisible)
                            action(cell)
                    }
                }
            }
        }
    }

    private fun collectDespawns(
        bucket: TrackingBucket,
        cell: TrackingCell,
        player: Player,
        removedIds: IntArrayList,
        despawnedEntities: MutableList<PacketEntityImpl<*>>
    ) {
        entitiesAt(bucket, cell)?.forEach { entity ->
            if (isAllowedViewer(entity.actualViewerWhitelist, entity.actualViewerBlacklist, player)) {
                entity.graphEntities.forEach { removedIds.add(it.id) }
                if (entity.despawnHandlers.isNotEmpty())
                    despawnedEntities += entity
            }
        }
    }

    private fun flushDespawns(
        player: Player,
        removedIds: IntArrayList,
        despawnedEntities: List<PacketEntityImpl<*>>
    ) {
        if (!removedIds.isEmpty) {
            player.send(ClientboundRemoveEntitiesPacket(removedIds))
        }
        for (entity in despawnedEntities) {
            entity.runDespawnHandlers(player)
        }
    }

    private fun spawnBucketEntities(bucket: TrackingBucket, cell: TrackingCell, player: Player) {
        entitiesAt(bucket, cell)?.forEach { entity ->
            if (isAllowedViewer(entity.actualViewerWhitelist, entity.actualViewerBlacklist, player)) {
                player.send(entity.spawnBundlePacket)
                entity.runSpawnHandlers(player)
            }
        }
    }

    private fun collectPlayerStats(player: Player): PlayerCullingStats? {
        val state = playerStates[player] ?: return null
        val range = state.viewRegion.maxRange(PacketEntityVisibility.STANDARD)
        val side = range * 2 + 1
        val totalInRangeSections = side * side * side

        val visibleSections: Int
        var visibleCulledEntities = 0
        var hiddenCulledEntities = 0
        var visibleUnculledEntities = 0
        var visibleNearEntities = 0

        if (state.effectiveBypass) {
            visibleSections = totalInRangeSections
            forEachTrackingCellInRange(state.viewRegion.sectionCenter, range) { cell ->
                entitiesAt(TrackingBucket.STANDARD_CULLED, cell)?.forEach { entity ->
                    if (isAllowedViewer(entity.actualViewerWhitelist, entity.actualViewerBlacklist, player))
                        visibleCulledEntities++
                }
                entitiesAt(TrackingBucket.STANDARD_UNCULLED, cell)?.forEach { entity ->
                    if (isAllowedViewer(entity.actualViewerWhitelist, entity.actualViewerBlacklist, player))
                        visibleUnculledEntities++
                }
            }
        } else {
            val occludedVisible = state.occludedVisibleSections!!
            visibleSections = occludedVisible.size
            forEachTrackingCellInRange(state.viewRegion.sectionCenter, range) { cell ->
                val isVisible = cell in occludedVisible
                entitiesAt(TrackingBucket.STANDARD_CULLED, cell)?.forEach { entity ->
                    if (isAllowedViewer(entity.actualViewerWhitelist, entity.actualViewerBlacklist, player)) {
                        if (isVisible) visibleCulledEntities++ else hiddenCulledEntities++
                    }
                }
                entitiesAt(TrackingBucket.STANDARD_UNCULLED, cell)?.forEach { entity ->
                    if (isAllowedViewer(entity.actualViewerWhitelist, entity.actualViewerBlacklist, player))
                        visibleUnculledEntities++
                }
            }
        }

        forEachTrackingCellInRange(
            state.viewRegion.nearCenter,
            state.viewRegion.maxRange(PacketEntityVisibility.NEAR)
        ) { cell ->
            entitiesAt(TrackingBucket.NEAR, cell)?.forEach { entity ->
                if (isAllowedViewer(entity.actualViewerWhitelist, entity.actualViewerBlacklist, player))
                    visibleNearEntities++
            }
        }

        return PlayerCullingStats(
            renderDistance = state.viewRegion.range,
            occlusionBypassed = state.effectiveBypass,
            totalInRangeSections = totalInRangeSections,
            visibleSections = visibleSections,
            culledSections = (totalInRangeSections - visibleSections).coerceAtLeast(0),
            visibleCulledEntities = visibleCulledEntities,
            hiddenCulledEntities = hiddenCulledEntities,
            visibleUnculledEntities = visibleUnculledEntities,
            visibleNearEntities = visibleNearEntities
        )
    }

    private fun collectWorldStats(): WorldCullingStats {
        fun countBucket(bucket: TrackingBucket): Int =
            trackingCellEntities[bucket]?.values?.sumOf(HashSet<PacketEntityImpl<*>>::size) ?: 0

        return WorldCullingStats(
            sectionOcclusionEnabled = localCullingConfig.sectionOcclusionEnabled,
            alwaysVisibleRadius = localCullingConfig.alwaysVisibleRadius,
            trackedSections = occlusionIndex.trackedSectionCount,
            opaqueSections = occlusionIndex.opaqueSectionCount,
            mixedSections = occlusionIndex.mixedSectionCount,
            totalStandardCulledEntities = countBucket(TrackingBucket.STANDARD_CULLED),
            totalStandardUnculledEntities = countBucket(TrackingBucket.STANDARD_UNCULLED),
            totalNearEntities = countBucket(TrackingBucket.NEAR)
        )
    }

    private fun updateViewerIndex(
        player: Player,
        viewersByCell: HashMap<TrackingCell, HashSet<Player>>,
        fromCenter: TrackingCell?,
        fromRange: Int,
        toCenter: TrackingCell?,
        toRange: Int
    ) {
        when {
            fromCenter == null && toCenter != null ->
                forEachTrackingCellInRange(toCenter, toRange) {
                    viewersByCell.getOrPut(it, ::HashSet) += player
                }

            fromCenter != null && toCenter == null ->
                forEachTrackingCellInRange(fromCenter, fromRange) {
                    removeTrackingCellViewer(viewersByCell, it, player)
                }

            fromCenter != null && toCenter != null -> {
                forEachTrackingCellInRangeDifference(toCenter, toRange, fromCenter, fromRange) {
                    viewersByCell.getOrPut(it, ::HashSet) += player
                }
                forEachTrackingCellInRangeDifference(fromCenter, fromRange, toCenter, toRange) {
                    removeTrackingCellViewer(viewersByCell, it, player)
                }
            }

            else -> throw AssertionError()
        }
    }

    private fun forEachVisibleTrackingCellDifference(
        region: PlayerViewRegion?,
        excludedRegion: PlayerViewRegion?,
        visibility: PacketEntityVisibility,
        run: (TrackingCell) -> Unit
    ) {
        if (region == null)
            return

        val center = region.center(visibility)
        val minRange = visibility.minRange
        val maxRange = region.maxRange(visibility)
        if (excludedRegion == null) {
            forEachTrackingCellInDonut(center, minRange, maxRange, run)
        } else {
            val excludedMinRange = visibility.minRange
            val excludedMaxRange = excludedRegion.maxRange(visibility)
            forEachTrackingCellInDonutDifference(
                center, minRange, maxRange,
                excludedRegion.center(visibility), excludedMinRange, excludedMaxRange,
                run
            )
        }
    }

    private fun moveTrackingCellEntity(
        bucket: TrackingBucket,
        entity: PacketEntityImpl<*>,
        from: TrackingCell,
        to: TrackingCell
    ) {
        removeTrackingCellEntity(bucket, from, entity)
        entitiesByCell(bucket).getOrPut(to, ::HashSet) += entity
    }

    private fun removeTrackingCellViewer(
        viewersByCell: HashMap<TrackingCell, HashSet<Player>>,
        cell: TrackingCell,
        player: Player
    ) {
        val viewers = viewersByCell[cell]
            ?: return
        viewers.remove(player)
        if (viewers.isEmpty())
            viewersByCell -= cell
    }

    private fun removeTrackingCellEntity(bucket: TrackingBucket, cell: TrackingCell, entity: PacketEntityImpl<*>) {
        val entitiesByCell = entitiesByCell(bucket)
        val entities = entitiesByCell[cell]
            ?: return
        entities.remove(entity)
        if (entities.isEmpty())
            entitiesByCell -= cell
    }

    private fun entitiesByCell(
        bucket: TrackingBucket
    ): HashMap<TrackingCell, HashSet<PacketEntityImpl<*>>> =
        trackingCellEntities.getOrPut(bucket, ::HashMap)

    private fun entitiesAt(
        bucket: TrackingBucket,
        cell: TrackingCell
    ): Set<PacketEntityImpl<*>>? =
        trackingCellEntities[bucket]?.get(cell)

    private fun viewersByCell(
        bucket: TrackingBucket
    ): HashMap<TrackingCell, HashSet<Player>> = when (bucket) {
        TrackingBucket.STANDARD_CULLED -> occludedSectionViewers
        TrackingBucket.STANDARD_UNCULLED -> sectionViewers
        TrackingBucket.NEAR -> nearViewers
    }

    private fun isAllowedViewer(viewerWhitelist: Set<UUID>?, viewerBlacklist: Set<UUID>, player: Player): Boolean {
        val uuid = player.uniqueId
        return uuid !in viewerBlacklist && (viewerWhitelist == null || uuid in viewerWhitelist)
    }

    companion object : Listener, PacketListener {

        lateinit var logger: Logger private set
        private lateinit var plugin: JavaPlugin
        private val managers = ConcurrentHashMap<World, PacketEntityManager>()
        private val mainThreadQueue = ConcurrentLinkedQueue<() -> Unit>()

        @Volatile
        private var cullingConfig: PacketEntityCullingConfig = PacketEntityCullingConfig()

        @Volatile
        private var opaqueOccluderPredicate: (BlockState) -> Boolean = { state ->
            state.isSolidRender && state.canOcclude()
        }

        fun init(plugin: JavaPlugin) {
            this.plugin = plugin
            logger = plugin.componentLogger

            Bukkit.getWorlds().forEach(::indexLoadedChunks)

            Bukkit.getOnlinePlayers().forEach { player ->
                get(player.world).queueViewChange(PlayerViewChange(player, player.viewSnapshot()))
            }

            Bukkit.getPluginManager().registerEvents(this, plugin)
            registerPacketListener()

            Bukkit.getScheduler().runTaskTimer(plugin, Runnable {
                generateSequence { mainThreadQueue.poll() }
                    .forEach {
                        try {
                            it()
                        } catch (t: Throwable) {
                            logger.error("Exception in PacketEntityManager main thread task", t)
                        }
                    }
            }, 1L, 1L)
        }

        operator fun get(world: World): PacketEntityManager =
            managers.computeIfAbsent(world) { w ->
                PacketEntityManager(w).also { manager ->
                    if (::plugin.isInitialized) {
                        if (Bukkit.isPrimaryThread()) {
                            indexLoadedChunksInto(w, manager)
                        } else {
                            Bukkit.getScheduler().runTask(plugin, Runnable { indexLoadedChunksInto(w, manager) })
                        }
                    }
                }
            }

        fun configureCulling(
            config: PacketEntityCullingConfig,
            isOpaqueOccluder: ((BlockState) -> Boolean)? = null
        ) {
            val predicateChanged = isOpaqueOccluder != null && isOpaqueOccluder !== opaqueOccluderPredicate
            if (isOpaqueOccluder != null)
                opaqueOccluderPredicate = isOpaqueOccluder
            cullingConfig = config

            managers.values.forEach { it.queueOcclusionEvent(WorldOcclusionEvent.ConfigUpdate(config)) }

            if (predicateChanged && ::plugin.isInitialized) {
                val rebuild = Runnable {
                    Bukkit.getWorlds().forEach { world ->
                        val manager = managers[world] ?: return@forEach
                        manager.queueOcclusionEvent(WorldOcclusionEvent.ClearIndex)
                        indexLoadedChunksInto(world, manager)
                    }
                }
                if (Bukkit.isPrimaryThread()) rebuild.run()
                else Bukkit.getScheduler().runTask(plugin, rebuild)
            }
        }

        fun handleBlockStateChange(
            world: World,
            x: Int,
            y: Int,
            z: Int,
            oldState: BlockState,
            newState: BlockState
        ) {
            val predicate = opaqueOccluderPredicate
            val oldOpaque = predicate(oldState)
            val newOpaque = predicate(newState)
            if (oldOpaque == newOpaque)
                return
            managers[world]?.queueOcclusionEvent(WorldOcclusionEvent.BlockChange(x, y, z, newOpaque))
        }

        fun getPlayerCullingStats(player: Player): PlayerCullingStats? =
            managers[player.world]?.queryWorker { collectPlayerStats(player) }

        fun getWorldCullingStats(world: World): WorldCullingStats? =
            managers[world]?.queryWorker { collectWorldStats() }

        private fun indexLoadedChunks(world: World) {
            val manager = managers[world] ?: return
            indexLoadedChunksInto(world, manager)
        }

        private fun indexLoadedChunksInto(world: World, manager: PacketEntityManager) {
            val level = (world as CraftWorld).handle
            val predicate = opaqueOccluderPredicate
            for (chunk in world.loadedChunks) {
                val nmsChunk = level.getChunkIfLoaded(chunk.x, chunk.z) ?: continue
                val snapshot = captureChunkOcclusionSnapshot(nmsChunk, predicate)
                manager.queueOcclusionEvent(WorldOcclusionEvent.ChunkLoad(snapshot))
            }
        }

        private fun indexChunk(chunk: Chunk) {
            val manager = managers[chunk.world] ?: return
            val level = (chunk.world as CraftWorld).handle
            val nmsChunk = level.getChunkIfLoaded(chunk.x, chunk.z) ?: return
            val snapshot = captureChunkOcclusionSnapshot(nmsChunk, opaqueOccluderPredicate)
            manager.queueOcclusionEvent(WorldOcclusionEvent.ChunkLoad(snapshot))
        }

        fun queueRenderDistanceChange(player: Player, to: Int) {
            get(player.world).queueViewChange(PlayerViewChange(player, player.viewSnapshot(range = to)))
        }

        fun queueResendAll(player: Player) {
            val manager = get(player.world)
            val snapshot = player.viewSnapshot()
            manager.queueViewChange(PlayerViewChange(player, null))
            manager.queueViewChange(PlayerViewChange(player, snapshot))
        }

        fun queueMainThreadTask(run: () -> Unit) {
            mainThreadQueue += run
        }

        private fun getEntity(player: Player, entityId: Int): PacketEntityNodeImpl<*>? =
            managers[player.world]?.getEntity(entityId)

        @JvmStatic
        fun handleAttack(player: Player, entityId: Int): Boolean {
            val entity = getEntity(player, entityId)
                ?: return false
            entity.runAttackHandlers(player)
            return true
        }

        @JvmStatic
        fun handleInteract(
            player: Player,
            entityId: Int,
            interactionHand: InteractionHand,
            location: Vec3
        ): InteractionResult? {
            val entity = getEntity(player, entityId)
                ?: return null

            val hand = CraftEquipmentSlot.getHand(interactionHand)
            val result = entity.runInteractHandlers(
                player,
                hand,
                Vector3d(location.x, location.y, location.z)
            )
            if (result is InteractionResult.Success)
                result.performActions(player, hand)
            return result
        }

        @PacketHandler
        private fun handleInteract(event: ServerboundInteractPacketEvent) {
            val manager = managers[event.player.world] ?: return
            val entity = manager.getEntity(event.entityId) ?: return
            entity.runInteractAsyncHandlers(event)
        }

        @PacketHandler
        private fun handleAttack(event: ServerboundAttackPacketEvent) {
            val manager = managers[event.player.world] ?: return
            val entity = manager.getEntity(event.entityId) ?: return
            entity.runAttackAsyncHandlers(event)
        }

        @PacketHandler
        private fun handlePick(event: ServerboundPickItemFromEntityPacketEvent) {
            val manager = managers[event.player.world] ?: return
            val entity = manager.getEntity(event.id) ?: return
            entity.runPickAsyncHandlers(event)
        }

        @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
        private fun handleMove(event: PlayerMoveEvent) {
            handleMove(event.player, event.from, event.to)
        }

        @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
        private fun handleTeleport(event: PlayerTeleportEvent) {
            handleMove(event.player, event.from, event.to)
        }

        @EventHandler(priority = EventPriority.MONITOR)
        private fun handleSpawn(event: PlayerRespawnEvent) {
            handleMove(event.player, event.player.location, event.respawnLocation)
        }

        @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
        private fun handleGameModeChange(event: PlayerGameModeChangeEvent) {
            val player = event.player
            get(player.world).queueViewChange(
                PlayerViewChange(
                    player,
                    player.viewSnapshot(gameMode = event.newGameMode)
                )
            )
        }

        private fun handleMove(player: Player, from: Location, to: Location) {
            val fromWorld = from.world
            val toWorld = to.world

            require(fromWorld != null)
            require(toWorld != null)

            val range = player.packetEntityRenderDistance
            val fromRegion = from.playerViewRegion(range)
            val toRegion = to.playerViewRegion(range)

            if (fromWorld == toWorld && fromRegion == toRegion) {
                if (!cullingConfig.sectionOcclusionEnabled || player.gameMode == GameMode.SPECTATOR)
                    return
                val eyeHeight = player.eyeHeight
                val sameBlock = from.blockX == to.blockX &&
                        from.blockY == to.blockY &&
                        from.blockZ == to.blockZ &&
                        floor(from.y + eyeHeight).toInt() == floor(to.y + eyeHeight).toInt()
                if (sameBlock)
                    return
            }

            val toSnapshot = player.viewSnapshot(to, range)
            if (fromWorld != toWorld) {
                get(fromWorld).queueViewChange(PlayerViewChange(player, null))
                get(toWorld).queueViewChange(PlayerViewChange(player, toSnapshot))
            } else {
                get(fromWorld).queueViewChange(PlayerViewChange(player, toSnapshot))
            }
        }

        @EventHandler(priority = EventPriority.MONITOR)
        private fun handleJoin(event: PlayerJoinEvent) {
            val player = event.player
            get(player.world).queueViewChange(PlayerViewChange(player, player.viewSnapshot()))
        }

        @EventHandler(priority = EventPriority.MONITOR)
        private fun handleQuit(event: PlayerQuitEvent) {
            val player = event.player
            get(player.world).queueViewChange(PlayerViewChange(player, null))
        }

        @EventHandler(priority = EventPriority.MONITOR)
        private fun handleChunkLoad(event: ChunkLoadEvent) {
            indexChunk(event.chunk)
        }

        @EventHandler(priority = EventPriority.MONITOR)
        private fun handleChunkUnload(event: ChunkUnloadEvent) {
            managers[event.world]?.queueOcclusionEvent(
                WorldOcclusionEvent.ChunkUnload(event.chunk.x, event.chunk.z)
            )
        }

        @EventHandler(priority = EventPriority.MONITOR)
        private fun handleWorldUnload(event: WorldUnloadEvent) {
            managers.remove(event.world)?.shutdown()
        }

    }

}
