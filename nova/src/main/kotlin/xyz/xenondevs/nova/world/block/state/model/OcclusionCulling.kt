package xyz.xenondevs.nova.world.block.state.model

import net.minecraft.core.BlockPos
import net.minecraft.server.level.ServerLevel
import net.minecraft.world.level.block.state.BlockState
import xyz.xenondevs.nova.config.MAIN_CONFIG
import xyz.xenondevs.nova.config.strongEntry
import xyz.xenondevs.nova.initialize.InternalInit
import xyz.xenondevs.nova.packetentity.PacketEntityCullingConfig
import xyz.xenondevs.nova.packetentity.configurePacketEntityCulling
import xyz.xenondevs.nova.packetentity.notifyPacketEntityBlockStateChange
import xyz.xenondevs.nova.resources.ResourceGeneration
import xyz.xenondevs.nova.world.block.NovaBlock

internal object OcclusionCulling {

    private val sectionOcclusionConfig = MAIN_CONFIG.strongEntry(true, "performance", "culling", "section_occlusion")
    private val alwaysVisibleRadiusConfig =
        MAIN_CONFIG.strongEntry(0, "performance", "culling", "always_visible_radius")
    private val buriedBlocksConfig = MAIN_CONFIG.strongEntry(true, "performance", "culling", "buried_blocks")

    @Volatile
    private var ready = false

    @Volatile
    private var sectionOcclusionOverride: Boolean? = null

    @Volatile
    private var buriedBlocksOverride: Boolean? = null

    @Volatile
    private var tightBoundsOverride: Boolean? = null

    val sectionOcclusionEnabled: Boolean
        get() = sectionOcclusionOverride ?: sectionOcclusionConfig.get()

    val alwaysVisibleRadius: Int
        get() = alwaysVisibleRadiusConfig.get().coerceAtLeast(0)

    val buriedBlocksEnabled: Boolean
        get() = buriedBlocksOverride ?: buriedBlocksConfig.get()

    val tightBoundsEnabled: Boolean
        get() = tightBoundsOverride ?: true

    @InternalInit(
        stage = POST_WORLD,
        runAfter = [ResourceGeneration.PostWorld::class]
    )
    private fun init() {
        ready = true

        sectionOcclusionConfig.subscribe {
            sectionOcclusionOverride = null
            applySectionCullingConfig()
        }
        alwaysVisibleRadiusConfig.subscribe {
            applySectionCullingConfig()
        }
        buriedBlocksConfig.subscribe {
            buriedBlocksOverride = null
            DisplayEntityModelProviderManager.setBuriedCullingEnabled(buriedBlocksEnabled)
        }

        configurePacketEntityCulling(currentPacketEntityConfig(), ::isOpaqueOccluder)
        DisplayEntityModelProviderManager.setBuriedCullingEnabled(buriedBlocksEnabled)
        DisplayEntityModelProviderManager.setTightBoundsEnabled(tightBoundsEnabled)
    }

    fun toggleSectionOcclusion(): Boolean {
        val next = !sectionOcclusionEnabled
        setSectionOcclusion(next)
        return next
    }

    fun toggleBuriedBlocks(): Boolean {
        val next = !buriedBlocksEnabled
        setBuriedBlocks(next)
        return next
    }

    fun toggleTightBounds(): Boolean {
        val next = !tightBoundsEnabled
        setTightBounds(next)
        return next
    }

    fun setSectionOcclusion(enabled: Boolean) {
        sectionOcclusionOverride = enabled
        applySectionCullingConfig()
    }

    fun setBuriedBlocks(enabled: Boolean) {
        buriedBlocksOverride = enabled
        DisplayEntityModelProviderManager.setBuriedCullingEnabled(enabled)
    }

    fun setTightBounds(enabled: Boolean) {
        tightBoundsOverride = enabled
        DisplayEntityModelProviderManager.setTightBoundsEnabled(enabled)
    }

    fun resetOverrides() {
        sectionOcclusionOverride = null
        buriedBlocksOverride = null
        tightBoundsOverride = null
        applySectionCullingConfig()
        DisplayEntityModelProviderManager.setBuriedCullingEnabled(buriedBlocksEnabled)
        DisplayEntityModelProviderManager.setTightBoundsEnabled(tightBoundsEnabled)
    }

    fun isOpaqueOccluder(state: BlockState): Boolean {
        val block = state.block
        if (block is NovaBlock) {
            if (!ready)
                return false
            val provider = block.modelProviders.get()[state] ?: return false
            if (provider is DisplayEntityBlockModelProvider)
                return provider.info.opaqueCube
            if (provider !is BackingStateBlockModelProvider)
                return false
            val clientState = provider.clientsideBlockState
            return clientState.isSolidRender && clientState.canOcclude()
        }
        if (!state.isSolidRender || !state.canOcclude())
            return false
        if (!ready)
            return true
        val vanillaProvider = DisplayEntityModelProviderManager.getVanillaProvider(state)
        return vanillaProvider == null || vanillaProvider.info.opaqueCube
    }

    @JvmStatic
    fun handleBlockStateChange(level: ServerLevel, pos: BlockPos, oldState: BlockState, newState: BlockState) {
        if (!ready || oldState === newState)
            return
        notifyPacketEntityBlockStateChange(level.world, pos.x, pos.y, pos.z, oldState, newState)
        DisplayEntityModelProviderManager.handleBlockOpacityChange(level, pos, oldState, newState)
    }

    private fun applySectionCullingConfig() {
        if (!ready)
            return
        configurePacketEntityCulling(currentPacketEntityConfig())
    }

    private fun currentPacketEntityConfig(): PacketEntityCullingConfig =
        PacketEntityCullingConfig(
            sectionOcclusionEnabled = sectionOcclusionEnabled,
            alwaysVisibleRadius = alwaysVisibleRadius
        )

}
