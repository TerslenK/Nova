package xyz.xenondevs.nova.packetentity

import net.minecraft.world.level.block.state.BlockState
import net.minecraft.world.level.chunk.LevelChunk
import kotlin.math.abs

internal const val FACE_DOWN = 0
internal const val FACE_UP = 1
internal const val FACE_NORTH = 2
internal const val FACE_SOUTH = 3
internal const val FACE_WEST = 4
internal const val FACE_EAST = 5

internal const val ALL_FACES_MASK = 0b111111

private val FACE_DX = intArrayOf(0, 0, 0, 0, -1, 1)
private val FACE_DY = intArrayOf(-1, 1, 0, 0, 0, 0)
private val FACE_DZ = intArrayOf(0, 0, -1, 1, 0, 0)

private const val SECTION_VOLUME = 4096
private const val MIN_CUT_OPAQUE_COUNT = 256

/**
 * Packs a 6x6 face-to-face visibility matrix for a 16x16x16 chunk section into the lower 36 bits of a [Long].
 *
 * Bit `(from * 6 + to)` is set iff there is a connected path of non-opaque blocks inside the section
 * from face [from] to face [to]. Diagonal bit `(face * 7)` is set iff [face] contains at least one
 * non-opaque block.
 */
@JvmInline
internal value class SectionVisibility(val bits: Long) {

    fun canSee(from: Int, to: Int): Boolean =
        ((bits ushr (from * 6 + to)) and 1L) != 0L

    fun isFaceOpen(face: Int): Boolean =
        ((bits ushr (face * 7)) and 1L) != 0L

    fun openFaceMask(): Int {
        var mask = 0
        for (face in 0..<6) {
            if (isFaceOpen(face))
                mask = mask or (1 shl face)
        }
        return mask
    }

    fun exitMaskFrom(entryFaceMask: Int): Int {
        var mask = entryFaceMask and ALL_FACES_MASK
        var result = 0
        while (mask != 0) {
            val face = Integer.numberOfTrailingZeros(mask)
            mask = mask and (mask - 1)
            result = result or ((bits ushr (face * 6)).toInt() and ALL_FACES_MASK)
        }
        return result
    }

    companion object {

        val ALL_VISIBLE = SectionVisibility((1L shl 36) - 1L)
        val ALL_OPAQUE = SectionVisibility(0L)

    }

}

/**
 * Reusable, allocation-free solver for 16x16x16 section face visibility and intra-section camera reachability.
 */
internal class SectionVisibilitySolver {

    private val visited = LongArray(64)
    private val queue = IntArray(SECTION_VOLUME)

    fun computeVisibility(opaqueBits: LongArray, opaqueCount: Int): SectionVisibility {
        if (opaqueCount < MIN_CUT_OPAQUE_COUNT)
            return SectionVisibility.ALL_VISIBLE
        if (opaqueCount >= SECTION_VOLUME)
            return SectionVisibility.ALL_OPAQUE

        visited.fill(0L)
        var resultBits = 0L

        // Only components touching at least one boundary face can affect face-to-face visibility.
        // Scan all 6 boundary faces (y=0, y=15, z=0, z=15, x=0, x=15).
        for (y in 0..<16) {
            val yBoundary = y == 0 || y == 15
            val yBase = y shl 8
            for (z in 0..<16) {
                val yzBoundary = yBoundary || z == 0 || z == 15
                val yzBase = yBase or (z shl 4)
                if (yzBoundary) {
                    for (x in 0..<16) {
                        val idx = yzBase or x
                        if (isOpaqueOrVisited(opaqueBits, idx))
                            continue
                        val faceMask = floodFillFaces(opaqueBits, idx)
                        resultBits = addComponentFaces(resultBits, faceMask)
                        if (resultBits == SectionVisibility.ALL_VISIBLE.bits)
                            return SectionVisibility.ALL_VISIBLE
                    }
                } else {
                    val westIdx = yzBase
                    if (!isOpaqueOrVisited(opaqueBits, westIdx)) {
                        val faceMask = floodFillFaces(opaqueBits, westIdx)
                        resultBits = addComponentFaces(resultBits, faceMask)
                        if (resultBits == SectionVisibility.ALL_VISIBLE.bits)
                            return SectionVisibility.ALL_VISIBLE
                    }
                    val eastIdx = yzBase or 15
                    if (!isOpaqueOrVisited(opaqueBits, eastIdx)) {
                        val faceMask = floodFillFaces(opaqueBits, eastIdx)
                        resultBits = addComponentFaces(resultBits, faceMask)
                        if (resultBits == SectionVisibility.ALL_VISIBLE.bits)
                            return SectionVisibility.ALL_VISIBLE
                    }
                }
            }
        }

        return SectionVisibility(resultBits)
    }

    /**
     * Flood-fills from a local block position `(localX, localY, localZ)` inside a section and returns
     * the 6-bit mask of boundary faces reachable from that block, or `-1` if the start block itself is opaque.
     */
    fun computeReachableFaces(opaqueBits: LongArray, localX: Int, localY: Int, localZ: Int): Int {
        val startIdx = localIndex(localX, localY, localZ)
        if (isBitSet(opaqueBits, startIdx))
            return -1
        visited.fill(0L)
        return floodFillFaces(opaqueBits, startIdx)
    }

    private fun floodFillFaces(opaqueBits: LongArray, startIdx: Int): Int {
        setBit(visited, startIdx)
        queue[0] = startIdx
        var head = 0
        var tail = 1
        var faceMask = 0

        while (head < tail) {
            val idx = queue[head++]
            val x = idx and 15
            val z = (idx ushr 4) and 15
            val y = idx ushr 8

            if (x == 0) {
                faceMask = faceMask or (1 shl FACE_WEST)
            } else {
                val n = idx - 1
                if (!isOpaqueOrVisited(opaqueBits, n)) {
                    setBit(visited, n)
                    queue[tail++] = n
                }
            }
            if (x == 15) {
                faceMask = faceMask or (1 shl FACE_EAST)
            } else {
                val n = idx + 1
                if (!isOpaqueOrVisited(opaqueBits, n)) {
                    setBit(visited, n)
                    queue[tail++] = n
                }
            }
            if (z == 0) {
                faceMask = faceMask or (1 shl FACE_NORTH)
            } else {
                val n = idx - 16
                if (!isOpaqueOrVisited(opaqueBits, n)) {
                    setBit(visited, n)
                    queue[tail++] = n
                }
            }
            if (z == 15) {
                faceMask = faceMask or (1 shl FACE_SOUTH)
            } else {
                val n = idx + 16
                if (!isOpaqueOrVisited(opaqueBits, n)) {
                    setBit(visited, n)
                    queue[tail++] = n
                }
            }
            if (y == 0) {
                faceMask = faceMask or (1 shl FACE_DOWN)
            } else {
                val n = idx - 256
                if (!isOpaqueOrVisited(opaqueBits, n)) {
                    setBit(visited, n)
                    queue[tail++] = n
                }
            }
            if (y == 15) {
                faceMask = faceMask or (1 shl FACE_UP)
            } else {
                val n = idx + 256
                if (!isOpaqueOrVisited(opaqueBits, n)) {
                    setBit(visited, n)
                    queue[tail++] = n
                }
            }
        }

        return faceMask
    }

    private fun isOpaqueOrVisited(opaqueBits: LongArray, idx: Int): Boolean {
        val word = idx ushr 6
        val bit = 1L shl (idx and 63)
        return ((opaqueBits[word] or visited[word]) and bit) != 0L
    }

    private fun addComponentFaces(currentBits: Long, faceMask: Int): Long {
        if (faceMask == 0)
            return currentBits
        var bits = currentBits
        var remaining = faceMask
        val maskLong = faceMask.toLong()
        while (remaining != 0) {
            val face = Integer.numberOfTrailingZeros(remaining)
            remaining = remaining and (remaining - 1)
            bits = bits or (maskLong shl (face * 6))
        }
        return bits
    }

}

internal class SectionOcclusionData(
    var opaqueCount: Int,
    var opaqueBits: LongArray?,
    var visibility: SectionVisibility
) {

    fun setOpaque(localIdx: Int, opaque: Boolean): Boolean {
        if (opaqueCount == SECTION_VOLUME) {
            if (opaque)
                return false
            val bits = LongArray(64) { -1L }
            clearBit(bits, localIdx)
            opaqueBits = bits
            opaqueCount = SECTION_VOLUME - 1
            return true
        }

        val bits = opaqueBits ?: LongArray(64).also { opaqueBits = it }
        val wasOpaque = isBitSet(bits, localIdx)
        if (wasOpaque == opaque)
            return false

        if (opaque) {
            setBit(bits, localIdx)
            opaqueCount++
            if (opaqueCount == SECTION_VOLUME) {
                opaqueBits = null
            }
        } else {
            clearBit(bits, localIdx)
            opaqueCount--
            if (opaqueCount == 0) {
                opaqueBits = null
            }
        }
        return true
    }

}

internal class ChunkSectionSnapshot(
    val sectionY: Int,
    val opaqueCount: Int,
    val opaqueBits: LongArray?
)

internal class ChunkOcclusionSnapshot(
    val chunkX: Int,
    val chunkZ: Int,
    val minSectionY: Int,
    val maxSectionY: Int,
    val sections: List<ChunkSectionSnapshot>
)

internal fun captureChunkOcclusionSnapshot(
    chunk: LevelChunk,
    isOpaqueOccluder: (BlockState) -> Boolean
): ChunkOcclusionSnapshot {
    val sections = chunk.sections
    val minSectionY = chunk.minSectionY
    val maxSectionY = minSectionY + sections.size - 1
    val captured = ArrayList<ChunkSectionSnapshot>()

    for (sectionIndex in sections.indices) {
        val section = sections[sectionIndex]
        if (section.hasOnlyAir())
            continue
        if (!section.maybeHas(isOpaqueOccluder))
            continue

        val sectionY = chunk.getSectionYFromSectionIndex(sectionIndex)
        if (!section.maybeHas { !isOpaqueOccluder(it) }) {
            captured += ChunkSectionSnapshot(sectionY, SECTION_VOLUME, null)
            continue
        }

        val bits = LongArray(64)
        var opaqueCount = 0
        for (y in 0..<16) {
            val yBase = y shl 8
            for (z in 0..<16) {
                val yzBase = yBase or (z shl 4)
                for (x in 0..<16) {
                    if (isOpaqueOccluder(section.getBlockState(x, y, z))) {
                        setBit(bits, yzBase or x)
                        opaqueCount++
                    }
                }
            }
        }

        if (opaqueCount == SECTION_VOLUME) {
            captured += ChunkSectionSnapshot(sectionY, SECTION_VOLUME, null)
        } else if (opaqueCount > 0) {
            captured += ChunkSectionSnapshot(sectionY, opaqueCount, bits)
        }
    }

    return ChunkOcclusionSnapshot(chunk.pos.x, chunk.pos.z, minSectionY, maxSectionY, captured)
}

/**
 * Single-threaded per-world index of 16x16x16 section occlusion bitmasks and visibility graphs.
 * Owned exclusively by the world's [PacketEntityManager] worker thread.
 */
internal class SectionOcclusionIndex {

    private val solver = SectionVisibilitySolver()
    private val sections = HashMap<TrackingCell, SectionOcclusionData>()
    private val chunkBounds = HashMap<Long, Long>() // packChunkKey(cx, cz) -> packRange(minSectionY, maxSectionY)

    val trackedSectionCount: Int
        get() = sections.size

    val opaqueSectionCount: Int
        get() = sections.values.count { it.opaqueCount >= SECTION_VOLUME }

    val mixedSectionCount: Int
        get() = sections.values.count { it.opaqueCount in 1..<SECTION_VOLUME }

    fun getVisibility(cell: TrackingCell): SectionVisibility =
        sections[cell]?.visibility ?: SectionVisibility.ALL_VISIBLE

    fun computeStartExitFaces(
        section: TrackingCell,
        eyeBlockX: Int,
        eyeBlockY: Int,
        eyeBlockZ: Int,
        feetBlockX: Int,
        feetBlockY: Int,
        feetBlockZ: Int
    ): Int {
        val data = sections[section] ?: return ALL_FACES_MASK
        if (data.visibility == SectionVisibility.ALL_VISIBLE)
            return ALL_FACES_MASK
        val bits = data.opaqueBits ?: return 0

        var mask = 0
        var anyNonOpaque = false

        if ((eyeBlockX shr 4) == section.x && (eyeBlockY shr 4) == section.y && (eyeBlockZ shr 4) == section.z) {
            val eyeFaces = solver.computeReachableFaces(bits, eyeBlockX and 15, eyeBlockY and 15, eyeBlockZ and 15)
            if (eyeFaces >= 0) {
                mask = mask or eyeFaces
                anyNonOpaque = true
            }
        }

        if ((feetBlockX shr 4) == section.x && (feetBlockY shr 4) == section.y && (feetBlockZ shr 4) == section.z) {
            if (feetBlockX != eyeBlockX || feetBlockY != eyeBlockY || feetBlockZ != eyeBlockZ) {
                val feetFaces =
                    solver.computeReachableFaces(bits, feetBlockX and 15, feetBlockY and 15, feetBlockZ and 15)
                if (feetFaces >= 0) {
                    mask = mask or feetFaces
                    anyNonOpaque = true
                }
            }
        }

        // If both eye and feet are inside opaque blocks (e.g. suffocating / clipping), fall back to all open faces
        return if (anyNonOpaque) mask else data.visibility.openFaceMask()
    }

    fun applyChunkSnapshot(
        snapshot: ChunkOcclusionSnapshot,
        dirtyVisibilitySectionsOut: MutableSet<TrackingCell>
    ) {
        val chunkKey = packChunkKey(snapshot.chunkX, snapshot.chunkZ)
        val previousBounds = chunkBounds.put(chunkKey, packSectionRange(snapshot.minSectionY, snapshot.maxSectionY))

        val incomingByY = HashMap<Int, ChunkSectionSnapshot>(snapshot.sections.size * 2)
        for (section in snapshot.sections) {
            incomingByY[section.sectionY] = section
        }

        val minY = if (previousBounds != null) minOf(
            unpackMinY(previousBounds),
            snapshot.minSectionY
        ) else snapshot.minSectionY
        val maxY = if (previousBounds != null) maxOf(
            unpackMaxY(previousBounds),
            snapshot.maxSectionY
        ) else snapshot.maxSectionY

        for (sectionY in minY..maxY) {
            val cell = TrackingCell(snapshot.chunkX, sectionY, snapshot.chunkZ)
            val incoming = incomingByY[sectionY]
            val oldVisibility = sections[cell]?.visibility ?: SectionVisibility.ALL_VISIBLE

            if (incoming == null) {
                sections.remove(cell)
                if (oldVisibility != SectionVisibility.ALL_VISIBLE)
                    dirtyVisibilitySectionsOut += cell
            } else {
                val newVisibility = when {
                    incoming.opaqueCount >= SECTION_VOLUME -> SectionVisibility.ALL_OPAQUE
                    incoming.opaqueBits != null -> solver.computeVisibility(incoming.opaqueBits, incoming.opaqueCount)
                    else -> SectionVisibility.ALL_VISIBLE
                }
                sections[cell] = SectionOcclusionData(incoming.opaqueCount, incoming.opaqueBits, newVisibility)
                if (newVisibility != oldVisibility)
                    dirtyVisibilitySectionsOut += cell
            }
        }
    }

    fun unloadChunk(
        chunkX: Int,
        chunkZ: Int,
        dirtyVisibilitySectionsOut: MutableSet<TrackingCell>
    ) {
        val bounds = chunkBounds.remove(packChunkKey(chunkX, chunkZ)) ?: return
        val minY = unpackMinY(bounds)
        val maxY = unpackMaxY(bounds)
        for (sectionY in minY..maxY) {
            val cell = TrackingCell(chunkX, sectionY, chunkZ)
            val removed = sections.remove(cell)
            if (removed != null && removed.visibility != SectionVisibility.ALL_VISIBLE) {
                dirtyVisibilitySectionsOut += cell
            }
        }
    }

    fun applyBlockChange(
        x: Int,
        y: Int,
        z: Int,
        opaque: Boolean,
        touchedSectionsOut: MutableSet<TrackingCell>
    ) {
        val cell = TrackingCell(x shr 4, y shr 4, z shr 4)
        val localIdx = localIndex(x and 15, y and 15, z and 15)

        val existing = sections[cell]
        if (existing == null) {
            if (!opaque)
                return
            val bits = LongArray(64)
            setBit(bits, localIdx)
            sections[cell] = SectionOcclusionData(1, bits, SectionVisibility.ALL_VISIBLE)
            recordChunkSectionY(cell.x, cell.z, cell.y)
            touchedSectionsOut += cell
            return
        }

        if (existing.setOpaque(localIdx, opaque)) {
            touchedSectionsOut += cell
        }
    }

    fun recomputeTouchedSections(
        touchedSections: Set<TrackingCell>,
        dirtyVisibilitySectionsOut: MutableSet<TrackingCell>
    ) {
        for (cell in touchedSections) {
            val data = sections[cell] ?: continue
            if (data.opaqueCount == 0) {
                sections.remove(cell)
                if (data.visibility != SectionVisibility.ALL_VISIBLE)
                    dirtyVisibilitySectionsOut += cell
                continue
            }
            val oldVis = data.visibility
            val newVis = when {
                data.opaqueCount >= SECTION_VOLUME -> SectionVisibility.ALL_OPAQUE
                data.opaqueBits != null -> solver.computeVisibility(data.opaqueBits!!, data.opaqueCount)
                else -> SectionVisibility.ALL_VISIBLE
            }
            data.visibility = newVis
            if (newVis != oldVis)
                dirtyVisibilitySectionsOut += cell
        }
    }

    fun clear() {
        sections.clear()
        chunkBounds.clear()
    }

    private fun recordChunkSectionY(chunkX: Int, chunkZ: Int, sectionY: Int) {
        val key = packChunkKey(chunkX, chunkZ)
        val existing = chunkBounds[key]
        if (existing == null) {
            chunkBounds[key] = packSectionRange(sectionY, sectionY)
        } else {
            val minY = minOf(unpackMinY(existing), sectionY)
            val maxY = maxOf(unpackMaxY(existing), sectionY)
            chunkBounds[key] = packSectionRange(minY, maxY)
        }
    }

}

/**
 * Monotonic DAG breadth-first traversal over [SectionOcclusionIndex] computing all sections visible
 * from a player's camera section within a given section range.
 *
 * Because straight lines of sight never step in both `+axis` and `-axis` directions, every reachable
 * section at offset `(dx, dy, dz)` has exact Manhattan depth `|dx| + |dy| + |dz|`. Thus FIFO BFS
 * visits levels strictly in order and accumulates all incoming entry faces for a section before that
 * section is dequeued, visiting each section at most once.
 */
internal class SectionOcclusionCuller {

    private var entryMasks = ByteArray(0)
    private var queue = IntArray(0)

    fun computeVisibleSections(
        index: SectionOcclusionIndex,
        center: TrackingCell,
        range: Int,
        startExitFaceMask: Int,
        alwaysVisibleRadius: Int = 0
    ): HashSet<TrackingCell> {
        val visible = HashSet<TrackingCell>()
        visible += center
        if (range <= 0)
            return visible

        val size = range * 2 + 1
        val totalCells = size * size * size
        if (entryMasks.size < totalCells) {
            entryMasks = ByteArray(totalCells)
            queue = IntArray(totalCells)
        } else {
            entryMasks.fill(0, 0, totalCells)
        }

        var head = 0
        var tail = 0

        var seedDirs = startExitFaceMask and ALL_FACES_MASK
        while (seedDirs != 0) {
            val dir = Integer.numberOfTrailingZeros(seedDirs)
            seedDirs = seedDirs and (seedDirs - 1)

            val ndx = FACE_DX[dir]
            val ndy = FACE_DY[dir]
            val ndz = FACE_DZ[dir]
            val nCell = TrackingCell(center.x + ndx, center.y + ndy, center.z + ndz)
            val enterFace = dir xor 1
            if (!index.getVisibility(nCell).isFaceOpen(enterFace))
                continue

            val nFlat = ((ndy + range) * size + (ndz + range)) * size + (ndx + range)
            entryMasks[nFlat] = (1 shl enterFace).toByte()
            queue[tail++] = nFlat
            visible += nCell
        }

        val sizeSq = size * size
        while (head < tail) {
            val curFlat = queue[head++]
            val ly = curFlat / sizeSq
            val rem = curFlat - ly * sizeSq
            val lz = rem / size
            val lx = rem - lz * size

            val dx = lx - range
            val dy = ly - range
            val dz = lz - range

            val curCell = TrackingCell(center.x + dx, center.y + dy, center.z + dz)
            val curVis = index.getVisibility(curCell)
            val exitMask = curVis.exitMaskFrom(entryMasks[curFlat].toInt())
            if (exitMask == 0)
                continue

            var allowed = 0
            if (dy <= 0) allowed = allowed or (1 shl FACE_DOWN)
            if (dy >= 0) allowed = allowed or (1 shl FACE_UP)
            if (dz <= 0) allowed = allowed or (1 shl FACE_NORTH)
            if (dz >= 0) allowed = allowed or (1 shl FACE_SOUTH)
            if (dx <= 0) allowed = allowed or (1 shl FACE_WEST)
            if (dx >= 0) allowed = allowed or (1 shl FACE_EAST)

            var dirs = exitMask and allowed
            while (dirs != 0) {
                val dir = Integer.numberOfTrailingZeros(dirs)
                dirs = dirs and (dirs - 1)

                val ndx = dx + FACE_DX[dir]
                val ndy = dy + FACE_DY[dir]
                val ndz = dz + FACE_DZ[dir]
                if (abs(ndx) > range || abs(ndy) > range || abs(ndz) > range)
                    continue

                val nCell = TrackingCell(center.x + ndx, center.y + ndy, center.z + ndz)
                val enterFace = dir xor 1
                if (!index.getVisibility(nCell).isFaceOpen(enterFace))
                    continue

                val nFlat = ((ndy + range) * size + (ndz + range)) * size + (ndx + range)
                val prevMask = entryMasks[nFlat].toInt() and ALL_FACES_MASK
                val newMask = prevMask or (1 shl enterFace)
                if (prevMask == 0) {
                    visible += nCell
                    queue[tail++] = nFlat
                }
                entryMasks[nFlat] = newMask.toByte()
            }
        }

        if (alwaysVisibleRadius > 0) {
            val r = minOf(alwaysVisibleRadius, range)
            for (dx in -r..r) {
                for (dy in -r..r) {
                    for (dz in -r..r) {
                        visible += TrackingCell(center.x + dx, center.y + dy, center.z + dz)
                    }
                }
            }
        }

        return visible
    }

}

internal fun localIndex(x: Int, y: Int, z: Int): Int =
    (y shl 8) or (z shl 4) or x

private fun isBitSet(bits: LongArray, idx: Int): Boolean =
    (bits[idx ushr 6] and (1L shl (idx and 63))) != 0L

private fun setBit(bits: LongArray, idx: Int) {
    bits[idx ushr 6] = bits[idx ushr 6] or (1L shl (idx and 63))
}

private fun clearBit(bits: LongArray, idx: Int) {
    bits[idx ushr 6] = bits[idx ushr 6] and (1L shl (idx and 63)).inv()
}

private fun packChunkKey(chunkX: Int, chunkZ: Int): Long =
    (chunkX.toLong() shl 32) or (chunkZ.toLong() and 0xFFFFFFFFL)

private fun packSectionRange(minY: Int, maxY: Int): Long =
    (minY.toLong() shl 32) or (maxY.toLong() and 0xFFFFFFFFL)

private fun unpackMinY(packed: Long): Int =
    (packed shr 32).toInt()

private fun unpackMaxY(packed: Long): Int =
    packed.toInt()
