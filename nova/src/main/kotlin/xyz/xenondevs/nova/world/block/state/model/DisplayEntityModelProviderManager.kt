package xyz.xenondevs.nova.world.block.state.model

import com.destroystokyo.paper.event.entity.EntityAddToWorldEvent
import com.destroystokyo.paper.event.entity.EntityRemoveFromWorldEvent
import io.papermc.paper.math.BlockPosition
import io.papermc.paper.math.Position.block
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap
import it.unimi.dsi.fastutil.longs.LongOpenHashSet
import net.minecraft.core.BlockPos
import net.minecraft.core.Direction as NmsDirection
import net.minecraft.server.level.ServerLevel
import net.minecraft.world.level.block.state.BlockState
import org.bukkit.Bukkit
import org.bukkit.Chunk
import org.bukkit.Location
import org.bukkit.World
import org.bukkit.block.Block
import org.bukkit.entity.Display.Brightness
import org.bukkit.entity.Entity
import org.bukkit.entity.FallingBlock
import org.bukkit.entity.Player
import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority
import org.bukkit.event.Listener
import org.bukkit.event.world.ChunkLoadEvent
import org.bukkit.event.world.ChunkUnloadEvent
import org.bukkit.event.world.WorldUnloadEvent
import xyz.xenondevs.commons.collections.mapToIntArray
import xyz.xenondevs.commons.provider.Provider
import xyz.xenondevs.nova.LOGGER
import xyz.xenondevs.nova.initialize.InternalInit
import xyz.xenondevs.nova.packetentity.PacketBlockDisplay
import xyz.xenondevs.nova.packetentity.PacketInteraction
import xyz.xenondevs.nova.packetentity.PacketItemDisplay
import xyz.xenondevs.nova.packetentity.isGlowing
import xyz.xenondevs.nova.resources.ResourceGeneration
import xyz.xenondevs.nova.resources.lookup.ResourceLookups
import xyz.xenondevs.nova.util.levelChunk
import xyz.xenondevs.nova.util.nmsEntity
import xyz.xenondevs.nova.util.nmsPos
import xyz.xenondevs.nova.util.registerEvents
import xyz.xenondevs.nova.util.runTask
import xyz.xenondevs.nova.util.runTaskTimer
import xyz.xenondevs.nova.util.serverLevel
import xyz.xenondevs.nova.world.ChunkPos
import xyz.xenondevs.nova.world.block.NovaBlock
import xyz.xenondevs.nova.world.pos
import java.util.*
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

internal data class DisplayBlockCullingStats(
    val buriedCullingEnabled: Boolean,
    val totalDisplayBlocks: Int,
    val activeDisplayBlocks: Int,
    val buriedDisplayBlocks: Int
)

private class DisplayEntities(
    val provider: DisplayEntityBlockModelProvider,
    val displayEntities: List<PacketItemDisplay>,
    val colliderEntities: List<PacketBlockDisplay>,
    val interactionEntities: List<PacketInteraction>
) {

    fun despawn() {
        displayEntities.forEach(PacketItemDisplay::despawn)
        colliderEntities.forEach(PacketBlockDisplay::despawn)
        interactionEntities.forEach(PacketInteraction::despawn)
    }

}

private class TrackedDisplayBlock(
    val provider: DisplayEntityBlockModelProvider,
    var buried: Boolean,
    var entities: DisplayEntities?
) {

    fun despawn() {
        entities?.despawn()
        entities = null
    }

}

private class FallingBlockModel(
    private val displays: List<PacketItemDisplay>,
    private val passengers: AtomicReference<IntArray>
) {

    init {
        displays.forEach(PacketItemDisplay::spawn)
    }

    fun update(location: Location, viewers: Set<UUID>, realPassengers: IntArray) {
        passengers.set(realPassengers)
        displays.forEach { display ->
            display.location = location
            display.viewerWhitelist = viewers
        }
    }

    fun detach() {
        displays.forEach(PacketItemDisplay::despawn)
    }

}

internal class DisplayEntityModelProviderManager private constructor(private val world: World) {

    private val worldId = world.uid
    private val executor = Executors.newSingleThreadExecutor { task ->
        Thread(task, "Nova DisplayEntityManager - ${world.key.asString()}")
    }

    // Main-thread-only index of tracked display-entity block positions for O(1) neighbor buried checks
    private val mainThreadProviders = Long2ObjectOpenHashMap<DisplayEntityBlockModelProvider>()
    private val mainThreadPositionsByChunk = HashMap<ChunkPos, LongOpenHashSet>()

    // Executor-thread-only state
    private val entitiesByChunk = HashMap<ChunkPos, HashMap<BlockPosition, TrackedDisplayBlock>>()
    private val displayEntities = ConcurrentHashMap<BlockPosition, List<PacketItemDisplay>>()
    private val fallingBlocks = Int2ObjectOpenHashMap<FallingBlockModel>()

    private val totalTrackedBlocks = AtomicInteger(0)
    private val buriedTrackedBlocks = AtomicInteger(0)

    @Volatile
    private var closed = false

    fun submit(task: () -> Unit) {
        if (closed)
            return
        executor.execute {
            try {
                task()
            } catch (t: Throwable) {
                LOGGER.error("Exception in display entity manager for ${world.key.asString()}", t)
            }
        }
    }

    fun load(
        pos: BlockPosition,
        provider: DisplayEntityBlockModelProvider,
        buried: Boolean,
        brightness: Brightness?
    ): Unit = submit {
        val chunkPos = ChunkPos(worldId, pos.blockX() shr 4, pos.blockZ() shr 4)
        val blocks = entitiesByChunk.getOrPut(chunkPos, ::HashMap)
        val previous = blocks[pos]

        if (previous == null) {
            totalTrackedBlocks.incrementAndGet()
            if (buried)
                buriedTrackedBlocks.incrementAndGet()
        } else if (previous.buried != buried) {
            if (buried) buriedTrackedBlocks.incrementAndGet()
            else buriedTrackedBlocks.decrementAndGet()
        }

        if (buried) {
            previous?.despawn()
            blocks[pos] = TrackedDisplayBlock(provider, buried = true, entities = null)
            displayEntities.remove(pos)
            return@submit
        }

        val previousEntities = previous?.entities
        val entities = materializeEntities(pos, provider, previousEntities, brightness)
        blocks[pos] = TrackedDisplayBlock(provider, buried = false, entities = entities)
        displayEntities[pos] = entities.displayEntities.toList()
    }

    fun setBuried(pos: BlockPosition, buried: Boolean, brightness: Brightness?): Unit = submit {
        val chunkPos = ChunkPos(worldId, pos.blockX() shr 4, pos.blockZ() shr 4)
        val tracked = entitiesByChunk[chunkPos]?.get(pos) ?: return@submit
        if (tracked.buried == buried)
            return@submit

        if (buried) {
            tracked.despawn()
            tracked.buried = true
            displayEntities.remove(pos)
            buriedTrackedBlocks.incrementAndGet()
        } else {
            val entities = materializeEntities(pos, tracked.provider, null, brightness)
            tracked.buried = false
            tracked.entities = entities
            displayEntities[pos] = entities.displayEntities.toList()
            buriedTrackedBlocks.decrementAndGet()
        }
    }

    private fun materializeEntities(
        pos: BlockPosition,
        provider: DisplayEntityBlockModelProvider,
        previous: DisplayEntities?,
        brightness: Brightness?
    ): DisplayEntities {
        val displays = provider.createDisplayEntities(world, pos, previous?.displayEntities.orEmpty(), brightness)
        val colliders = if (previous?.provider?.info?.extraColliders == provider.info.extraColliders) {
            previous.colliderEntities
        } else {
            previous?.colliderEntities?.forEach(PacketBlockDisplay::despawn)
            provider.createColliderEntities(world, pos)
        }
        val interactions = if (previous?.provider?.info?.extraHitboxes == provider.info.extraHitboxes) {
            previous.interactionEntities
        } else {
            previous?.interactionEntities?.forEach(PacketInteraction::despawn)
            provider.createInteractionEntities(world, pos)
        }
        return DisplayEntities(provider, displays, colliders, interactions)
    }

    fun updateBrightness(pos: BlockPosition, brightness: Brightness?): Unit = submit {
        val chunkPos = ChunkPos(worldId, pos.blockX() shr 4, pos.blockZ() shr 4)
        val tracked = entitiesByChunk[chunkPos]?.get(pos) ?: return@submit
        tracked.entities?.displayEntities?.forEach { it.metadata.brightnessOverride = brightness }
    }

    fun getDisplayEntities(pos: BlockPosition): List<PacketItemDisplay>? = displayEntities[pos]

    fun getCullingStats(): DisplayBlockCullingStats {
        val total = totalTrackedBlocks.get()
        val buried = buriedTrackedBlocks.get().coerceIn(0, total)
        return DisplayBlockCullingStats(
            buriedCullingEnabled = buriedCullingEnabled,
            totalDisplayBlocks = total,
            activeDisplayBlocks = total - buried,
            buriedDisplayBlocks = buried
        )
    }

    fun remove(pos: BlockPosition): Unit = submit {
        val chunkPos = ChunkPos(worldId, pos.blockX() shr 4, pos.blockZ() shr 4)
        val blocks = entitiesByChunk[chunkPos] ?: return@submit
        val removed = blocks.remove(pos) ?: return@submit
        removed.despawn()
        totalTrackedBlocks.decrementAndGet()
        if (removed.buried)
            buriedTrackedBlocks.decrementAndGet()
        displayEntities.remove(pos)
        if (blocks.isEmpty())
            entitiesByChunk.remove(chunkPos)
    }

    fun unloadChunk(chunkPos: ChunkPos): Unit = submit {
        val removedBlocks = entitiesByChunk.remove(chunkPos) ?: return@submit
        var buriedInChunk = 0
        removedBlocks.forEach { [pos, tracked] ->
            tracked.despawn()
            if (tracked.buried)
                buriedInChunk++
            displayEntities.remove(pos)
        }
        totalTrackedBlocks.addAndGet(-removedBlocks.size)
        if (buriedInChunk > 0)
            buriedTrackedBlocks.addAndGet(-buriedInChunk)
    }

    fun setColliderOutlines(enabled: Boolean): Unit = submit {
        entitiesByChunk.values.asSequence()
            .flatMap { it.values }
            .mapNotNull { it.entities }
            .flatMap { it.colliderEntities }
            .flatMap { it.passengers }
            .forEach { it.metadata.isGlowing = enabled }
    }

    fun updateCullingBounds(enabled: Boolean): Unit = submit {
        entitiesByChunk.values.asSequence()
            .flatMap { it.values }
            .mapNotNull { it.entities }
            .forEach { it.provider.updateCullingBounds(it.displayEntities, enabled) }
    }

    fun loadFalling(
        id: Int,
        location: Location,
        height: Float,
        viewers: Set<UUID>,
        passengers: IntArray,
        provider: DisplayEntityBlockModelProvider
    ): Unit = submit {
        if (!fallingBlocks.containsKey(id)) {
            val passengerIds = AtomicReference(passengers)
            val displays = provider.createFallingDisplays(id, location, height, viewers, passengerIds)
            fallingBlocks[id] = FallingBlockModel(displays, passengerIds)
        }
    }

    fun updateFalling(id: Int, location: Location, viewers: Set<UUID>, passengers: IntArray): Unit = submit {
        fallingBlocks[id]?.update(location, viewers, passengers)
    }

    fun unloadFalling(id: Int): Unit = submit {
        fallingBlocks.remove(id)?.detach()
    }

    fun shutdown() {
        closed = true
        mainThreadProviders.clear()
        mainThreadPositionsByChunk.clear()
        try {
            executor.submit {
                entitiesByChunk.values.flatMap { it.values }.forEach(TrackedDisplayBlock::despawn)
                fallingBlocks.values.forEach(FallingBlockModel::detach)
                entitiesByChunk.clear()
                displayEntities.clear()
                fallingBlocks.clear()
                totalTrackedBlocks.set(0)
                buriedTrackedBlocks.set(0)
            }.get()
        } finally {
            executor.shutdown()
        }
    }

    private fun trackMainThread(pos: BlockPos, provider: DisplayEntityBlockModelProvider) {
        val packed = pos.asLong()
        mainThreadProviders.put(packed, provider)
        val chunkPos = ChunkPos(worldId, pos.x shr 4, pos.z shr 4)
        mainThreadPositionsByChunk.getOrPut(chunkPos, ::LongOpenHashSet).add(packed)
    }

    private fun untrackMainThread(pos: BlockPos) {
        val packed = pos.asLong()
        if (mainThreadProviders.remove(packed) == null)
            return
        val chunkPos = ChunkPos(worldId, pos.x shr 4, pos.z shr 4)
        val chunkSet = mainThreadPositionsByChunk[chunkPos] ?: return
        chunkSet.remove(packed)
        if (chunkSet.isEmpty())
            mainThreadPositionsByChunk.remove(chunkPos)
    }

    private fun untrackChunkMainThread(chunkPos: ChunkPos) {
        val chunkSet = mainThreadPositionsByChunk.remove(chunkPos) ?: return
        val iter = chunkSet.iterator()
        while (iter.hasNext()) {
            mainThreadProviders.remove(iter.nextLong())
        }
    }

    private fun getMainThreadProvider(packedPos: Long): DisplayEntityBlockModelProvider? =
        mainThreadProviders.get(packedPos)

    private fun reevaluateAllBuriedStates(level: ServerLevel) {
        if (mainThreadProviders.isEmpty())
            return
        val enabled = buriedCullingEnabled
        val mutablePos = BlockPos.MutableBlockPos()
        val iter = mainThreadProviders.long2ObjectEntrySet().fastIterator()
        while (iter.hasNext()) {
            val entry = iter.next()
            val provider = entry.value
            if (!provider.canBeBuriedCulled)
                continue
            mutablePos.set(entry.longKey)
            val buried = enabled && isBuried(level, mutablePos)
            val brightness = if (buried) null else provider.sampleBrightness(level, mutablePos)
            setBuried(block(mutablePos.x, mutablePos.y, mutablePos.z), buried, brightness)
        }
    }

    companion object : Listener {

        private val managers = ConcurrentHashMap<World, DisplayEntityModelProviderManager>()
        private val fallingBlocks = HashMap<FallingBlock, DisplayEntityModelProviderManager>()
        private val vanillaProviders: Provider<Map<BlockState, DisplayEntityBlockModelProvider>> =
            ResourceLookups.vanillaBlockModelLookup.map { lookup ->
                lookup.entries.associateTo(IdentityHashMap()) { [state, provider] -> state.toBlockState() to provider }
            }

        @Volatile
        private var ready = false

        @Volatile
        private var buriedCullingEnabled = true

        @Volatile
        var tightBoundsEnabled = true
            private set

        @Volatile
        var colliderOutlinesEnabled = false
            set(value) {
                field = value
                managers.values.forEach { it.setColliderOutlines(value) }
            }

        @InternalInit(
            stage = POST_WORLD,
            runAfter = [ResourceGeneration.PostWorld::class, OcclusionCulling::class]
        )
        private fun init() {
            ready = true
            registerEvents()
            Bukkit.getWorlds().forEach { world ->
                world.loadedChunks.forEach(::loadChunk)
                world.entities.asSequence().filterIsInstance<FallingBlock>().forEach(::loadFallingBlock)
            }
            runTaskTimer(0, 1) {
                val iterator = fallingBlocks.iterator()
                while (iterator.hasNext()) {
                    val [entity, manager] = iterator.next()
                    if (entity.isValid) {
                        manager.updateFalling(
                            entity.entityId,
                            entity.location.add(0.0, entity.height, 0.0),
                            entity.trackedBy.mapTo(HashSet(), Player::getUniqueId),
                            entity.passengers.mapToIntArray(Entity::getEntityId)
                        )
                    } else {
                        manager.unloadFalling(entity.entityId)
                        iterator.remove()
                    }
                }
            }
        }

        operator fun get(world: World): DisplayEntityModelProviderManager =
            managers.computeIfAbsent(world, ::DisplayEntityModelProviderManager)

        fun isVanillaDisplayModel(state: BlockState): Boolean =
            ready && vanillaProviders.get().containsKey(state)

        fun getVanillaProvider(state: BlockState): DisplayEntityBlockModelProvider? =
            if (ready) vanillaProviders.get()[state] else null

        fun reloadAllLoadedChunks() {
            if (!ready)
                return
            runTask {
                if (!ready)
                    return@runTask
                for (world in Bukkit.getWorlds()) {
                    for (chunk in world.loadedChunks) {
                        loadChunk(chunk)
                    }
                }
            }
        }

        fun getCullingStats(world: World): DisplayBlockCullingStats =
            managers[world]?.getCullingStats() ?: DisplayBlockCullingStats(buriedCullingEnabled, 0, 0, 0)

        fun setBuriedCullingEnabled(enabled: Boolean) {
            if (buriedCullingEnabled == enabled)
                return
            buriedCullingEnabled = enabled
            if (!ready)
                return
            for ([world, manager] in managers) {
                manager.reevaluateAllBuriedStates(world.serverLevel)
            }
        }

        fun setTightBoundsEnabled(enabled: Boolean) {
            if (tightBoundsEnabled == enabled)
                return
            tightBoundsEnabled = enabled
            if (!ready)
                return
            managers.values.forEach { it.updateCullingBounds(enabled) }
        }

        fun load(block: Block, provider: DisplayEntityBlockModelProvider) {
            val level = block.world.serverLevel
            val nmsPos = block.nmsPos
            val manager = get(block.world)
            manager.trackMainThread(nmsPos, provider)
            val buried = buriedCullingEnabled && provider.canBeBuriedCulled && isBuried(level, nmsPos)
            val brightness = if (buried) null else provider.sampleBrightness(level, nmsPos)
            manager.load(block(block.x, block.y, block.z), provider, buried, brightness)
        }

        fun refreshBrightness(block: Block, provider: DisplayEntityBlockModelProvider) {
            if (!provider.requiresNeighborLight)
                return
            val brightness = provider.sampleBrightness(block.world.serverLevel, block.nmsPos)
            get(block.world).updateBrightness(block(block.x, block.y, block.z), brightness)
        }

        fun remove(block: Block) {
            val manager = get(block.world)
            manager.untrackMainThread(block.nmsPos)
            manager.remove(block(block.x, block.y, block.z))
        }

        fun handleBlockOpacityChange(level: ServerLevel, pos: BlockPos, oldState: BlockState, newState: BlockState) {
            if (!ready || !buriedCullingEnabled)
                return
            if (OcclusionCulling.isOpaqueOccluder(oldState) == OcclusionCulling.isOpaqueOccluder(newState))
                return
            val manager = managers[level.world] ?: return
            if (manager.mainThreadProviders.isEmpty())
                return

            val adj = BlockPos.MutableBlockPos()
            for (dir in NmsDirection.entries) {
                adj.setWithOffset(pos, dir)
                val provider = manager.getMainThreadProvider(adj.asLong()) ?: continue
                if (!provider.canBeBuriedCulled)
                    continue
                val buried = isBuried(level, adj)
                val brightness = if (buried) null else provider.sampleBrightness(level, adj)
                manager.setBuried(block(adj.x, adj.y, adj.z), buried, brightness)
            }
        }

        @JvmStatic
        fun updateVanillaModel(level: ServerLevel, pos: BlockPos, oldState: BlockState, newState: BlockState) {
            if (!ready)
                return
            val providers = vanillaProviders.get()
            val oldProvider = providers[oldState]
            val newProvider = providers[newState]
            if (oldProvider === newProvider)
                return
            val world = level.world
            val manager = get(world)
            val position = block(pos.x, pos.y, pos.z)
            if (newProvider != null) {
                manager.trackMainThread(pos, newProvider)
                val buried = buriedCullingEnabled && newProvider.canBeBuriedCulled && isBuried(level, pos)
                val brightness = if (buried) null else newProvider.sampleBrightness(level, pos)
                manager.load(position, newProvider, buried, brightness)
            } else {
                manager.untrackMainThread(pos)
                manager.remove(position)
            }
        }

        fun getDisplayEntities(block: Block): List<PacketItemDisplay>? =
            managers[block.world]?.getDisplayEntities(block(block.x, block.y, block.z))

        private fun isBuried(level: ServerLevel, pos: BlockPos): Boolean {
            val minY = level.minY
            val maxY = level.maxY
            val x = pos.x
            val y = pos.y
            val z = pos.z
            val neighborPos = BlockPos.MutableBlockPos()
            for (dir in NmsDirection.entries) {
                val nx = x + dir.stepX
                val ny = y + dir.stepY
                val nz = z + dir.stepZ
                if (ny < minY || ny > maxY)
                    return false
                val chunk = level.getChunkIfLoaded(nx shr 4, nz shr 4) ?: return false
                neighborPos.set(nx, ny, nz)
                if (!OcclusionCulling.isOpaqueOccluder(chunk.getBlockState(neighborPos)))
                    return false
            }
            return true
        }

        @EventHandler
        private fun handleChunkLoad(event: ChunkLoadEvent) {
            loadChunk(event.chunk)
        }

        @EventHandler
        private fun handleChunkUnload(event: ChunkUnloadEvent) {
            val chunkPos = event.chunk.pos
            val manager = get(event.world)
            manager.untrackChunkMainThread(chunkPos)
            manager.unloadChunk(chunkPos)
        }

        @EventHandler(priority = EventPriority.LOWEST)
        private fun handleWorldUnload(event: WorldUnloadEvent) {
            managers.remove(event.world)?.shutdown()
            fallingBlocks.entries.removeIf { it.key.world == event.world }
        }

        @EventHandler
        private fun handleEntityAdd(event: EntityAddToWorldEvent) {
            (event.entity as? FallingBlock)?.let(::loadFallingBlock)
        }

        @EventHandler
        private fun handleEntityRemove(event: EntityRemoveFromWorldEvent) {
            val entity = event.entity as? FallingBlock ?: return
            fallingBlocks.remove(entity)?.unloadFalling(entity.entityId)
        }

        private fun loadChunk(chunk: Chunk) {
            val levelChunk = chunk.levelChunk
            val level = chunk.world.serverLevel
            val manager = get(chunk.world)
            val providerMaps = HashMap<NovaBlock, Map<BlockState, BlockModelProvider>>()
            val vanillaProviderMap = vanillaProviders.get()

            fun getProvider(state: BlockState): DisplayEntityBlockModelProvider? {
                val block = state.block as? NovaBlock ?: return vanillaProviderMap[state]
                val providers = providerMaps.getOrPut(block) { block.modelProviders.get() }
                return providers[state] as? DisplayEntityBlockModelProvider
            }

            val blockX = chunk.x shl 4
            val blockZ = chunk.z shl 4
            val mutablePos = BlockPos.MutableBlockPos()
            val buriedEnabled = buriedCullingEnabled
            for (sectionIndex in levelChunk.sections.indices) {
                val chunkSection = levelChunk.sections[sectionIndex]
                if (!chunkSection.maybeHas { getProvider(it) != null })
                    continue

                val blockY = levelChunk.getSectionYFromSectionIndex(sectionIndex) shl 4
                for (y in 0..<16) for (z in 0..<16) for (x in 0..<16) {
                    val provider = getProvider(chunkSection.getBlockState(x, y, z)) ?: continue
                    val wx = blockX + x
                    val wy = blockY + y
                    val wz = blockZ + z
                    mutablePos.set(wx, wy, wz)
                    manager.trackMainThread(mutablePos, provider)
                    val buried = buriedEnabled && provider.canBeBuriedCulled && isBuried(level, mutablePos)
                    val brightness = if (buried) null else provider.sampleBrightness(level, mutablePos)
                    manager.load(block(wx, wy, wz), provider, buried, brightness)
                }
            }
        }

        private fun loadFallingBlock(entity: FallingBlock) {
            if (entity in fallingBlocks)
                return
            val state = entity.nmsEntity.blockState
            val provider =
                (state.block as? NovaBlock)?.modelProviders?.get()?.get(state) as? DisplayEntityBlockModelProvider
                    ?: return
            val manager = get(entity.world)
            fallingBlocks[entity] = manager
            manager.loadFalling(
                entity.entityId,
                entity.location.add(0.0, entity.height, 0.0),
                entity.height.toFloat(),
                entity.trackedBy.mapTo(HashSet(), Player::getUniqueId),
                entity.passengers.mapToIntArray(Entity::getEntityId),
                provider
            )
        }

    }

}
