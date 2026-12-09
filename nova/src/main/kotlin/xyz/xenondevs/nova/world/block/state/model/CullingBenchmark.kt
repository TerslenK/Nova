@file:Suppress("UnstableApiUsage")

package xyz.xenondevs.nova.world.block.state.model

import net.kyori.adventure.text.Component
import net.kyori.adventure.text.format.NamedTextColor
import net.minecraft.core.BlockPos
import net.minecraft.world.level.block.Block
import net.minecraft.world.level.block.state.BlockState
import org.bukkit.Bukkit
import org.bukkit.GameMode
import org.bukkit.Location
import org.bukkit.World
import org.bukkit.block.BlockType
import org.bukkit.entity.Player
import org.bukkit.inventory.ItemType
import org.bukkit.scheduler.BukkitTask
import org.joml.Matrix4f
import xyz.xenondevs.nova.LOGGER
import xyz.xenondevs.nova.packetentity.PacketItemDisplay
import xyz.xenondevs.nova.packetentity.getPacketEntityCullingStats
import xyz.xenondevs.nova.packetentity.packetItemDisplay
import xyz.xenondevs.nova.packetentity.transform
import xyz.xenondevs.nova.util.nmsBlockState
import xyz.xenondevs.nova.util.runTaskLater
import xyz.xenondevs.nova.util.serverLevel
import java.util.*
import kotlin.math.roundToInt

/**
 * Automated in-game benchmark macro for comparing server/client culling stats with
 * section occlusion and buried display-block culling toggled ON vs OFF.
 */
internal object CullingBenchmark {

    private const val PHASE_SETTLE_TICKS = 60L
    private const val PHASE_HOLD_TICKS = 20L

    private data class PhaseSpec(
        val name: String,
        val sectionOcclusion: Boolean,
        val buriedBlocks: Boolean,
        val behindWall: Boolean
    )

    private data class PhaseResult(
        val spec: PhaseSpec,
        val visibleSections: Int,
        val culledSections: Int,
        val totalSections: Int,
        val visibleCulledEntities: Int,
        val hiddenCulledEntities: Int,
        val activeDisplayBlocks: Int,
        val buriedDisplayBlocks: Int,
        val totalDisplayBlocks: Int,
        val mspt: Double,
        val bypassed: Boolean
    )

    private class Arena(
        val world: World,
        val originalBlocks: LinkedHashMap<BlockPos, BlockState>,
        val syntheticEntities: MutableList<PacketItemDisplay>,
        val behindWallView: Location,
        val directView: Location,
        val returnLocation: Location,
        val label: String,
        val cubeSize: Int
    )

    private val PHASES = listOf(
        PhaseSpec("Baseline (Off/Off, Behind Wall)", sectionOcclusion = false, buriedBlocks = false, behindWall = true),
        PhaseSpec(
            "Section Only (On/Off, Behind Wall)",
            sectionOcclusion = true,
            buriedBlocks = false,
            behindWall = true
        ),
        PhaseSpec(
            "Buried Only (Off/On, Direct View)",
            sectionOcclusion = false,
            buriedBlocks = true,
            behindWall = false
        ),
        PhaseSpec("Both On (On/On, Behind Wall)", sectionOcclusion = true, buriedBlocks = true, behindWall = true),
        PhaseSpec("Both On (On/On, Direct View)", sectionOcclusion = true, buriedBlocks = true, behindWall = false)
    )

    private var activeArena: Arena? = null
    private var runningPlayerId: UUID? = null
    private var scheduledTasks = ArrayList<BukkitTask>()
    private var savedSectionOverride: Boolean? = null
    private var savedBuriedOverride: Boolean? = null

    fun start(player: Player, blockType: BlockType?, size: Int) {
        if (runningPlayerId != null) {
            player.sendMessage(
                Component.text(
                    "A culling benchmark is already running. Use /nova debug culling bench stop first.",
                    NamedTextColor.RED
                )
            )
            return
        }

        if (activeArena != null) {
            cleanup(player, silent = true)
        }

        if (player.gameMode == GameMode.SPECTATOR) {
            player.sendMessage(
                Component.text(
                    "Warning: Spectator mode bypasses section occlusion culling! Switch to Creative or Survival for occluded measurements.",
                    NamedTextColor.YELLOW
                )
            )
        }

        val clampedSize = size.coerceIn(4, 16)
        val arena = buildArena(player, blockType, clampedSize)
        activeArena = arena
        runningPlayerId = player.uniqueId
        savedSectionOverride = OcclusionCulling.sectionOcclusionEnabled
        savedBuriedOverride = OcclusionCulling.buriedBlocksEnabled

        val totalBlocks = clampedSize * clampedSize * clampedSize
        player.sendMessage(
            Component.text(
                "Starting culling benchmark: ${arena.label} (${clampedSize}x${clampedSize}x${clampedSize} = $totalBlocks targets, ${PHASES.size} phases, ~${PHASES.size * (PHASE_SETTLE_TICKS + PHASE_HOLD_TICKS) / 20}s). Open F3 to record FPS & E: per phase.",
                NamedTextColor.GOLD
            )
        )

        val results = ArrayList<PhaseResult>(PHASES.size)
        runPhase(player, arena, 0, results)
    }

    fun stop(player: Player) {
        if (runningPlayerId == null) {
            player.sendMessage(Component.text("No culling benchmark is currently running.", NamedTextColor.GRAY))
            return
        }
        cancelTasks()
        restoreOverrides()
        runningPlayerId = null
        player.sendMessage(
            Component.text(
                "Stopped culling benchmark and restored culling settings. Run /nova debug culling bench cleanup to remove the arena.",
                NamedTextColor.YELLOW
            )
        )
    }

    fun cleanup(player: Player, silent: Boolean = false) {
        if (runningPlayerId != null) {
            cancelTasks()
            restoreOverrides()
            runningPlayerId = null
        }
        val arena = activeArena
        if (arena == null) {
            if (!silent)
                player.sendMessage(Component.text("No benchmark arena to clean up.", NamedTextColor.GRAY))
            return
        }
        activeArena = null

        arena.syntheticEntities.forEach(PacketItemDisplay::despawn)
        arena.syntheticEntities.clear()

        val level = arena.world.serverLevel
        for ([pos, state] in arena.originalBlocks) {
            level.setBlock(pos, state, Block.UPDATE_CLIENTS)
        }
        arena.originalBlocks.clear()

        if (player.isOnline && player.world == arena.world) {
            player.teleport(arena.returnLocation)
        }

        if (!silent) {
            player.sendMessage(
                Component.text(
                    "Cleaned up benchmark arena and restored original blocks.",
                    NamedTextColor.GREEN
                )
            )
        }
    }

    private fun buildArena(player: Player, blockType: BlockType?, size: Int): Arena {
        val world = player.world
        val level = world.serverLevel
        val returnLoc = player.location.clone()

        val sx = player.location.blockX shr 4
        val sz = player.location.blockZ shr 4
        val minSy = (world.minHeight shr 4) + 1
        val maxSy = (world.maxHeight shr 4) - 2
        val sy = ((player.location.blockY + 24) shr 4).coerceIn(minSy, maxSy)

        // Ensure target chunks are loaded
        for (cx in sx..(sx + 2)) {
            world.getChunkAt(cx, sz)
        }

        val originalBlocks = LinkedHashMap<BlockPos, BlockState>()
        fun setBlockSaved(x: Int, y: Int, z: Int, state: BlockState) {
            val pos = BlockPos(x, y, z)
            originalBlocks.putIfAbsent(pos, level.getBlockState(pos))
            level.setBlock(pos, state, Block.UPDATE_CLIENTS)
        }

        val stone = BlockType.STONE.createBlockData().nmsBlockState
        val seaLantern = BlockType.SEA_LANTERN.createBlockData().nmsBlockState
        val air = BlockType.AIR.createBlockData().nmsBlockState

        val baseY = sy shl 4
        val baseZ = sz shl 4

        // 1. Viewer room in section (sx, sy, sz): sealed on all 6 section faces so BFS cannot leak around it.
        val viewerBaseX = sx shl 4
        for (dx in 0..<16) for (dy in 0..<16) for (dz in 0..<16) {
            val isShell = dx == 0 || dx == 15 || dy == 0 || dy == 15 || dz == 0 || dz == 15
            val state = when {
                dy == 14 && (dx == 7 || dx == 8) && (dz == 7 || dz == 8) -> seaLantern
                isShell -> stone
                else -> air
            }
            setBlockSaved(viewerBaseX + dx, baseY + dy, baseZ + dz, state)
        }

        // 2. Corridor / direct-view platform in section (sx + 1, sy, sz), open toward +X.
        val midBaseX = (sx + 1) shl 4
        for (dx in 0..<16) for (dy in 0..<16) for (dz in 0..<16) {
            val state = when {
                dy == 0 -> stone
                else -> air
            }
            setBlockSaved(midBaseX + dx, baseY + dy, baseZ + dz, state)
        }

        // 3. Target section (sx + 2, sy, sz): clear interior and place size^3 cube.
        val targetBaseX = (sx + 2) shl 4
        for (dx in 0..<16) for (dy in 0..<16) for (dz in 0..<16) {
            setBlockSaved(targetBaseX + dx, baseY + dy, baseZ + dz, air)
        }

        val offset = (16 - size) / 2
        val syntheticEntities = ArrayList<PacketItemDisplay>()
        val label: String

        if (blockType != null) {
            val targetState = blockType.createBlockData().nmsBlockState
            label = blockType.key.asString()
            for (dx in 0..<size) for (dy in 0..<size) for (dz in 0..<size) {
                setBlockSaved(
                    targetBaseX + offset + dx,
                    baseY + offset + dy,
                    baseZ + offset + dz,
                    targetState
                )
            }
        } else {
            label = "synthetic PacketItemDisplay"
            val stoneStack = ItemType.STONE.createItemStack()
            val transform = Matrix4f().translation(0f, 0.5f, 0f)
            for (dx in 0..<size) for (dy in 0..<size) for (dz in 0..<size) {
                val wx = targetBaseX + offset + dx + 0.5
                val wy = (baseY + offset + dy).toDouble()
                val wz = baseZ + offset + dz + 0.5
                syntheticEntities += packetItemDisplay {
                    location by Location(world, wx, wy, wz)
                }.apply {
                    metadata.itemStack = stoneStack
                    metadata.transform = transform
                    metadata.width = 1.05f
                    metadata.height = 1.05f
                    spawn()
                }
            }
        }

        // Both viewpoints face +X (yaw = -90, pitch = 0) straight toward the target cube.
        val behindWallView = Location(world, viewerBaseX + 8.5, baseY + 1.0, baseZ + 8.5, -90f, 0f)
        val directView = Location(world, midBaseX + 10.5, baseY + 1.0, baseZ + 8.5, -90f, 0f)

        return Arena(
            world = world,
            originalBlocks = originalBlocks,
            syntheticEntities = syntheticEntities,
            behindWallView = behindWallView,
            directView = directView,
            returnLocation = returnLoc,
            label = label,
            cubeSize = size
        )
    }

    private fun runPhase(player: Player, arena: Arena, index: Int, results: MutableList<PhaseResult>) {
        if (runningPlayerId != player.uniqueId || !player.isOnline) {
            cancelTasks()
            restoreOverrides()
            runningPlayerId = null
            return
        }

        if (index >= PHASES.size) {
            finish(player, arena, results)
            return
        }

        val spec = PHASES[index]
        OcclusionCulling.setSectionOcclusion(spec.sectionOcclusion)
        OcclusionCulling.setBuriedBlocks(spec.buriedBlocks)
        player.teleport(if (spec.behindWall) arena.behindWallView else arena.directView)

        val banner = Component.text(
            "[${index + 1}/${PHASES.size}] ${spec.name} — hold still (check F3 FPS & E:)",
            NamedTextColor.AQUA
        )
        player.sendMessage(banner)
        player.sendActionBar(banner)

        scheduledTasks += runTaskLater(PHASE_SETTLE_TICKS) {
            if (runningPlayerId != player.uniqueId || !player.isOnline)
                return@runTaskLater

            val playerStats = getPacketEntityCullingStats(player)
            val displayStats = DisplayEntityModelProviderManager.getCullingStats(arena.world)
            val mspt = Bukkit.getAverageTickTime()

            val result = PhaseResult(
                spec = spec,
                visibleSections = playerStats?.visibleSections ?: 0,
                culledSections = playerStats?.culledSections ?: 0,
                totalSections = playerStats?.totalInRangeSections ?: 0,
                visibleCulledEntities = playerStats?.visibleCulledEntities ?: 0,
                hiddenCulledEntities = playerStats?.hiddenCulledEntities ?: 0,
                activeDisplayBlocks = displayStats.activeDisplayBlocks,
                buriedDisplayBlocks = displayStats.buriedDisplayBlocks,
                totalDisplayBlocks = displayStats.totalDisplayBlocks,
                mspt = mspt,
                bypassed = playerStats?.occlusionBypassed ?: false
            )
            results += result

            player.sendMessage(
                Component.text(
                    "  -> sections: ${result.visibleSections} vis / ${result.culledSections} culled | " +
                            "entities: ${result.visibleCulledEntities} vis / ${result.hiddenCulledEntities} hidden | " +
                            "display blocks: ${result.activeDisplayBlocks} active / ${result.buriedDisplayBlocks} buried | " +
                            "MSPT: ${formatMspt(result.mspt)}",
                    NamedTextColor.GRAY
                )
            )

            scheduledTasks += runTaskLater(PHASE_HOLD_TICKS) {
                runPhase(player, arena, index + 1, results)
            }
        }
    }

    private fun finish(player: Player, arena: Arena, results: List<PhaseResult>) {
        cancelTasks()
        restoreOverrides()
        runningPlayerId = null

        val totalTargets = arena.cubeSize * arena.cubeSize * arena.cubeSize
        val md = buildString {
            appendLine("=== Nova Culling Benchmark Summary (${arena.label}, ${arena.cubeSize}^3 = $totalTargets, radius=${OcclusionCulling.alwaysVisibleRadius}) ===")
            appendLine("| Phase | Vis/Culled Sections | Vis/Hidden Entities | Active/Buried Display Blocks | Avg MSPT |")
            appendLine("| --- | --- | --- | --- | --- |")
            for (r in results) {
                val secCol =
                    if (r.bypassed) "${r.visibleSections} (bypassed)" else "${r.visibleSections} / ${r.culledSections}"
                appendLine(
                    "| ${r.spec.name} | $secCol | ${r.visibleCulledEntities} / ${r.hiddenCulledEntities} | " +
                            "${r.activeDisplayBlocks} / ${r.buriedDisplayBlocks} (of ${r.totalDisplayBlocks}) | ${
                                formatMspt(
                                    r.mspt
                                )
                            } ms |"
                )
            }
        }

        LOGGER.info("\n$md")

        player.sendMessage(
            Component.text(
                "=== Culling Benchmark Complete (${arena.label}, $totalTargets targets) ===",
                NamedTextColor.GOLD
            )
        )
        for (r in results) {
            player.sendMessage(
                Component.text(
                    "• ${r.spec.name}: ",
                    NamedTextColor.WHITE
                ).append(
                    Component.text(
                        "ent ${r.visibleCulledEntities}v/${r.hiddenCulledEntities}h, " +
                                "blk ${r.activeDisplayBlocks}a/${r.buriedDisplayBlocks}b, " +
                                "sec ${r.visibleSections}v/${r.culledSections}c, " +
                                "${formatMspt(r.mspt)}ms",
                        NamedTextColor.AQUA
                    )
                )
            )
        }
        player.sendMessage(
            Component.text(
                "Markdown table logged to server console. Run /nova debug culling bench cleanup when done inspecting.",
                NamedTextColor.GREEN
            )
        )
    }

    private fun cancelTasks() {
        scheduledTasks.forEach(BukkitTask::cancel)
        scheduledTasks.clear()
    }

    private fun restoreOverrides() {
        val sec = savedSectionOverride
        val bur = savedBuriedOverride
        savedSectionOverride = null
        savedBuriedOverride = null
        if (sec != null && bur != null) {
            OcclusionCulling.setSectionOcclusion(sec)
            OcclusionCulling.setBuriedBlocks(bur)
        } else {
            OcclusionCulling.resetOverrides()
        }
    }

    private fun formatMspt(mspt: Double): String =
        ((mspt * 100.0).roundToInt() / 100.0).toString()

}
