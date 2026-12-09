package xyz.xenondevs.nova.packetentity

import net.minecraft.world.level.block.state.BlockState
import org.bukkit.World
import org.bukkit.entity.Player

/**
 * Configuration for server-side packet-entity occlusion culling.
 *
 * @param sectionOcclusionEnabled Whether 16x16x16 section-level wall and cave occlusion culling is enabled.
 * @param alwaysVisibleRadius Chebyshev radius (in 16x16x16 sections) around the player that is always visible
 * regardless of section occlusion. `0` means only the player's own section is unconditionally visible.
 */
data class PacketEntityCullingConfig(
    val sectionOcclusionEnabled: Boolean = true,
    val alwaysVisibleRadius: Int = 0
) {

    init {
        require(alwaysVisibleRadius >= 0) { "alwaysVisibleRadius must be non-negative" }
    }

}

/**
 * Live occlusion-culling statistics for a single player.
 */
data class PlayerCullingStats(
    val renderDistance: Int,
    val occlusionBypassed: Boolean,
    val totalInRangeSections: Int,
    val visibleSections: Int,
    val culledSections: Int,
    val visibleCulledEntities: Int,
    val hiddenCulledEntities: Int,
    val visibleUnculledEntities: Int,
    val visibleNearEntities: Int
)

/**
 * Live occlusion-culling statistics for a world.
 */
data class WorldCullingStats(
    val sectionOcclusionEnabled: Boolean,
    val alwaysVisibleRadius: Int,
    val trackedSections: Int,
    val opaqueSections: Int,
    val mixedSections: Int,
    val totalStandardCulledEntities: Int,
    val totalStandardUnculledEntities: Int,
    val totalNearEntities: Int
)

/**
 * Configures server-side packet-entity occlusion culling.
 *
 * @param config The culling configuration to apply across all worlds.
 * @param isOpaqueOccluder Optional predicate determining whether a [BlockState] is a full-cube opaque occluder.
 * If `null`, the currently configured predicate is kept (defaulting to `state.isSolidRender && state.canOcclude()`).
 */
fun configurePacketEntityCulling(
    config: PacketEntityCullingConfig,
    isOpaqueOccluder: ((BlockState) -> Boolean)? = null
) {
    PacketEntityManager.configureCulling(config, isOpaqueOccluder)
}

/**
 * Notifies the packet-entity occlusion index that a block state changed at `(x, y, z)` in [world].
 */
fun notifyPacketEntityBlockStateChange(
    world: World,
    x: Int,
    y: Int,
    z: Int,
    oldState: BlockState,
    newState: BlockState
) {
    PacketEntityManager.handleBlockStateChange(world, x, y, z, oldState, newState)
}

/**
 * Returns live packet-entity occlusion-culling statistics for [player], or `null` if unavailable.
 */
fun getPacketEntityCullingStats(player: Player): PlayerCullingStats? =
    PacketEntityManager.getPlayerCullingStats(player)

/**
 * Returns live packet-entity occlusion-culling statistics for [world], or `null` if unavailable.
 */
fun getWorldPacketEntityCullingStats(world: World): WorldCullingStats? =
    PacketEntityManager.getWorldCullingStats(world)
