package xyz.xenondevs.nova.packetentity

import org.junit.jupiter.api.Assumptions
import org.junit.jupiter.api.Test
import java.util.Locale
import kotlin.math.roundToInt
import kotlin.random.Random
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

internal class SectionOcclusionScalingBenchmarkTest {

    private data class LatencyStats(
        val count: Int,
        val avgNs: Double,
        val p50Ns: Long,
        val p95Ns: Long,
        val p99Ns: Long
    )

    private class BfsScenario(
        val name: String,
        val index: SectionOcclusionIndex,
        val center: TrackingCell,
        val startMask: Int
    )

    private class VisibilityCase(
        val label: String,
        val bits: LongArray,
        val opaqueCount: Int
    )

    private data class SimPlayer(
        val id: Int,
        var center: TrackingCell,
        var altCenter: TrackingCell,
        var usingAlt: Boolean,
        var eyeX: Int,
        var eyeY: Int,
        var eyeZ: Int,
        var feetX: Int,
        var feetY: Int,
        var feetZ: Int,
        var visible: HashSet<TrackingCell>
    )

    private class WorldFixture(
        val worldIndex: SectionOcclusionIndex,
        val emptyIndex: SectionOcclusionIndex,
        val chunkSnapshots: List<ChunkOcclusionSnapshot>,
        val editSections: List<TrackingCell>
    )

    @Test
    fun `benchmark server-side section occlusion scaling`() {
        Assumptions.assumeTrue(System.getenv("NOVA_RUN_SCALING_BENCH") == "true")

        val fixture = buildOverworldFixture()
        val culler = SectionOcclusionCuller()
        val solver = SectionVisibilitySolver()

        val report = StringBuilder()
        report.appendLine()
        report.appendLine("========================================================================")
        report.appendLine("NOVA SECTION OCCLUSION SERVER-SIDE SCALING BENCHMARK")
        report.appendLine(
            "World fixture: 32x32 chunks (1,024 chunks, sy=-4..19), " +
                    "tracked=${fixture.worldIndex.trackedSectionCount} " +
                    "(opaque=${fixture.worldIndex.opaqueSectionCount}, mixed=${fixture.worldIndex.mixedSectionCount})"
        )
        report.appendLine("========================================================================")

        benchmarkPerPlayerBfs(fixture, culler, report)
        benchmarkFullWorkerVisibilityUpdate(fixture, culler, report)
        benchmarkStartExitChecks(fixture, report)
        benchmarkSectionVisibilityRebuild(solver, report)
        benchmarkChunkLoadSnapshots(fixture, report)
        benchmarkSingleThreadMultiPlayer(culler, report)
        benchmarkClusteredBursts(fixture, culler, report)
        benchmarkHeapFootprint(fixture, culler, report)

        println(report.toString())
    }

    private fun benchmarkPerPlayerBfs(
        fixture: WorldFixture,
        culler: SectionOcclusionCuller,
        report: StringBuilder
    ) {
        report.appendLine()
        report.appendLine("### 1. Per-Player BFS (SectionOcclusionCuller.computeVisibleSections)")
        report.appendLine("| RD | In-Range | Radius | Scenario | Visited (% Culled) | Avg | p50 | p95 | p99 |")
        report.appendLine("| --- | --- | --- | --- | --- | --- | --- | --- | --- |")

        val surfaceCenter = TrackingCell(0, 4, 0)
        val surfaceMask = fixture.worldIndex.computeStartExitFaces(
            surfaceCenter,
            8, 4 * 16 + 10, 8,
            8, 4 * 16 + 9, 8
        )
        assertFalse((surfaceMask and (1 shl FACE_DOWN)) != 0, "Surface start mask must block downward exit")

        val roomCenter = TrackingCell(0, 2, 0)
        val roomMask = fixture.worldIndex.computeStartExitFaces(
            roomCenter,
            8, 2 * 16 + 6, 8,
            8, 2 * 16 + 5, 8
        )
        assertTrue(roomMask >= 0, "Underground room start position must be non-opaque")

        var sink = 0L
        for (rd in intArrayOf(8, 10, 12)) {
            val totalCells = (rd * 2 + 1).let { it * it * it }
            for (radius in intArrayOf(0, 1)) {
                val scenarios = listOf(
                    BfsScenario("Open Air", fixture.emptyIndex, surfaceCenter, ALL_FACES_MASK),
                    BfsScenario("Surface (Overground)", fixture.worldIndex, surfaceCenter, surfaceMask),
                    BfsScenario("Underground Room", fixture.worldIndex, roomCenter, roomMask)
                )
                for (scenario in scenarios) {
                    var lastVisibleCount = 0
                    val stats = measureLatencies(warmup = 80, iterations = 300) {
                        val vis = culler.computeVisibleSections(
                            scenario.index,
                            scenario.center,
                            rd,
                            scenario.startMask,
                            radius
                        )
                        lastVisibleCount = vis.size
                        sink += vis.size
                    }

                    if (scenario.name == "Open Air") {
                        assertEquals(totalCells, lastVisibleCount)
                    } else {
                        assertTrue(lastVisibleCount < totalCells)
                    }
                    val culledPct = ((totalCells - lastVisibleCount) * 100.0 / totalCells)
                    report.appendLine(
                        "| $rd | $totalCells | $radius | ${scenario.name} | $lastVisibleCount (${fmt1(culledPct)}%) | " +
                                "${fmtUsMs(stats.avgNs)} | ${fmtUs(stats.p50Ns.toDouble())} | ${fmtUs(stats.p95Ns.toDouble())} | ${
                                    fmtUs(
                                        stats.p99Ns.toDouble()
                                    )
                                } |"
                    )
                }
            }
        }
        assertTrue(sink > 0)
    }

    private fun benchmarkFullWorkerVisibilityUpdate(
        fixture: WorldFixture,
        culler: SectionOcclusionCuller,
        report: StringBuilder
    ) {
        report.appendLine()
        report.appendLine("### 2. Full Worker Visibility Update (BFS + Old/New Diff + Viewer Map Update)")
        report.appendLine("| RD | Radius | Scenario | Avg | p50 | p95 | p99 |")
        report.appendLine("| --- | --- | --- | --- | --- | --- | --- |")

        val testPlayerId = 9999
        val c0 = TrackingCell(0, 4, 0)
        val c1 = TrackingCell(2, 4, 0)
        var sink = 0L

        for (rd in intArrayOf(8, 10)) {
            for (radius in intArrayOf(0, 1)) {
                for (isOpenAir in booleanArrayOf(false, true)) {
                    val index = if (isOpenAir) fixture.emptyIndex else fixture.worldIndex
                    val name = if (isOpenAir) "Open Air" else "Surface (Overground)"
                    val viewers = HashMap<TrackingCell, HashSet<Int>>()
                    for (p in 0..<100) {
                        val px = (p % 10) - 5
                        val pz = (p / 10) - 5
                        val pCenter = TrackingCell(px, 4, pz)
                        val pMask = if (isOpenAir) ALL_FACES_MASK else index.computeStartExitFaces(
                            pCenter,
                            (px shl 4) + 8, 4 * 16 + 10, (pz shl 4) + 8,
                            (px shl 4) + 8, 4 * 16 + 9, (pz shl 4) + 8
                        )
                        val vis = culler.computeVisibleSections(index, pCenter, rd, pMask, radius)
                        for (cell in vis) {
                            viewers.getOrPut(cell, ::HashSet) += p
                        }
                    }

                    val m0 = if (isOpenAir) ALL_FACES_MASK else index.computeStartExitFaces(
                        c0, 8, 4 * 16 + 10, 8, 8, 4 * 16 + 9, 8
                    )
                    val m1 = if (isOpenAir) ALL_FACES_MASK else index.computeStartExitFaces(
                        c1, 2 * 16 + 8, 4 * 16 + 10, 8, 2 * 16 + 8, 4 * 16 + 9, 8
                    )
                    var curVisible = culler.computeVisibleSections(index, c0, rd, m0, radius)
                    for (cell in curVisible) {
                        viewers.getOrPut(cell, ::HashSet) += testPlayerId
                    }

                    var toggle = false
                    val stats = measureLatencies(warmup = 80, iterations = 300) {
                        toggle = !toggle
                        val nextCenter = if (toggle) c1 else c0
                        val nextMask = if (toggle) m1 else m0
                        val newVisible = culler.computeVisibleSections(index, nextCenter, rd, nextMask, radius)
                        diffAndUpdateViewers(testPlayerId, curVisible, newVisible, viewers)
                        curVisible = newVisible
                        sink += viewers.size
                    }

                    report.appendLine(
                        "| $rd | $radius | $name | ${fmtUsMs(stats.avgNs)} | " +
                                "${fmtUs(stats.p50Ns.toDouble())} | ${fmtUs(stats.p95Ns.toDouble())} | ${fmtUs(stats.p99Ns.toDouble())} |"
                    )
                }
            }
        }
        assertTrue(sink > 0)
    }

    private fun benchmarkStartExitChecks(fixture: WorldFixture, report: StringBuilder) {
        report.appendLine()
        report.appendLine("### 3. Per-Block-Step Start-Exit Check (SectionOcclusionIndex.computeStartExitFaces)")
        report.appendLine("| Scenario | Avg | p50 | p95 | p99 |")
        report.appendLine("| --- | --- | --- | --- | --- |")

        val surfaceCell = TrackingCell(0, 4, 0)
        val roomCell = TrackingCell(0, 2, 0)
        val openCell = TrackingCell(0, 6, 0)

        var sink = 0L
        var step = 0

        val openStats = measureLatencies(warmup = 1000, iterations = 5000) {
            val lx = 4 + (step and 7)
            val lz = 4 + ((step ushr 3) and 7)
            step++
            sink += fixture.worldIndex.computeStartExitFaces(
                openCell,
                lx, 6 * 16 + 10, lz,
                lx, 6 * 16 + 9, lz
            )
        }
        val surfaceStats = measureLatencies(warmup = 1000, iterations = 5000) {
            val lx = 7 + (step and 1)
            val lz = 7 + ((step ushr 1) and 1)
            step++
            sink += fixture.worldIndex.computeStartExitFaces(
                surfaceCell,
                lx, 4 * 16 + 10, lz,
                lx, 4 * 16 + 9, lz
            )
        }
        val roomStats = measureLatencies(warmup = 1000, iterations = 5000) {
            val lx = 5 + (step and 3)
            val lz = 5 + ((step ushr 2) and 3)
            step++
            sink += fixture.worldIndex.computeStartExitFaces(
                roomCell,
                lx, 2 * 16 + 6, lz,
                lx, 2 * 16 + 5, lz
            )
        }

        for ([label, s] in listOf(
            "Open Section (ALL_VISIBLE fast path)" to openStats,
            "Mixed Surface Section (eye + feet flood fill)" to surfaceStats,
            "Mixed Underground Room (eye + feet flood fill)" to roomStats
        )) {
            report.appendLine(
                "| $label | ${fmtUsMs(s.avgNs)} | ${fmtUs(s.p50Ns.toDouble())} | ${fmtUs(s.p95Ns.toDouble())} | ${
                    fmtUs(
                        s.p99Ns.toDouble()
                    )
                } |"
            )
        }
        assertTrue(sink != 0L)
    }

    private fun benchmarkSectionVisibilityRebuild(solver: SectionVisibilitySolver, report: StringBuilder) {
        report.appendLine()
        report.appendLine("### 4. Section Visibility Rebuild (SectionVisibilitySolver.computeVisibility)")
        report.appendLine("| Section Density | Opaque Blocks | Avg | p50 | p95 | p99 |")
        report.appendLine("| --- | --- | --- | --- | --- | --- |")

        val sparseBits = LongArray(64)
        var sparseCount = 0
        for (i in 0..<200) {
            setBit(sparseBits, localIndex(i and 15, 0, i ushr 4))
            sparseCount++
        }

        val moderateBits = LongArray(64)
        var moderateCount = 0
        for (y in 0..<16) for (z in 0..<16) {
            setBit(moderateBits, localIndex(8, y, z))
            moderateCount++
        }
        for (x in 0..<8) for (z in 0..<16) {
            setBit(moderateBits, localIndex(x, 0, z))
            moderateCount++
        }
        // Leave a 1-block gap at (8, 8, 8)
        clearBit(moderateBits, localIndex(8, 8, 8))
        moderateCount--

        val heavyBits = LongArray(64)
        var heavyCount = 0
        for (y in 0..<7) for (z in 0..<16) for (x in 0..<16) {
            setBit(heavyBits, localIndex(x, y, z))
            heavyCount++
        }
        for (y in 7..<16) for (z in 0..<16) {
            if (setIfClear(heavyBits, localIndex(8, y, z))) heavyCount++
        }
        for (y in 7..<14) for (x in 0..<16) {
            if (zWallCheck(x) && setIfClear(heavyBits, localIndex(x, y, 4))) heavyCount++
        }

        val denseBits = LongArray(64) { -1L }
        var denseCount = 4096
        for (x in 0..<16) for (dy in 6..7) for (dz in 6..7) {
            clearBit(denseBits, localIndex(x, dy, dz))
            denseCount--
        }
        for (y in 4..11) for (dx in 7..8) for (dz in 6..7) {
            if (isBitSet(denseBits, localIndex(dx, y, dz))) {
                clearBit(denseBits, localIndex(dx, y, dz))
                denseCount--
            }
        }

        var sink = 0L
        val cases = listOf(
            VisibilityCase("Sparse (<256 min-cut fast path)", sparseBits, sparseCount),
            VisibilityCase("Moderate mixed (wall + floor)", moderateBits, moderateCount),
            VisibilityCase("Heavy mixed", heavyBits, heavyCount),
            VisibilityCase("Dense cave", denseBits, denseCount)
        )
        for (c in cases) {
            val stats = measureLatencies(warmup = 500, iterations = 2000) {
                sink += solver.computeVisibility(c.bits, c.opaqueCount).bits
            }
            report.appendLine(
                "| ${c.label} | ${c.opaqueCount} | ${fmtUsMs(stats.avgNs)} | " +
                        "${fmtUs(stats.p50Ns.toDouble())} | ${fmtUs(stats.p95Ns.toDouble())} | ${fmtUs(stats.p99Ns.toDouble())} |"
            )
        }
        assertTrue(sink != 0L)
    }

    private fun benchmarkChunkLoadSnapshots(fixture: WorldFixture, report: StringBuilder) {
        report.appendLine()
        report.appendLine("### 5. Chunk-Load Worker Indexing (SectionOcclusionIndex.applyChunkSnapshot)")
        report.appendLine(
            "(24-section Overworld chunk: 15 air omitted, 4 mixed, 5 solid; excludes main-thread BlockState scanning)"
        )
        report.appendLine("| Operation | Avg | p50 | p95 | p99 |")
        report.appendLine("| --- | --- | --- | --- | --- |")

        val pool = fixture.chunkSnapshots.take(64)
        val testIndex = SectionOcclusionIndex()
        val dirty = HashSet<TrackingCell>()
        var sink = 0L

        // Warm up with full unload/reload cycles so the index stays bounded
        for (w in 0..<128) {
            val snap = pool[w and 63]
            dirty.clear()
            testIndex.applyChunkSnapshot(snap, dirty)
            sink += dirty.size
            if ((w and 63) == 63) {
                for (s in pool) {
                    testIndex.unloadChunk(s.chunkX, s.chunkZ, dirty)
                }
            }
        }
        for (s in pool) {
            dirty.clear()
            testIndex.unloadChunk(s.chunkX, s.chunkZ, dirty)
        }

        val samples = LongArray(256)
        for (iter in samples.indices) {
            val snap = pool[iter and 63]
            dirty.clear()
            val t0 = System.nanoTime()
            testIndex.applyChunkSnapshot(snap, dirty)
            val t1 = System.nanoTime()
            samples[iter] = t1 - t0
            sink += dirty.size
            if ((iter and 63) == 63) {
                for (s in pool) {
                    dirty.clear()
                    testIndex.unloadChunk(s.chunkX, s.chunkZ, dirty)
                }
            }
        }
        val stats = summarize(samples)
        report.appendLine(
            "| applyChunkSnapshot (24-section chunk) | ${fmtUsMs(stats.avgNs)} | " +
                    "${fmtUs(stats.p50Ns.toDouble())} | ${fmtUs(stats.p95Ns.toDouble())} | ${fmtUs(stats.p99Ns.toDouble())} |"
        )
        assertTrue(sink > 0)
    }

    private fun benchmarkSingleThreadMultiPlayer(
        culler: SectionOcclusionCuller,
        report: StringBuilder
    ) {
        report.appendLine()
        report.appendLine("### 6A. Single-Worker-Thread Spread-Out Active Workload (per 1 simulated second = 20 ticks)")
        report.appendLine(
            "Rates per player/sec: 4.0 block steps (computeStartExitFaces), 0.27 section crossings (full BFS+diff), 0.25 visibility-changing edits (2 affected players each)."
        )
        report.appendLine("| Players | RD | CPU ms / sim-sec | % of 1 Worker Core | Steps/s | Crossings/s | Dirty Edits/s (Recomputes/s) |")
        report.appendLine("| --- | --- | --- | --- | --- | --- | --- |")

        val simSeconds = 4
        val warmupSeconds = 1
        var sink = 0L

        for (rd in intArrayOf(8, 10)) {
            for (playerCount in intArrayOf(50, 100, 200)) {
                val simFixture = buildOverworldFixture()
                val index = simFixture.worldIndex
                val viewers = HashMap<TrackingCell, HashSet<Int>>()
                val players = ArrayList<SimPlayer>(playerCount)
                val random = Random(1000 + playerCount * 31 + rd)

                for (p in 0..<playerCount) {
                    val cx = ((p * 7) % 20) - 10
                    val cz = ((p * 11) % 20) - 10
                    val center = TrackingCell(cx, 4, cz)
                    val altCenter = TrackingCell(if (cx < 9) cx + 1 else cx - 1, 4, cz)
                    val feetX = (cx shl 4) + 5
                    val feetY = 4 * 16 + 9
                    val feetZ = (cz shl 4) + 6
                    val mask = index.computeStartExitFaces(center, feetX, feetY + 1, feetZ, feetX, feetY, feetZ)
                    val vis = culler.computeVisibleSections(index, center, rd, mask, 0)
                    for (cell in vis) {
                        viewers.getOrPut(cell, ::HashSet) += p
                    }
                    players += SimPlayer(p, center, altCenter, false, feetX, feetY + 1, feetZ, feetX, feetY, feetZ, vis)
                }

                val touched = HashSet<TrackingCell>()
                val dirty = HashSet<TrackingCell>()
                val editCells = simFixture.editSections
                val editToggle = BooleanArray(editCells.size) { false }

                val stepsPerSec = playerCount * 4
                val crossingsTotal = (0.27 * playerCount * simSeconds).roundToInt()
                val editsTotal = (0.25 * playerCount * simSeconds).roundToInt()
                val crossingsWarmup = (0.27 * playerCount * warmupSeconds).roundToInt()
                val editsWarmup = (0.25 * playerCount * warmupSeconds).roundToInt()

                fun runWorkload(totalSteps: Int, totalCrossings: Int, totalEdits: Int) {
                    var playerCursor = 0
                    for (s in 0..<totalSteps) {
                        val pl = players[playerCursor++ % playerCount]
                        val dx = (s and 1)
                        val dz = ((s ushr 1) and 1)
                        sink += index.computeStartExitFaces(
                            pl.center,
                            pl.eyeX + dx, pl.eyeY, pl.eyeZ + dz,
                            pl.feetX + dx, pl.feetY, pl.feetZ + dz
                        )
                    }
                    repeat(totalCrossings) {
                        val pl = players[random.nextInt(playerCount)]
                        pl.usingAlt = !pl.usingAlt
                        val nextCenter = if (pl.usingAlt) pl.altCenter else pl.center
                        val baseX = (nextCenter.x shl 4) + 5
                        val baseZ = (nextCenter.z shl 4) + 6
                        val mask = index.computeStartExitFaces(
                            nextCenter, baseX, 4 * 16 + 10, baseZ, baseX, 4 * 16 + 9, baseZ
                        )
                        val newVis = culler.computeVisibleSections(index, nextCenter, rd, mask, 0)
                        diffAndUpdateViewers(pl.id, pl.visible, newVis, viewers)
                        pl.visible = newVis
                        sink += newVis.size
                    }
                    for (e in 0..<totalEdits) {
                        val editIdx = e % editCells.size
                        val editCell = editCells[editIdx]
                        val newOpaque = !editToggle[editIdx]
                        editToggle[editIdx] = newOpaque
                        touched.clear()
                        dirty.clear()
                        index.applyBlockChange(
                            (editCell.x shl 4) + 8,
                            (editCell.y shl 4) + 10,
                            (editCell.z shl 4) + 8,
                            newOpaque,
                            touched
                        )
                        index.recomputeTouchedSections(touched, dirty)
                        assertTrue(editCell in dirty, "Expected edit on $editCell to flip section visibility")
                        // Recompute 2 nearby affected players per dirty edit
                        for (k in 0..<2) {
                            val pl = players[(e * 2 + k) % playerCount]
                            val activeCenter = if (pl.usingAlt) pl.altCenter else pl.center
                            val baseX = (activeCenter.x shl 4) + 5
                            val baseZ = (activeCenter.z shl 4) + 6
                            val mask = index.computeStartExitFaces(
                                activeCenter, baseX, 4 * 16 + 10, baseZ, baseX, 4 * 16 + 9, baseZ
                            )
                            val newVis = culler.computeVisibleSections(index, activeCenter, rd, mask, 0)
                            diffAndUpdateViewers(pl.id, pl.visible, newVis, viewers)
                            pl.visible = newVis
                            sink += newVis.size
                        }
                    }
                }

                runWorkload(stepsPerSec * warmupSeconds, crossingsWarmup, editsWarmup)

                val t0 = System.nanoTime()
                runWorkload(stepsPerSec * simSeconds, crossingsTotal, editsTotal)
                val elapsedMs = (System.nanoTime() - t0) / 1_000_000.0

                val msPerSimSec = elapsedMs / simSeconds
                val corePct = (msPerSimSec / 1000.0) * 100.0
                val crossingsPerSec = crossingsTotal.toDouble() / simSeconds
                val editsPerSec = editsTotal.toDouble() / simSeconds
                report.appendLine(
                    "| $playerCount | $rd | ${fmt2(msPerSimSec)} ms | ${fmt2(corePct)}% | " +
                            "$stepsPerSec | ${fmt1(crossingsPerSec)} | ${fmt1(editsPerSec)} (${fmt1(editsPerSec * 2)}) |"
                )
            }
        }
        assertTrue(sink != 0L)
    }

    private fun benchmarkClusteredBursts(
        fixture: WorldFixture,
        culler: SectionOcclusionCuller,
        report: StringBuilder
    ) {
        report.appendLine()
        report.appendLine("### 6B. Clustered Hub/Base Burst (1 Dirty Edit Recomputing N Clustered Players Serially)")
        report.appendLine("| Clustered Players | RD | Avg Burst | p50 Burst | p95 Burst | p99 Burst | Avg / Player |")
        report.appendLine("| --- | --- | --- | --- | --- | --- | --- |")

        val index = fixture.worldIndex
        val burstCell = TrackingCell(1, 4, 0)
        assertTrue(burstCell in fixture.editSections)
        val bx = (burstCell.x shl 4) + 8
        val by = (burstCell.y shl 4) + 10
        val bz = (burstCell.z shl 4) + 8
        val touched = HashSet<TrackingCell>()
        val dirty = HashSet<TrackingCell>()
        var opaqueState = false
        var sink = 0L

        for (rd in intArrayOf(8, 10)) {
            for (playerCount in intArrayOf(25, 50, 100, 200)) {
                val viewers = HashMap<TrackingCell, HashSet<Int>>()
                val players = ArrayList<SimPlayer>(playerCount)
                for (p in 0..<playerCount) {
                    val cx = (p % 5) - 2
                    val cz = ((p / 5) % 5) - 2
                    val center = TrackingCell(cx, 4, cz)
                    val feetX = (cx shl 4) + 5
                    val feetY = 4 * 16 + 9
                    val feetZ = (cz shl 4) + 6
                    val mask = index.computeStartExitFaces(center, feetX, feetY + 1, feetZ, feetX, feetY, feetZ)
                    val vis = culler.computeVisibleSections(index, center, rd, mask, 0)
                    for (cell in vis) {
                        viewers.getOrPut(cell, ::HashSet) += p
                    }
                    players += SimPlayer(p, center, center, false, feetX, feetY + 1, feetZ, feetX, feetY, feetZ, vis)
                }

                val stats = measureLatencies(warmup = 5, iterations = 20) {
                    opaqueState = !opaqueState
                    touched.clear()
                    dirty.clear()
                    index.applyBlockChange(bx, by, bz, opaqueState, touched)
                    index.recomputeTouchedSections(touched, dirty)
                    assertTrue(burstCell in dirty)

                    for (pl in players) {
                        val mask = index.computeStartExitFaces(
                            pl.center, pl.eyeX, pl.eyeY, pl.eyeZ, pl.feetX, pl.feetY, pl.feetZ
                        )
                        val newVis = culler.computeVisibleSections(index, pl.center, rd, mask, 0)
                        diffAndUpdateViewers(pl.id, pl.visible, newVis, viewers)
                        pl.visible = newVis
                        sink += newVis.size
                    }
                }

                val avgMs = stats.avgNs / 1_000_000.0
                val p50Ms = stats.p50Ns / 1_000_000.0
                val p95Ms = stats.p95Ns / 1_000_000.0
                val p99Ms = stats.p99Ns / 1_000_000.0
                val perPlayerUs = stats.avgNs / (playerCount * 1000.0)
                report.appendLine(
                    "| $playerCount | $rd | ${fmt2(avgMs)} ms | ${fmt2(p50Ms)} ms | " +
                            "${fmt2(p95Ms)} ms | ${fmt2(p99Ms)} ms | ${fmt1(perPlayerUs)} us |"
                )
            }
        }
        // Restore burst cell back to open state
        if (opaqueState) {
            touched.clear()
            dirty.clear()
            index.applyBlockChange(bx, by, bz, false, touched)
            index.recomputeTouchedSections(touched, dirty)
        }
        assertTrue(sink > 0)
    }

    private fun benchmarkHeapFootprint(
        fixture: WorldFixture,
        culler: SectionOcclusionCuller,
        report: StringBuilder
    ) {
        report.appendLine()
        report.appendLine("### 7. Retained JVM Heap Footprint (Player Visible Sets + occludedSectionViewers)")
        report.appendLine("| Players | RD | Scenario | Total Cell Entries | Distinct Cells | Retained Heap | Heap / Player |")
        report.appendLine("| --- | --- | --- | --- | --- | --- | --- |")

        for (rd in intArrayOf(8, 10)) {
            for (isOpenAir in booleanArrayOf(false, true)) {
                val index = if (isOpenAir) fixture.emptyIndex else fixture.worldIndex
                val scenario = if (isOpenAir) "Open Air" else "Surface (Overground)"
                for (playerCount in intArrayOf(50, 100, 200)) {
                    val baseBytes = settledUsedBytes()
                    val retainedSets = ArrayList<HashSet<TrackingCell>>(playerCount)
                    val retainedViewers = HashMap<TrackingCell, HashSet<Int>>()
                    var totalEntries = 0L

                    for (p in 0..<playerCount) {
                        val cx = ((p * 7) % 24) - 12
                        val cz = ((p * 11) % 24) - 12
                        val center = TrackingCell(cx, 4, cz)
                        val mask = if (isOpenAir) ALL_FACES_MASK else index.computeStartExitFaces(
                            center,
                            (cx shl 4) + 5, 4 * 16 + 10, (cz shl 4) + 6,
                            (cx shl 4) + 5, 4 * 16 + 9, (cz shl 4) + 6
                        )
                        val vis = culler.computeVisibleSections(index, center, rd, mask, 0)
                        retainedSets += vis
                        totalEntries += vis.size
                        for (cell in vis) {
                            retainedViewers.getOrPut(cell, ::HashSet) += p
                        }
                    }

                    val afterBytes = settledUsedBytes()
                    // Keep references alive until after heap sampling
                    assertEquals(playerCount, retainedSets.size)
                    assertTrue(retainedViewers.isNotEmpty())

                    val deltaBytes = (afterBytes - baseBytes).coerceAtLeast(0L)
                    val totalMb = deltaBytes / (1024.0 * 1024.0)
                    val kbPerPlayer = deltaBytes / (1024.0 * playerCount)
                    report.appendLine(
                        "| $playerCount | $rd | $scenario | $totalEntries | ${retainedViewers.size} | " +
                                "${fmt2(totalMb)} MB | ${fmt1(kbPerPlayer)} KB |"
                    )
                }
            }
        }
    }

    private fun buildOverworldFixture(): WorldFixture {
        val worldIndex = SectionOcclusionIndex()
        val emptyIndex = SectionOcclusionIndex()
        val random = Random(42)
        val dirty = HashSet<TrackingCell>()
        val chunkSnapshots = ArrayList<ChunkOcclusionSnapshot>(1024)
        val editSections = ArrayList<TrackingCell>()

        // Prebuild reusable solid 4096 template for shallow carving
        val solidTemplate = LongArray(64) { -1L }

        // Prebuild edit-section locations: spread around sy=4 surface
        val editCellSet = HashSet<TrackingCell>()
        for (cx in -10..10 step 4) {
            for (cz in -10..10 step 4) {
                // Ensure (1, 4, 0) is also an edit section for clustered burst testing
                editCellSet += TrackingCell(if (cx == -2 && cz == -2) 1 else cx, 4, if (cx == -2 && cz == -2) 0 else cz)
            }
        }
        editCellSet += TrackingCell(1, 4, 0)
        editCellSet.remove(TrackingCell(0, 4, 0))

        for (cx in -16..15) {
            for (cz in -16..15) {
                val sections = ArrayList<ChunkSectionSnapshot>(10)

                // sy in -4..0: ~85% fully solid, ~15% mixed cave tunnels
                for (sy in -4..0) {
                    if (random.nextDouble() < 0.85) {
                        sections += ChunkSectionSnapshot(sy, 4096, null)
                    } else {
                        val bits = solidTemplate.copyOf()
                        var count = 4096
                        // Carve a cave tunnel
                        val zOff = random.nextInt(4, 11)
                        for (x in 0..<16) for (dy in 5..8) for (dz in zOff..(zOff + 2)) {
                            if (isBitSet(bits, localIndex(x, dy, dz))) {
                                clearBit(bits, localIndex(x, dy, dz))
                                count--
                            }
                        }
                        sections += ChunkSectionSnapshot(sy, count, bits)
                    }
                }

                // sy in 1..3: shallow underground mixed sections (~65-85% opaque)
                for (sy in 1..3) {
                    sections += if (sy == 2 && cx == 0 && cz == 0) {
                        // Enclosed underground room with 1 doorway toward +X
                        val bits = solidTemplate.copyOf()
                        var count = 4096
                        for (y in 3..9) for (z in 3..12) for (x in 3..12) {
                            clearBit(bits, localIndex(x, y, z))
                            count--
                        }
                        for (y in 4..5) for (z in 7..8) for (x in 13..15) {
                            clearBit(bits, localIndex(x, y, z))
                            count--
                        }
                        ChunkSectionSnapshot(sy, count, bits)
                    } else if (sy == 2 && cx == 1 && cz == 0) {
                        // Dead-end cavern connected from (0, 2, 0) west doorway
                        val bits = solidTemplate.copyOf()
                        var count = 4096
                        for (y in 4..7) for (z in 6..9) for (x in 0..8) {
                            clearBit(bits, localIndex(x, y, z))
                            count--
                        }
                        ChunkSectionSnapshot(sy, count, bits)
                    } else {
                        val bits = solidTemplate.copyOf()
                        var count = 4096
                        val numPockets = 3 + random.nextInt(3)
                        repeat(numPockets) {
                            val rx0 = random.nextInt(1, 10)
                            val ry0 = random.nextInt(1, 10)
                            val rz0 = random.nextInt(1, 10)
                            val rx1 = minOf(15, rx0 + random.nextInt(3, 7))
                            val ry1 = minOf(14, ry0 + random.nextInt(3, 6))
                            val rz1 = minOf(15, rz0 + random.nextInt(3, 7))
                            for (y in ry0..ry1) for (z in rz0..rz1) for (x in rx0..rx1) {
                                val idx = localIndex(x, y, z)
                                if (isBitSet(bits, idx)) {
                                    clearBit(bits, idx)
                                    count--
                                }
                            }
                        }
                        ChunkSectionSnapshot(sy, count, bits)
                    }
                }

                // sy == 4: surface/base mixed section (~35-48% opaque)
                run {
                    val bits = LongArray(64)
                    var count = 0
                    for (y in 0..4) for (z in 0..<16) for (x in 0..<16) {
                        setBit(bits, localIndex(x, y, z))
                        count++
                    }
                    val cell = TrackingCell(cx, 4, cz)
                    if (cell in editCellSet) {
                        // Dividing wall at x=8 separating WEST & EAST, with 1-block gap at (8, 10, 8)
                        for (y in 5..15) for (z in 0..<16) {
                            setBit(bits, localIndex(8, y, z))
                            count++
                        }
                        clearBit(bits, localIndex(8, 10, 8))
                        count--
                        editSections += cell
                    } else {
                        // Random surface walls/obstacles keeping center standing spot (7..9, 8..11, 7..9) open
                        val wallZ = if (random.nextBoolean()) 2 else 13
                        for (y in 5..9) for (x in 2..13) {
                            if (x == 6 || x == 7) continue // doorway
                            if (setIfClear(bits, localIndex(x, y, wallZ))) count++
                        }
                        val wallX = if (random.nextBoolean()) 2 else 13
                        for (y in 5..8) for (z in 3..12) {
                            if (z == 8) continue // window
                            if (setIfClear(bits, localIndex(wallX, y, z))) count++
                        }
                    }
                    sections += ChunkSectionSnapshot(4, count, bits)
                }

                val snapshot = ChunkOcclusionSnapshot(cx, cz, -4, 19, sections)
                worldIndex.applyChunkSnapshot(snapshot, dirty)
                if (cx in 2..9 && cz in 2..9) {
                    chunkSnapshots += snapshot
                }
            }
        }

        return WorldFixture(worldIndex, emptyIndex, chunkSnapshots, editSections)
    }

    private fun diffAndUpdateViewers(
        playerId: Int,
        oldVisible: HashSet<TrackingCell>,
        newVisible: HashSet<TrackingCell>,
        viewers: HashMap<TrackingCell, HashSet<Int>>
    ) {
        for (cell in oldVisible) {
            if (cell !in newVisible) {
                val set = viewers[cell] ?: continue
                set.remove(playerId)
                if (set.isEmpty()) {
                    viewers.remove(cell)
                }
            }
        }
        for (cell in newVisible) {
            if (cell !in oldVisible) {
                viewers.getOrPut(cell, ::HashSet) += playerId
            }
        }
    }

    private inline fun measureLatencies(
        warmup: Int,
        iterations: Int,
        block: () -> Unit
    ): LatencyStats {
        repeat(warmup) {
            block()
        }
        val samples = LongArray(iterations)
        for (i in 0..<iterations) {
            val t0 = System.nanoTime()
            block()
            samples[i] = System.nanoTime() - t0
        }
        return summarize(samples)
    }

    private fun summarize(samples: LongArray): LatencyStats {
        val sorted = samples.copyOf().apply { sort() }
        return LatencyStats(
            count = samples.size,
            avgNs = samples.average(),
            p50Ns = sorted[((sorted.size - 1) * 0.50).toInt()],
            p95Ns = sorted[((sorted.size - 1) * 0.95).toInt()],
            p99Ns = sorted[((sorted.size - 1) * 0.99).toInt()]
        )
    }

    private fun settledUsedBytes(): Long {
        val runtime = Runtime.getRuntime()
        repeat(3) {
            System.gc()
            Thread.sleep(40)
        }
        return runtime.totalMemory() - runtime.freeMemory()
    }

    private fun zWallCheck(x: Int): Boolean =
        x != 5 && x != 10

    private fun setIfClear(bits: LongArray, idx: Int): Boolean {
        if (isBitSet(bits, idx)) return false
        setBit(bits, idx)
        return true
    }

    private fun isBitSet(bits: LongArray, idx: Int): Boolean =
        (bits[idx ushr 6] and (1L shl (idx and 63))) != 0L

    private fun setBit(bits: LongArray, idx: Int) {
        bits[idx ushr 6] = bits[idx ushr 6] or (1L shl (idx and 63))
    }

    private fun clearBit(bits: LongArray, idx: Int) {
        bits[idx ushr 6] = bits[idx ushr 6] and (1L shl (idx and 63)).inv()
    }

    private fun fmtUs(ns: Double): String =
        String.format(Locale.US, "%.1f us", ns / 1_000.0)

    private fun fmtUsMs(ns: Double): String =
        String.format(Locale.US, "%.1f us (%.3f ms)", ns / 1_000.0, ns / 1_000_000.0)

    private fun fmt1(value: Double): String =
        String.format(Locale.US, "%.1f", value)

    private fun fmt2(value: Double): String =
        String.format(Locale.US, "%.2f", value)

}