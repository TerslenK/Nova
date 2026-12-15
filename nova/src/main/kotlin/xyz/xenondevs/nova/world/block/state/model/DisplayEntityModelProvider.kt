package xyz.xenondevs.nova.world.block.state.model

import io.papermc.paper.datacomponent.DataComponentTypes
import io.papermc.paper.math.BlockPosition
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import net.kyori.adventure.key.Key
import net.minecraft.core.BlockPos
import net.minecraft.core.Direction as NmsDirection
import net.minecraft.network.protocol.game.ServerboundPickItemFromBlockPacket
import net.minecraft.network.protocol.game.ServerboundPlayerActionPacket
import net.minecraft.network.protocol.game.ServerboundPlayerActionPacket.Action.START_DESTROY_BLOCK
import net.minecraft.network.protocol.game.ServerboundUseItemOnPacket
import net.minecraft.server.level.ServerLevel
import net.minecraft.world.InteractionHand
import net.minecraft.world.level.EmptyBlockGetter
import net.minecraft.world.level.LightLayer
import net.minecraft.world.level.block.state.BlockState
import net.minecraft.world.level.block.state.properties.BlockStateProperties
import net.minecraft.world.phys.BlockHitResult
import net.minecraft.world.phys.Vec3
import org.bukkit.Location
import org.bukkit.World
import org.bukkit.attribute.Attribute
import org.bukkit.block.Block
import org.bukkit.block.data.BlockData
import org.bukkit.entity.Display.Brightness
import org.bukkit.inventory.ItemStack
import org.bukkit.inventory.ItemType
import org.joml.Intersectiond
import org.joml.Matrix4f
import org.joml.Matrix4fc
import org.joml.Vector2d
import org.joml.Vector3f
import xyz.xenondevs.commons.collections.mapToIntArray
import xyz.xenondevs.commons.provider.Provider
import xyz.xenondevs.nova.network.event.serverbound.ServerboundAttackPacketEvent
import xyz.xenondevs.nova.network.event.serverbound.ServerboundInteractPacketEvent
import xyz.xenondevs.nova.network.event.serverbound.ServerboundPickItemFromEntityPacketEvent
import xyz.xenondevs.nova.network.packet.ClientboundSetPassengersPacket
import xyz.xenondevs.nova.network.packetHandler
import xyz.xenondevs.nova.network.send
import xyz.xenondevs.nova.packetentity.ItemDisplayMetadata
import xyz.xenondevs.nova.packetentity.PacketBlockDisplay
import xyz.xenondevs.nova.packetentity.PacketEntityPassengersDsl
import xyz.xenondevs.nova.packetentity.PacketEntityVisibility
import xyz.xenondevs.nova.packetentity.PacketInteraction
import xyz.xenondevs.nova.packetentity.PacketItemDisplay
import xyz.xenondevs.nova.packetentity.isGlowing
import xyz.xenondevs.nova.packetentity.isInvisible
import xyz.xenondevs.nova.packetentity.packetBlockDisplay
import xyz.xenondevs.nova.packetentity.packetInteraction
import xyz.xenondevs.nova.packetentity.packetItemDisplay
import xyz.xenondevs.nova.packetentity.transform
import xyz.xenondevs.nova.serialization.kotlinx.DisplayEntityBlockModelDataSerializer
import xyz.xenondevs.nova.serialization.kotlinx.KeySerializer
import xyz.xenondevs.nova.serialization.kotlinx.Matrix4fcAsArraySerializer
import xyz.xenondevs.nova.util.BlockFaceUtils
import xyz.xenondevs.nova.util.nmsBlockState
import xyz.xenondevs.nova.util.nmsDirection
import xyz.xenondevs.nova.world.block.ColliderCube
import xyz.xenondevs.nova.world.block.HitboxCuboid
import java.util.*
import java.util.concurrent.atomic.AtomicReference

private const val UNIT_BLOCK_EPS = 1e-3
private const val UNIT_HALF_LIMIT = 0.5f + 1e-3f
private const val DEFAULT_UNIT_CULLING_SIZE = 1.05f
private val UNIT_HALF_EXTENTS = floatArrayOf(-0.5f, 0.5f)

@Serializable(DisplayEntityBlockModelDataSerializer::class)
internal class DisplayEntityBlockModelData(
    val waterlogged: Boolean,
    val models: List<Model>,
    val colliderProvider: Provider<BlockData>,
    val extraColliders: List<ColliderCube>,
    val extraHitboxes: List<HitboxCuboid>,
    val opaqueCube: Boolean = false
) {

    val collider: BlockData by colliderProvider

    @Serializable
    internal data class Model(
        @Serializable(with = KeySerializer::class)
        val model: Key,
        @Serializable(with = Matrix4fcAsArraySerializer::class)
        val transform: Matrix4fc,
        val withinUnitBlock: Boolean = true,
        val cullingWidth: Float = 0f,
        val cullingHeight: Float = 0f
    ) {

        val itemStack: ItemStack
            get() = ItemType.PAPER.createItemStack().apply {
                @Suppress("UnstableApiUsage")
                setData(DataComponentTypes.ITEM_MODEL, model)
            }

        /**
         * Returns the display transformation relative to the stationary bottom-center entity anchor
         * `(blockX + 0.5, blockY, blockZ + 0.5)`.
         */
        internal fun blockDisplayTransform(): Matrix4fc =
            Matrix4f().translation(0f, 0.5f, 0f).mul(transform)

        /**
         * Resolves the client-side `Display` culling bounding box dimensions `(width, height)`.
         * Falls back to a unit-block culling box when deserializing legacy model data without explicit bounds.
         */
        internal fun resolveCullingDimensions(): Pair<Float, Float> {
            if (cullingWidth > 0f && cullingHeight > 0f)
                return cullingWidth to cullingHeight
            if (cullingWidth < 0f || cullingHeight < 0f)
                return 0f to 0f
            return if (fitsWithinUnitBlock()) DEFAULT_UNIT_CULLING_SIZE to DEFAULT_UNIT_CULLING_SIZE else 0f to 0f
        }

        internal fun fitsWithinUnitBlock(): Boolean {
            if (!withinUnitBlock)
                return false
            val corner = Vector3f()
            for (x in UNIT_HALF_EXTENTS) for (y in UNIT_HALF_EXTENTS) for (z in UNIT_HALF_EXTENTS) {
                corner.set(x, y, z)
                transform.transformPosition(corner)
                if (corner.x < -UNIT_HALF_LIMIT || corner.x > UNIT_HALF_LIMIT ||
                    corner.y < -UNIT_HALF_LIMIT || corner.y > UNIT_HALF_LIMIT ||
                    corner.z < -UNIT_HALF_LIMIT || corner.z > UNIT_HALF_LIMIT
                ) return false
            }
            return true
        }

    }

}

/**
 * A block model provider that uses display entities to display the block model.
 */
@Serializable
@SerialName("entity_backed")
internal class DisplayEntityBlockModelProvider(val info: DisplayEntityBlockModelData) : BlockModelProvider {

    override val clientsideBlockState: BlockState
        get() = info.collider.nmsBlockState.let { state ->
            if (state.hasProperty(BlockStateProperties.WATERLOGGED))
                state.setValue(BlockStateProperties.WATERLOGGED, info.waterlogged)
            else
                state
        }

    internal val requiresNeighborLight: Boolean
        get() {
            val state = clientsideBlockState
            return state.isSolidRender ||
                    state.lightDampening > 0 ||
                    state.isCollisionShapeFullBlock(EmptyBlockGetter.INSTANCE, BlockPos.ZERO)
        }

    internal val canBeBuriedCulled: Boolean by lazy {
        info.extraColliders.all {
            it.minX >= -UNIT_BLOCK_EPS && it.maxX <= 1.0 + UNIT_BLOCK_EPS &&
                    it.minY >= -UNIT_BLOCK_EPS && it.maxY <= 1.0 + UNIT_BLOCK_EPS &&
                    it.minZ >= -UNIT_BLOCK_EPS && it.maxZ <= 1.0 + UNIT_BLOCK_EPS
        } && info.extraHitboxes.all {
            it.minX >= -UNIT_BLOCK_EPS && it.maxX <= 1.0 + UNIT_BLOCK_EPS &&
                    it.minY >= -UNIT_BLOCK_EPS && it.maxY <= 1.0 + UNIT_BLOCK_EPS &&
                    it.minZ >= -UNIT_BLOCK_EPS && it.maxZ <= 1.0 + UNIT_BLOCK_EPS
        } && info.models.all(DisplayEntityBlockModelData.Model::fitsWithinUnitBlock)
    }

    internal fun sampleBrightness(level: ServerLevel, pos: BlockPos): Brightness? {
        if (!requiresNeighborLight)
            return null
        var maxBlock = level.getBrightness(LightLayer.BLOCK, pos)
        var maxSky = level.getBrightness(LightLayer.SKY, pos)
        for (dir in NmsDirection.entries) {
            val adj = pos.relative(dir)
            maxBlock = maxOf(maxBlock, level.getBrightness(LightLayer.BLOCK, adj))
            maxSky = maxOf(maxSky, level.getBrightness(LightLayer.SKY, adj))
        }
        return Brightness(maxBlock.coerceIn(0, 15), maxSky.coerceIn(0, 15))
    }

    override fun load(block: Block) {
        DisplayEntityModelProviderManager.load(block, this)
    }

    override fun unload(block: Block) {
        DisplayEntityModelProviderManager.remove(block)
    }

    override fun replace(block: Block, previous: BlockModelProvider) {
        if (previous !is DisplayEntityBlockModelProvider) {
            super.replace(block, previous)
            return
        }
        DisplayEntityModelProviderManager.load(block, this)
    }

    internal fun createDisplayEntities(
        world: World,
        pos: BlockPosition,
        previous: List<PacketItemDisplay>,
        brightness: Brightness?
    ): List<PacketItemDisplay> {
        val newEntities = ArrayList<PacketItemDisplay>()

        var i = 0
        for (model in info.models) {
            newEntities += previous.getOrNull(i++)
                ?.also { prevEntity -> setBlockDisplayMetadata(prevEntity.metadata, model, brightness) }
                ?: createDisplay(world, pos, model, brightness)
        }
        for (j in i..<previous.size)
            previous[j].despawn()

        return newEntities
    }

    internal fun createFallingDisplays(
        id: Int,
        passengerLocation: Location,
        height: Float,
        viewers: Set<UUID>,
        passengers: AtomicReference<IntArray>
    ): List<PacketItemDisplay> {
        val fallbackBrightness = if (requiresNeighborLight) Brightness(15, 15) else null
        val displays = info.models.map { model ->
            packetItemDisplay {
                location by passengerLocation
                sendMovementPackets = false
            }.apply {
                viewerWhitelist = viewers
                metadata.brightnessOverride = fallbackBrightness
                metadata.itemStack = model.itemStack
                metadata.transform = Matrix4f()
                    .translation(0f, 0.5f - height, 0f)
                    .mul(model.transform)
            }
        }

        displays.lastOrNull()?.spawnHandlers?.add { viewer ->
            val modelPassengers = displays.mapToIntArray(PacketItemDisplay::id)
            viewer.send(ClientboundSetPassengersPacket(id, passengers.get() + modelPassengers))
        }
        return displays
    }

    private fun createDisplay(
        world: World,
        pos: BlockPosition,
        model: DisplayEntityBlockModelData.Model,
        brightness: Brightness?
    ) = packetItemDisplay {
        location by Location(world, pos.blockX() + 0.5, pos.blockY().toDouble(), pos.blockZ() + 0.5)
    }.apply {
        setBlockDisplayMetadata(metadata, model, brightness)
        spawn()
    }

    internal fun createColliderEntities(world: World, pos: BlockPosition): List<PacketBlockDisplay> =
        info.extraColliders.map { cube ->
            val colliderPosition =
                Location(world, pos.blockX() + cube.centerX, pos.blockY() + cube.minY, pos.blockZ() + cube.centerZ)
            packetBlockDisplay {
                location by colliderPosition
                visibility = PacketEntityVisibility.NEAR
                metadata {
                    isInvisible by true
                    viewRange by 0f
                }
                passengers {
                    colliderShulker(pos, colliderPosition, cube)
                }
            }.apply { spawn() }
        }

    private fun PacketEntityPassengersDsl.colliderShulker(
        pos: BlockPosition,
        colliderPosition: Location,
        cube: ColliderCube
    ) = shulker {
        val hitbox = HitboxCuboid.fromCollider(cube)
        attributes[Attribute.SCALE] by cube.size
        metadata {
            isGlowing by DisplayEntityModelProviderManager.colliderOutlinesEnabled
            isInvisible by true
        }
        onAttackAsync { event -> handleColliderAttack(event, pos, hitbox) }
        onInteractAsync { event -> handleColliderInteract(event, pos, colliderPosition, hitbox) }
        onPickAsync { event -> handleColliderPick(event, pos) }
    }

    internal fun createInteractionEntities(world: World, pos: BlockPosition): List<PacketInteraction> =
        info.extraHitboxes.map { hitbox ->
            val hitboxPosition = Location(
                world,
                pos.blockX() + hitbox.centerX,
                pos.blockY() + hitbox.minY,
                pos.blockZ() + hitbox.centerZ
            )
            packetInteraction {
                location by hitboxPosition
                metadata {
                    width by hitbox.width.toFloat()
                    height by hitbox.height.toFloat()
                }
                onAttackAsync { event -> handleColliderAttack(event, pos, hitbox) }
                onInteractAsync { event -> handleColliderInteract(event, pos, hitboxPosition, hitbox) }
                onPickAsync { event -> handleColliderPick(event, pos) }
            }.apply { spawn() }
        }

    private fun handleColliderAttack(event: ServerboundAttackPacketEvent, pos: BlockPosition, hitbox: HitboxCuboid) {
        event.isCancelled = true

        val x = pos.blockX()
        val y = pos.blockY()
        val z = pos.blockZ()
        val player = event.player
        val eye = player.eyeLocation
        val direction = eye.direction
        val distances = Vector2d()
        val hit = Intersectiond.intersectRayAab(
            eye.x, eye.y, eye.z,
            direction.x, direction.y, direction.z,
            x + hitbox.minX, y + hitbox.minY, z + hitbox.minZ,
            x + hitbox.maxX, y + hitbox.maxY, z + hitbox.maxZ,
            distances
        )
        if (!hit)
            return

        val distance = if (distances.x >= 0.0) distances.x else distances.y
        val hitDirection = determineHitboxFace(
            eye.x + direction.x * distance - x - hitbox.centerX,
            eye.y + direction.y * distance - y - hitbox.centerY,
            eye.z + direction.z * distance - z - hitbox.centerZ,
            hitbox
        )

        val packet = ServerboundPlayerActionPacket(START_DESTROY_BLOCK, BlockPos(x, y, z), hitDirection, 0)
        player.packetHandler?.injectIncoming(packet, callEventHandlers = true)
    }

    private fun handleColliderInteract(
        event: ServerboundInteractPacketEvent,
        pos: BlockPosition,
        entityPosition: Location,
        hitbox: HitboxCuboid
    ) {
        event.isCancelled = true
        // Only main hand packet is relevant. This starts the consistent use loop.
        if (event.hand != InteractionHand.MAIN_HAND)
            return

        val relativeHit = event.location
        val hitLocation = Vec3(
            entityPosition.x + relativeHit.x(),
            entityPosition.y + relativeHit.y(),
            entityPosition.z + relativeHit.z()
        )
        val hitResult = BlockHitResult(
            hitLocation,
            determineHitboxFace(
                relativeHit.x(),
                relativeHit.y() - hitbox.height / 2.0,
                relativeHit.z(),
                hitbox
            ),
            BlockPos(pos.blockX(), pos.blockY(), pos.blockZ()),
            false
        )
        val packet = ServerboundUseItemOnPacket(InteractionHand.MAIN_HAND, hitResult, 0, System.currentTimeMillis())
        event.player.packetHandler?.injectIncoming(packet, callEventHandlers = true)
    }

    private fun handleColliderPick(event: ServerboundPickItemFromEntityPacketEvent, pos: BlockPosition) {
        event.isCancelled = true
        val packet =
            ServerboundPickItemFromBlockPacket(BlockPos(pos.blockX(), pos.blockY(), pos.blockZ()), event.includeData)
        event.player.packetHandler?.injectIncoming(packet, callEventHandlers = true)
    }

    private fun determineHitboxFace(x: Double, y: Double, z: Double, hitbox: HitboxCuboid) =
        BlockFaceUtils.determineBlockFace(x / hitbox.width, y / hitbox.height, z / hitbox.width).nmsDirection

    private fun setBlockDisplayMetadata(
        data: ItemDisplayMetadata,
        model: DisplayEntityBlockModelData.Model,
        brightness: Brightness?
    ) {
        data.brightnessOverride = brightness
        data.itemStack = model.itemStack
        data.transform = model.blockDisplayTransform()
        if (DisplayEntityModelProviderManager.tightBoundsEnabled) {
            val [cullingWidth, cullingHeight] = model.resolveCullingDimensions()
            data.width = cullingWidth
            data.height = cullingHeight
        } else {
            data.width = 0f
            data.height = 0f
        }
    }

    internal fun updateCullingBounds(displays: List<PacketItemDisplay>, tightBounds: Boolean) {
        for (i in info.models.indices) {
            val display = displays.getOrNull(i) ?: continue
            if (tightBounds) {
                val [cullingWidth, cullingHeight] = info.models[i].resolveCullingDimensions()
                display.metadata.width = cullingWidth
                display.metadata.height = cullingHeight
            } else {
                display.metadata.width = 0f
                display.metadata.height = 0f
            }
        }
    }

}
