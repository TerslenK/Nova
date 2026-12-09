package xyz.xenondevs.nova.packetentity

import org.junit.jupiter.api.Test
import kotlin.random.Random
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

internal class SectionOcclusionTest {

    @Test
    fun `empty and sparse sections hit min-cut fast path`() {
        val solver = SectionVisibilitySolver()
        val bits = LongArray(64)

        assertEquals(SectionVisibility.ALL_VISIBLE, solver.computeVisibility(bits, 0))

        // 255 opaque blocks cannot form a 16x16=256 cut across a section
        for (i in 0..<255) {
            setOpaque(bits, i and 15, 0, (i ushr 4) and 15)
        }
        assertEquals(SectionVisibility.ALL_VISIBLE, solver.computeVisibility(bits, 255))
    }

    @Test
    fun `fully opaque section has no open faces`() {
        val solver = SectionVisibilitySolver()
        val bits = LongArray(64) { -1L }

        val vis = solver.computeVisibility(bits, 4096)
        assertEquals(SectionVisibility.ALL_OPAQUE, vis)
        assertEquals(0, vis.openFaceMask())
        for (face in 0..<6) {
            assertFalse(vis.isFaceOpen(face))
        }
    }

    @Test
    fun `horizontal floor inside section separates up and down faces`() {
        val solver = SectionVisibilitySolver()
        val bits = LongArray(64)
        var count = 0
        for (x in 0..<16) for (z in 0..<16) {
            setOpaque(bits, x, 8, z)
            count++
        }

        val vis = solver.computeVisibility(bits, count)
        assertEquals(ALL_FACES_MASK, vis.openFaceMask())
        assertFalse(vis.canSee(FACE_UP, FACE_DOWN))
        assertFalse(vis.canSee(FACE_DOWN, FACE_UP))
        assertTrue(vis.canSee(FACE_UP, FACE_NORTH))
        assertTrue(vis.canSee(FACE_DOWN, FACE_NORTH))
        assertTrue(vis.canSee(FACE_WEST, FACE_EAST))

        // Camera above floor cannot reach DOWN; camera below floor cannot reach UP
        val above = solver.computeReachableFaces(bits, 7, 10, 7)
        assertEquals(ALL_FACES_MASK and (1 shl FACE_DOWN).inv(), above)

        val below = solver.computeReachableFaces(bits, 7, 4, 7)
        assertEquals(ALL_FACES_MASK and (1 shl FACE_UP).inv(), below)

        // Inside opaque block returns -1
        assertEquals(-1, solver.computeReachableFaces(bits, 7, 8, 7))
    }

    @Test
    fun `floor at y=0 closes down face while keeping other faces connected`() {
        val solver = SectionVisibilitySolver()
        val bits = LongArray(64)
        for (x in 0..<16) for (z in 0..<16) {
            setOpaque(bits, x, 0, z)
        }

        val vis = solver.computeVisibility(bits, 256)
        assertFalse(vis.isFaceOpen(FACE_DOWN))
        assertEquals(ALL_FACES_MASK and (1 shl FACE_DOWN).inv(), vis.openFaceMask())
        assertTrue(vis.canSee(FACE_UP, FACE_NORTH))
        assertTrue(vis.canSee(FACE_WEST, FACE_EAST))
        assertFalse(vis.canSee(FACE_DOWN, FACE_UP))
    }

    @Test
    fun `vertical wall separates west and east until one block hole is punched`() {
        val solver = SectionVisibilitySolver()
        val bits = LongArray(64)
        for (y in 0..<16) for (z in 0..<16) {
            setOpaque(bits, 8, y, z)
        }

        val blocked = solver.computeVisibility(bits, 256)
        assertFalse(blocked.canSee(FACE_WEST, FACE_EAST))
        assertFalse(blocked.canSee(FACE_EAST, FACE_WEST))
        assertTrue(blocked.canSee(FACE_WEST, FACE_UP))
        assertTrue(blocked.canSee(FACE_EAST, FACE_UP))

        // Punch a single 1x1 hole at (8, 7, 7)
        clearOpaque(bits, 8, 7, 7)
        val opened = solver.computeVisibility(bits, 255)
        assertEquals(SectionVisibility.ALL_VISIBLE, opened)
    }

    @Test
    fun `single-face alcove opens only that face`() {
        val solver = SectionVisibilitySolver()
        val bits = LongArray(64) { -1L }
        clearOpaque(bits, 8, 8, 0) // open only on FACE_NORTH (z = 0)

        val vis = solver.computeVisibility(bits, 4095)
        assertEquals(1 shl FACE_NORTH, vis.openFaceMask())
        assertTrue(vis.canSee(FACE_NORTH, FACE_NORTH))
        assertFalse(vis.canSee(FACE_NORTH, FACE_SOUTH))
        assertEquals(1 shl FACE_NORTH, vis.exitMaskFrom(1 shl FACE_NORTH))
    }

    @Test
    fun `incremental index updates match full solves and accurately report dirty transitions`() {
        val index = SectionOcclusionIndex()
        val touched = HashSet<TrackingCell>()
        val dirty = HashSet<TrackingCell>()
        val cell = TrackingCell(0, 0, 0)

        // 0 -> 1 opaque block: still ALL_VISIBLE, not dirty
        index.applyBlockChange(0, 0, 0, true, touched)
        index.recomputeTouchedSections(touched, dirty)
        assertEquals(1, index.trackedSectionCount)
        assertTrue(dirty.isEmpty())

        // 1 -> 0 opaque blocks: section evicted, still ALL_VISIBLE, not dirty
        touched.clear()
        index.applyBlockChange(0, 0, 0, false, touched)
        index.recomputeTouchedSections(touched, dirty)
        assertEquals(0, index.trackedSectionCount)
        assertTrue(dirty.isEmpty())

        // Build solid floor at y=0 (256 blocks): transitions ALL_VISIBLE -> down-closed (dirty)
        touched.clear()
        dirty.clear()
        for (x in 0..<16) for (z in 0..<16) {
            index.applyBlockChange(x, 0, z, true, touched)
        }
        index.recomputeTouchedSections(touched, dirty)
        assertEquals(setOf(cell), dirty)
        assertFalse(index.getVisibility(cell).isFaceOpen(FACE_DOWN))

        // Fill remaining blocks to 4096: transitions to ALL_OPAQUE (dirty)
        touched.clear()
        dirty.clear()
        for (y in 1..<16) for (z in 0..<16) for (x in 0..<16) {
            index.applyBlockChange(x, y, z, true, touched)
        }
        index.recomputeTouchedSections(touched, dirty)
        assertEquals(setOf(cell), dirty)
        assertEquals(SectionVisibility.ALL_OPAQUE, index.getVisibility(cell))
        assertEquals(1, index.opaqueSectionCount)
        assertEquals(0, index.mixedSectionCount)

        // Break 1 interior block (4096 -> 4095): visibility is still ALL_OPAQUE (interior cavity touches no face)
        touched.clear()
        dirty.clear()
        index.applyBlockChange(8, 8, 8, false, touched)
        index.recomputeTouchedSections(touched, dirty)
        assertTrue(dirty.isEmpty())
        assertEquals(SectionVisibility.ALL_OPAQUE, index.getVisibility(cell))
        assertEquals(0, index.opaqueSectionCount)
        assertEquals(1, index.mixedSectionCount)

        // Break 1 boundary block on UP face: transitions out of ALL_OPAQUE (dirty)
        touched.clear()
        dirty.clear()
        index.applyBlockChange(8, 15, 8, false, touched)
        index.recomputeTouchedSections(touched, dirty)
        assertEquals(setOf(cell), dirty)
        assertTrue(index.getVisibility(cell).isFaceOpen(FACE_UP))

        // Unload chunk marks dirty and removes tracked section
        dirty.clear()
        index.unloadChunk(0, 0, dirty)
        assertEquals(setOf(cell), dirty)
        assertEquals(0, index.trackedSectionCount)
        assertEquals(SectionVisibility.ALL_VISIBLE, index.getVisibility(cell))
    }

    @Test
    fun `incremental index matches fresh solver on random edits`() {
        val index = SectionOcclusionIndex()
        val solver = SectionVisibilitySolver()
        val referenceBits = LongArray(64)
        var referenceCount = 0
        val random = Random(1337)
        val cell = TrackingCell(2, -1, 3)
        val baseX = cell.x shl 4
        val baseY = cell.y shl 4
        val baseZ = cell.z shl 4
        val touched = HashSet<TrackingCell>()
        val dirty = HashSet<TrackingCell>()

        repeat(100) {
            touched.clear()
            dirty.clear()
            repeat(80) {
                val lx = random.nextInt(16)
                val ly = random.nextInt(16)
                val lz = random.nextInt(16)
                val opaque = random.nextBoolean()
                val idx = localIndex(lx, ly, lz)
                val wasOpaque = (referenceBits[idx ushr 6] and (1L shl (idx and 63))) != 0L
                if (wasOpaque != opaque) {
                    if (opaque) {
                        setOpaque(referenceBits, lx, ly, lz)
                        referenceCount++
                    } else {
                        clearOpaque(referenceBits, lx, ly, lz)
                        referenceCount--
                    }
                }
                index.applyBlockChange(baseX + lx, baseY + ly, baseZ + lz, opaque, touched)
            }
            index.recomputeTouchedSections(touched, dirty)
            assertEquals(solver.computeVisibility(referenceBits, referenceCount), index.getVisibility(cell))
        }
    }

    @Test
    fun `culler shows all sections in open air`() {
        val index = SectionOcclusionIndex()
        val culler = SectionOcclusionCuller()
        val visible = culler.computeVisibleSections(index, TrackingCell(0, 0, 0), 3, ALL_FACES_MASK)
        assertEquals(7 * 7 * 7, visible.size)
    }

    @Test
    fun `culler hides underground sections below solid ground layer`() {
        val index = SectionOcclusionIndex()
        val culler = SectionOcclusionCuller()
        val touched = HashSet<TrackingCell>()
        val dirty = HashSet<TrackingCell>()

        // Solid ground at y=0 (section bottom) across x in -48..63, z in -48..63
        for (x in -48..<64) for (z in -48..<64) {
            index.applyBlockChange(x, 0, z, true, touched)
        }
        index.recomputeTouchedSections(touched, dirty)

        val center = TrackingCell(0, 0, 0)
        val startMask = index.computeStartExitFaces(center, 8, 3, 8, 8, 2, 8)
        assertEquals(ALL_FACES_MASK and (1 shl FACE_DOWN).inv(), startMask)

        val visible = culler.computeVisibleSections(index, center, 3, startMask)
        // No section with y < 0 should be visible
        assertTrue(
            visible.none { it.y < 0 },
            "Expected all underground sections to be culled, got ${visible.filter { it.y < 0 }}"
        )
        // Surface and sky sections (y >= 0) should all be visible
        assertEquals(7 * 4 * 7, visible.size)

        // Breaking a 1-block hole in the ground at (8, 0, 8) opens underground visibility
        touched.clear()
        dirty.clear()
        index.applyBlockChange(8, 0, 8, false, touched)
        index.recomputeTouchedSections(touched, dirty)
        val openMask = index.computeStartExitFaces(center, 8, 3, 8, 8, 2, 8)
        val visibleAfterBreak = culler.computeVisibleSections(index, center, 3, openMask)
        assertTrue(TrackingCell(0, -1, 0) in visibleAfterBreak)
        assertTrue(TrackingCell(0, -2, 0) in visibleAfterBreak)
    }

    @Test
    fun `culler hides basement below mid-section floor inside walled room`() {
        val index = SectionOcclusionIndex()
        val culler = SectionOcclusionCuller()
        val touched = HashSet<TrackingCell>()
        val dirty = HashSet<TrackingCell>()

        // Floor at y=8 inside player's section (0, 0, 0) and solid walls around the horizontal perimeter
        for (x in 0..<16) for (z in 0..<16) {
            index.applyBlockChange(x, 8, z, true, touched)
        }
        fillSectionSolid(index, TrackingCell(-1, 0, 0), touched)
        fillSectionSolid(index, TrackingCell(1, 0, 0), touched)
        fillSectionSolid(index, TrackingCell(0, 0, -1), touched)
        fillSectionSolid(index, TrackingCell(0, 0, 1), touched)
        index.recomputeTouchedSections(touched, dirty)

        val center = TrackingCell(0, 0, 0)
        val startMask = index.computeStartExitFaces(center, 8, 11, 8, 8, 10, 8)
        assertEquals(ALL_FACES_MASK and (1 shl FACE_DOWN).inv(), startMask)

        val visible = culler.computeVisibleSections(index, center, 2, startMask)
        assertTrue(visible.none { it.y < 0 }, "Expected basement below mid-section floor to be culled")

        // Breaking a 1-block trapdoor at (8, 8, 8) reveals the basement
        touched.clear()
        dirty.clear()
        index.applyBlockChange(8, 8, 8, false, touched)
        index.recomputeTouchedSections(touched, dirty)
        val openMask = index.computeStartExitFaces(center, 8, 11, 8, 8, 10, 8)
        val visibleAfterBreak = culler.computeVisibleSections(index, center, 2, openMask)
        assertTrue(TrackingCell(0, -1, 0) in visibleAfterBreak)
    }

    @Test
    fun `culler hides sections behind solid wall and reveals them through a 1-block window`() {
        val index = SectionOcclusionIndex()
        val culler = SectionOcclusionCuller()
        val touched = HashSet<TrackingCell>()
        val dirty = HashSet<TrackingCell>()

        // Fill the entire wall plane x = 16..31 (section x = 1) for y, z in -2..2
        for (sy in -2..2) for (sz in -2..2) {
            for (y in 0..<16) for (z in 0..<16) {
                index.applyBlockChange(16, (sy shl 4) + y, (sz shl 4) + z, true, touched)
            }
        }
        index.recomputeTouchedSections(touched, dirty)

        val center = TrackingCell(0, 0, 0)
        val visibleBlocked = culler.computeVisibleSections(index, center, 2, ALL_FACES_MASK)
        assertTrue(visibleBlocked.none { it.x >= 1 }, "Expected everything at x >= 1 to be culled")
        assertTrue(TrackingCell(-1, 0, 0) in visibleBlocked)
        assertTrue(TrackingCell(-2, 0, 0) in visibleBlocked)

        // Punch a 1-block window at (16, 8, 8) in section (1, 0, 0)
        touched.clear()
        dirty.clear()
        index.applyBlockChange(16, 8, 8, false, touched)
        index.recomputeTouchedSections(touched, dirty)

        val visibleWindow = culler.computeVisibleSections(index, center, 2, ALL_FACES_MASK)
        assertTrue(TrackingCell(1, 0, 0) in visibleWindow)
        assertTrue(TrackingCell(2, 0, 0) in visibleWindow)
    }

    @Test
    fun `monotonic DAG BFS accumulates multiple entry faces before expanding diagonal section`() {
        val index = SectionOcclusionIndex()
        val culler = SectionOcclusionCuller()
        val touched = HashSet<TrackingCell>()
        val dirty = HashSet<TrackingCell>()

        // In section (1, 0, 1), create two completely disjoint straight tunnels:
        //  - Tunnel A along Z at (x=2, y=2, z=0..15): connects FACE_NORTH <-> FACE_SOUTH only
        //  - Tunnel B along X at (x=0..15, y=12, z=12): connects FACE_WEST <-> FACE_EAST only
        // Fill the rest of (1, 0, 1) solid, and also fill (2, 0, 0) and (0, 0, 2) solid so
        // (2, 0, 1) and (1, 0, 2) can ONLY be reached through (1, 0, 1).
        fillSectionSolid(index, TrackingCell(1, 0, 1), touched)
        fillSectionSolid(index, TrackingCell(2, 0, 0), touched)
        fillSectionSolid(index, TrackingCell(0, 0, 2), touched)
        for (y in -2..2) {
            if (y != 0) {
                fillSectionSolid(index, TrackingCell(2, y, 1), touched)
                fillSectionSolid(index, TrackingCell(1, y, 2), touched)
                fillSectionSolid(index, TrackingCell(1, y, 1), touched)
            }
        }

        for (z in 0..<16) index.applyBlockChange(16 + 2, 2, 16 + z, false, touched)
        for (x in 0..<16) index.applyBlockChange(16 + x, 12, 16 + 12, false, touched)
        index.recomputeTouchedSections(touched, dirty)

        val diagVis = index.getVisibility(TrackingCell(1, 0, 1))
        assertTrue(diagVis.canSee(FACE_NORTH, FACE_SOUTH))
        assertTrue(diagVis.canSee(FACE_WEST, FACE_EAST))
        assertFalse(diagVis.canSee(FACE_NORTH, FACE_EAST))
        assertFalse(diagVis.canSee(FACE_WEST, FACE_SOUTH))

        val visible = culler.computeVisibleSections(index, TrackingCell(0, 0, 0), 2, ALL_FACES_MASK)
        assertTrue(TrackingCell(1, 0, 1) in visible)
        assertTrue(TrackingCell(1, 0, 2) in visible, "Expected (1,0,2) reachable via NORTH->SOUTH tunnel")
        assertTrue(TrackingCell(2, 0, 1) in visible, "Expected (2,0,1) reachable via WEST->EAST tunnel")
    }

    @Test
    fun `alwaysVisibleRadius reveals immediate neighbors without leaking past solid walls`() {
        val index = SectionOcclusionIndex()
        val culler = SectionOcclusionCuller()
        val touched = HashSet<TrackingCell>()
        val dirty = HashSet<TrackingCell>()

        // Surround (0, 0, 0) with completely solid sections in shell radius 1
        for (dx in -1..1) for (dy in -1..1) for (dz in -1..1) {
            if (dx == 0 && dy == 0 && dz == 0)
                continue
            fillSectionSolid(index, TrackingCell(dx, dy, dz), touched)
        }
        index.recomputeTouchedSections(touched, dirty)

        val visibleR0 =
            culler.computeVisibleSections(index, TrackingCell(0, 0, 0), 2, ALL_FACES_MASK, alwaysVisibleRadius = 0)
        assertEquals(setOf(TrackingCell(0, 0, 0)), visibleR0)

        val visibleR1 =
            culler.computeVisibleSections(index, TrackingCell(0, 0, 0), 2, ALL_FACES_MASK, alwaysVisibleRadius = 1)
        assertEquals(27, visibleR1.size)
        assertTrue(visibleR1.none { maxOf(kotlin.math.abs(it.x), kotlin.math.abs(it.y), kotlin.math.abs(it.z)) >= 2 })
    }

    private fun fillSectionSolid(index: SectionOcclusionIndex, cell: TrackingCell, touched: MutableSet<TrackingCell>) {
        val bx = cell.x shl 4
        val by = cell.y shl 4
        val bz = cell.z shl 4
        for (y in 0..<16) for (z in 0..<16) for (x in 0..<16) {
            index.applyBlockChange(bx + x, by + y, bz + z, true, touched)
        }
    }

    private fun setOpaque(bits: LongArray, x: Int, y: Int, z: Int) {
        val idx = localIndex(x, y, z)
        bits[idx ushr 6] = bits[idx ushr 6] or (1L shl (idx and 63))
    }

    private fun clearOpaque(bits: LongArray, x: Int, y: Int, z: Int) {
        val idx = localIndex(x, y, z)
        bits[idx ushr 6] = bits[idx ushr 6] and (1L shl (idx and 63)).inv()
    }

}
