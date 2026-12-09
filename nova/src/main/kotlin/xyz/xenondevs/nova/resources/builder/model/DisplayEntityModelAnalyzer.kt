package xyz.xenondevs.nova.resources.builder.model

import org.joml.Matrix4d
import org.joml.Matrix4dc
import org.joml.Vector3d
import xyz.xenondevs.commons.collections.enumMap
import xyz.xenondevs.nova.resources.ResourcePath
import xyz.xenondevs.nova.resources.ResourceType
import xyz.xenondevs.nova.resources.builder.ResourcePackBuilder
import xyz.xenondevs.nova.resources.builder.model.Model.Direction
import xyz.xenondevs.nova.resources.builder.model.Model.Element
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min

private const val BOUNDS_EPS = 1e-3
private const val GEOM_EPS = 1e-5
private const val CULLING_BOUNDS_PADDING = 0.05
private const val MIN_CULLING_SIZE = 0.05f

/**
 * Pack-time geometric bounds computed for a display-entity model in block-local coordinates.
 *
 * @param withinUnitBlock Whether every transformed vertex lies inside `[0, 1]^3`.
 * @param cullingWidth Minecraft `Display` culling bounding box width (`0f` disables client culling).
 * @param cullingHeight Minecraft `Display` culling bounding box height (`0f` disables client culling).
 */
internal data class DisplayModelBounds(
    val withinUnitBlock: Boolean,
    val cullingWidth: Float,
    val cullingHeight: Float
)

/**
 * Pack-time geometry and opacity analyzer for display-entity-backed block models.
 */
internal object DisplayEntityModelAnalyzer {

    /**
     * Creates a cached texture opacity resolver backed by [builder]'s extracted and vanilla assets.
     */
    fun createOpacityResolver(builder: ResourcePackBuilder): (ResourcePath<ResourceType.Texture>) -> TextureOpacity {
        val opacityCache = HashMap<ResourcePath<ResourceType.Texture>, TextureOpacity>()
        return { path ->
            opacityCache.getOrPut(path) {
                val file = builder.findOrNull(path) ?: return@getOrPut TextureOpacity.Unknown
                val siblingMeta = file.resolveSibling("${file.fileName}.mcmeta")
                val customMeta = builder.resolve("${path.filePath}.mcmeta")
                val isAnimated = PngOpacityAnalyzer.isAnimatedMeta(siblingMeta) ||
                        (customMeta != siblingMeta && PngOpacityAnalyzer.isAnimatedMeta(customMeta))
                PngOpacityAnalyzer.analyze(file, isAnimated)
            }
        }
    }

    /**
     * Computes exact transformed bounds and client culling dimensions for a single display-entity model.
     */
    fun computeBounds(
        model: Model,
        transform: Matrix4dc,
        getModel: (ResourcePath<ResourceType.Model>) -> Model?
    ): DisplayModelBounds = computeBounds(listOf(model to transform), getModel)

    /**
     * Computes exact union transformed bounds and client culling dimensions for one or more display-entity models.
     *
     * Because Minecraft's `Display.updateCulling()` anchors the culling AABB at `[entityY, entityY + height]`
     * and Nova spawns stationary block display entities at bottom-center `(bx + 0.5, by, bz + 0.5)`,
     * any model protruding below `y = 0` returns `(0f, 0f)` so the client keeps `noCulling = true`
     * instead of clipping the bottom portion.
     */
    fun computeBounds(
        entries: Collection<Pair<Model, Matrix4dc>>,
        getModel: (ResourcePath<ResourceType.Model>) -> Model?
    ): DisplayModelBounds {
        if (entries.isEmpty())
            return DisplayModelBounds(
                withinUnitBlock = true,
                cullingWidth = MIN_CULLING_SIZE,
                cullingHeight = MIN_CULLING_SIZE
            )

        var minX = Double.POSITIVE_INFINITY
        var minY = Double.POSITIVE_INFINITY
        var minZ = Double.POSITIVE_INFINITY
        var maxX = Double.NEGATIVE_INFINITY
        var maxY = Double.NEGATIVE_INFINITY
        var maxZ = Double.NEGATIVE_INFINITY
        var hasGeometry = false

        val corner = Vector3d()
        val elemMatrix = Matrix4d()
        val worldOffset = Matrix4d()

        for ([model, transform] in entries) {
            val resolved = resolveElementsAndTextures(model, getModel)
                ?: return DisplayModelBounds(withinUnitBlock = false, cullingWidth = 0f, cullingHeight = 0f)
            val elements = resolved.elements
            if (elements.isEmpty())
                continue

            // ItemDisplayRenderer applies a built-in 180-degree Y rotation before rendering item models.
            worldOffset.set(transform).rotateY(Math.PI)
            if (!isFiniteMatrix(worldOffset))
                return DisplayModelBounds(withinUnitBlock = false, cullingWidth = 0f, cullingHeight = 0f)

            for (element in elements) {
                val fx = element.from.x()
                val fy = element.from.y()
                val fz = element.from.z()
                val tx = element.to.x()
                val ty = element.to.y()
                val tz = element.to.z()
                if (!fx.isFinite() || !fy.isFinite() || !fz.isFinite() ||
                    !tx.isFinite() || !ty.isFinite() || !tz.isFinite()
                ) return DisplayModelBounds(withinUnitBlock = false, cullingWidth = 0f, cullingHeight = 0f)

                val hasElementRotation = buildElementRotationMatrix(element.rotation, elemMatrix)
                    ?: return DisplayModelBounds(withinUnitBlock = false, cullingWidth = 0f, cullingHeight = 0f)

                val xs = doubleArrayOf(fx, tx)
                val ys = doubleArrayOf(fy, ty)
                val zs = doubleArrayOf(fz, tz)
                for (x in xs) for (y in ys) for (z in zs) {
                    corner.set(x, y, z)
                    if (hasElementRotation) {
                        elemMatrix.transformPosition(corner)
                    }
                    corner.set(
                        (corner.x - 8.0) / 16.0,
                        (corner.y - 8.0) / 16.0,
                        (corner.z - 8.0) / 16.0
                    )
                    worldOffset.transformPosition(corner)
                    if (!corner.x.isFinite() || !corner.y.isFinite() || !corner.z.isFinite())
                        return DisplayModelBounds(withinUnitBlock = false, cullingWidth = 0f, cullingHeight = 0f)

                    if (corner.x < minX) minX = corner.x
                    if (corner.y < minY) minY = corner.y
                    if (corner.z < minZ) minZ = corner.z
                    if (corner.x > maxX) maxX = corner.x
                    if (corner.y > maxY) maxY = corner.y
                    if (corner.z > maxZ) maxZ = corner.z
                    hasGeometry = true
                }
            }
        }

        if (!hasGeometry)
            return DisplayModelBounds(
                withinUnitBlock = true,
                cullingWidth = MIN_CULLING_SIZE,
                cullingHeight = MIN_CULLING_SIZE
            )

        val limit = 0.5 + BOUNDS_EPS
        val withinUnitBlock = minX >= -limit && maxX <= limit &&
                minY >= -limit && maxY <= limit &&
                minZ >= -limit && maxZ <= limit

        val localMinY = minY + 0.5
        val localMaxY = maxY + 0.5
        if (localMinY < -BOUNDS_EPS) {
            return DisplayModelBounds(withinUnitBlock = withinUnitBlock, cullingWidth = 0f, cullingHeight = 0f)
        }

        val maxHalfXZ = maxOf(abs(minX), abs(maxX), abs(minZ), abs(maxZ))
        val cullingWidth = max(2.0 * maxHalfXZ + CULLING_BOUNDS_PADDING, MIN_CULLING_SIZE.toDouble()).toFloat()
        val cullingHeight = max(localMaxY + CULLING_BOUNDS_PADDING, MIN_CULLING_SIZE.toDouble()).toFloat()
        return DisplayModelBounds(withinUnitBlock, cullingWidth, cullingHeight)
    }

    /**
     * Conservatively checks whether the combined display-entity [entries] completely cover all 6 outer faces
     * of the unit cube `[0, 1]^3` with provably 100% opaque texels.
     */
    fun isOpaqueFullCube(
        entries: List<Pair<Model, Matrix4dc>>,
        getModel: (ResourcePath<ResourceType.Model>) -> Model?,
        resolveOpacity: (ResourcePath<ResourceType.Texture>) -> TextureOpacity
    ): Boolean {
        if (entries.isEmpty())
            return false

        val coveredRects = enumMap<Direction, ArrayList<Rect2d>>()
        val worldOffset = Matrix4d()
        val p1 = Vector3d()
        val p2 = Vector3d()

        for ([model, transform] in entries) {
            worldOffset.set(transform).rotateY(Math.PI)
            val dirMap = extractAxisDirectionMap(worldOffset) ?: continue
            val resolved = resolveElementsAndTextures(model, getModel) ?: continue
            if (resolved.elements.isEmpty())
                continue

            for (element in resolved.elements) {
                val fx = element.from.x()
                val fy = element.from.y()
                val fz = element.from.z()
                val tx = element.to.x()
                val ty = element.to.y()
                val tz = element.to.z()
                if (!fx.isFinite() || !fy.isFinite() || !fz.isFinite() ||
                    !tx.isFinite() || !ty.isFinite() || !tz.isFinite()
                ) continue
                if (fx > tx + GEOM_EPS || fy > ty + GEOM_EPS || fz > tz + GEOM_EPS)
                    continue

                val rot = element.rotation
                if (rot != null && (
                            !rot.x.isFinite() || !rot.y.isFinite() || !rot.z.isFinite() ||
                                    abs(rot.x) > GEOM_EPS || abs(rot.y) > GEOM_EPS || abs(rot.z) > GEOM_EPS
                            )
                ) continue

                p1.set((fx - 8.0) / 16.0, (fy - 8.0) / 16.0, (fz - 8.0) / 16.0)
                p2.set((tx - 8.0) / 16.0, (ty - 8.0) / 16.0, (tz - 8.0) / 16.0)
                worldOffset.transformPosition(p1)
                worldOffset.transformPosition(p2)

                val bx1 = min(p1.x, p2.x) + 0.5
                val by1 = min(p1.y, p2.y) + 0.5
                val bz1 = min(p1.z, p2.z) + 0.5
                val bx2 = max(p1.x, p2.x) + 0.5
                val by2 = max(p1.y, p2.y) + 0.5
                val bz2 = max(p1.z, p2.z) + 0.5

                for ([localDir, face] in element.faces) {
                    val worldDir = dirMap[localDir] ?: continue
                    val onBoundary: Boolean
                    val rawU1: Double
                    val rawU2: Double
                    val rawV1: Double
                    val rawV2: Double
                    when (worldDir) {
                        Direction.WEST -> {
                            onBoundary = abs(bx1) <= BOUNDS_EPS
                            rawU1 = bz1; rawU2 = bz2; rawV1 = by1; rawV2 = by2
                        }

                        Direction.EAST -> {
                            onBoundary = abs(bx2 - 1.0) <= BOUNDS_EPS
                            rawU1 = bz1; rawU2 = bz2; rawV1 = by1; rawV2 = by2
                        }

                        Direction.DOWN -> {
                            onBoundary = abs(by1) <= BOUNDS_EPS
                            rawU1 = bx1; rawU2 = bx2; rawV1 = bz1; rawV2 = bz2
                        }

                        Direction.UP -> {
                            onBoundary = abs(by2 - 1.0) <= BOUNDS_EPS
                            rawU1 = bx1; rawU2 = bx2; rawV1 = bz1; rawV2 = bz2
                        }

                        Direction.NORTH -> {
                            onBoundary = abs(bz1) <= BOUNDS_EPS
                            rawU1 = bx1; rawU2 = bx2; rawV1 = by1; rawV2 = by2
                        }

                        Direction.SOUTH -> {
                            onBoundary = abs(bz2 - 1.0) <= BOUNDS_EPS
                            rawU1 = bx1; rawU2 = bx2; rawV1 = by1; rawV2 = by2
                        }
                    }
                    if (!onBoundary)
                        continue

                    val u1 = rawU1.coerceIn(0.0, 1.0)
                    val u2 = rawU2.coerceIn(0.0, 1.0)
                    val v1 = rawV1.coerceIn(0.0, 1.0)
                    val v2 = rawV2.coerceIn(0.0, 1.0)
                    if (u2 - u1 <= GEOM_EPS || v2 - v1 <= GEOM_EPS)
                        continue

                    if (!isFaceOpaque(element, localDir, face, resolved.textures, resolveOpacity))
                        continue

                    coveredRects.getOrPut(worldDir, ::ArrayList) += Rect2d(u1, v1, u2, v2)
                }
            }
        }

        return Direction.entries.all { dir ->
            val rects = coveredRects[dir] ?: return@all false
            coversUnitSquare(rects)
        }
    }

    private fun isFaceOpaque(
        element: Element,
        direction: Direction,
        face: Element.Face,
        textures: Map<String, Model.Texture>,
        resolveOpacity: (ResourcePath<ResourceType.Texture>) -> TextureOpacity
    ): Boolean {
        val effectiveUv = face.uv ?: ModelFaceCuller.defaultFaceUv(element, direction)
        val sprite = if (face.texture.startsWith('#')) {
            val resolved = ModelFaceCuller.resolveTexture(face.texture, textures) ?: return false
            if (resolved.forceTranslucent)
                return false
            resolved.sprite
        } else {
            face.texture
        }
        if (!ResourcePath.isValid(sprite))
            return false
        val path = ResourcePath.of(ResourceType.Texture, sprite, "minecraft")
        return resolveOpacity(path).isUvOpaque(effectiveUv)
    }

    private fun resolveElementsAndTextures(
        root: Model,
        getModel: (ResourcePath<ResourceType.Model>) -> Model?
    ): ResolvedModel? {
        val chain = ArrayList<Model>()
        val visited = HashSet<ResourcePath<ResourceType.Model>>()
        chain += root
        var nextParent = root.parent
        while (nextParent != null) {
            if (!visited.add(nextParent))
                return null
            val parentModel = getModel(nextParent) ?: return null
            chain += parentModel
            nextParent = parentModel.parent
        }

        var elements: List<Element>? = null
        val textures = HashMap<String, Model.Texture>()
        for (i in chain.lastIndex downTo 0) {
            val current = chain[i]
            textures.putAll(current.textures)
            if (current.elements != null) {
                elements = current.elements
            }
        }

        return elements?.let { ResolvedModel(it, textures) }
    }

    /**
     * Populates [out] with the element's local rotation transform around `rot.origin`.
     * Returns `false` if no rotation is needed, `true` if [out] was populated, or `null` if
     * the rotation cannot be safely bounded (non-finite or unsupported multi-axis rescale).
     */
    private fun buildElementRotationMatrix(rot: Element.Rotation?, out: Matrix4d): Boolean? {
        if (rot == null)
            return false
        if (!rot.x.isFinite() || !rot.y.isFinite() || !rot.z.isFinite() ||
            !rot.origin.x().isFinite() || !rot.origin.y().isFinite() || !rot.origin.z().isFinite()
        ) return null

        val hasX = abs(rot.x) > GEOM_EPS
        val hasY = abs(rot.y) > GEOM_EPS
        val hasZ = abs(rot.z) > GEOM_EPS
        if (!hasX && !hasY && !hasZ)
            return false

        var scaleX = 1.0
        var scaleY = 1.0
        var scaleZ = 1.0
        if (rot.rescale) {
            val activeAxes = (if (hasX) 1 else 0) + (if (hasY) 1 else 0) + (if (hasZ) 1 else 0)
            if (activeAxes != 1)
                return null
            val angleDeg = when {
                hasX -> rot.x
                hasY -> rot.y
                else -> rot.z
            }
            val cosAngle = abs(cos(Math.toRadians(angleDeg)))
            if (cosAngle < 1e-3)
                return null
            val factor = 1.0 / cosAngle
            when {
                hasX -> {
                    scaleY = factor; scaleZ = factor
                }

                hasY -> {
                    scaleX = factor; scaleZ = factor
                }

                else -> {
                    scaleX = factor; scaleY = factor
                }
            }
        }

        val ox = rot.origin.x()
        val oy = rot.origin.y()
        val oz = rot.origin.z()
        // Minecraft applies element Euler rotations in X -> Y -> Z order around origin.
        out.identity()
            .translate(ox, oy, oz)
            .rotateZ(Math.toRadians(rot.z))
            .rotateY(Math.toRadians(rot.y))
            .rotateX(Math.toRadians(rot.x))
            .scale(scaleX, scaleY, scaleZ)
            .translate(-ox, -oy, -oz)
        return true
    }

    /**
     * Checks whether [matrix] is an orientation-preserving affine transform whose linear part
     * maps each cardinal axis to a cardinal axis (90-degree rotations and positive axis-aligned scales),
     * and returns the resulting mapping from local [Direction] to world [Direction].
     */
    private fun extractAxisDirectionMap(matrix: Matrix4dc): Map<Direction, Direction>? {
        if (!isFiniteMatrix(matrix))
            return null
        if (abs(matrix.m03()) > GEOM_EPS || abs(matrix.m13()) > GEOM_EPS ||
            abs(matrix.m23()) > GEOM_EPS || abs(matrix.m33() - 1.0) > GEOM_EPS
        ) return null

        val vx = matrix.transformDirection(Vector3d(1.0, 0.0, 0.0))
        val vy = matrix.transformDirection(Vector3d(0.0, 1.0, 0.0))
        val vz = matrix.transformDirection(Vector3d(0.0, 0.0, 1.0))

        // Require positive orientation so outer faces do not turn inside-out.
        val det = Vector3d(vx).cross(vy).dot(vz)
        if (!det.isFinite() || det <= GEOM_EPS)
            return null

        val eastWorld = cardinalDirectionOf(vx) ?: return null
        val upWorld = cardinalDirectionOf(vy) ?: return null
        val southWorld = cardinalDirectionOf(vz) ?: return null
        if (eastWorld.axis == upWorld.axis || eastWorld.axis == southWorld.axis || upWorld.axis == southWorld.axis)
            return null

        return enumMap<Direction, Direction>().apply {
            this[Direction.EAST] = eastWorld
            this[Direction.WEST] = eastWorld.opposite
            this[Direction.UP] = upWorld
            this[Direction.DOWN] = upWorld.opposite
            this[Direction.SOUTH] = southWorld
            this[Direction.NORTH] = southWorld.opposite
        }
    }

    private fun cardinalDirectionOf(v: Vector3d): Direction? {
        val ax = abs(v.x)
        val ay = abs(v.y)
        val az = abs(v.z)
        return when {
            ax > GEOM_EPS && ay <= GEOM_EPS && az <= GEOM_EPS -> if (v.x > 0.0) Direction.EAST else Direction.WEST
            ay > GEOM_EPS && ax <= GEOM_EPS && az <= GEOM_EPS -> if (v.y > 0.0) Direction.UP else Direction.DOWN
            az > GEOM_EPS && ax <= GEOM_EPS && ay <= GEOM_EPS -> if (v.z > 0.0) Direction.SOUTH else Direction.NORTH
            else -> null
        }
    }

    private fun coversUnitSquare(rects: List<Rect2d>): Boolean {
        if (rects.isEmpty())
            return false
        if (rects.any { it.u1 <= BOUNDS_EPS && it.u2 >= 1.0 - BOUNDS_EPS && it.v1 <= BOUNDS_EPS && it.v2 >= 1.0 - BOUNDS_EPS })
            return true

        val us = collectSortedCoords(rects.size * 2 + 2) { add ->
            add(0.0)
            add(1.0)
            for (r in rects) {
                add(r.u1)
                add(r.u2)
            }
        }
        val vs = collectSortedCoords(rects.size * 2 + 2) { add ->
            add(0.0)
            add(1.0)
            for (r in rects) {
                add(r.v1)
                add(r.v2)
            }
        }

        for (i in 0..<(us.size - 1)) {
            val mu = (us[i] + us[i + 1]) * 0.5
            for (j in 0..<(vs.size - 1)) {
                val mv = (vs[j] + vs[j + 1]) * 0.5
                var covered = false
                for (r in rects) {
                    if (mu >= r.u1 - GEOM_EPS && mu <= r.u2 + GEOM_EPS &&
                        mv >= r.v1 - GEOM_EPS && mv <= r.v2 + GEOM_EPS
                    ) {
                        covered = true
                        break
                    }
                }
                if (!covered)
                    return false
            }
        }
        return true
    }

    private inline fun collectSortedCoords(capacity: Int, populate: ((Double) -> Unit) -> Unit): DoubleArray {
        val raw = DoubleArray(capacity)
        var count = 0
        populate { v -> raw[count++] = v }
        raw.sort(0, count)
        val unique = DoubleArray(count)
        var uniqueCount = 0
        for (i in 0..<count) {
            val value = raw[i]
            if (uniqueCount == 0 || value - unique[uniqueCount - 1] > GEOM_EPS) {
                unique[uniqueCount++] = value
            }
        }
        return unique.copyOf(uniqueCount)
    }

    private fun isFiniteMatrix(m: Matrix4dc): Boolean =
        m.m00().isFinite() && m.m01().isFinite() && m.m02().isFinite() && m.m03().isFinite() &&
                m.m10().isFinite() && m.m11().isFinite() && m.m12().isFinite() && m.m13().isFinite() &&
                m.m20().isFinite() && m.m21().isFinite() && m.m22().isFinite() && m.m23().isFinite() &&
                m.m30().isFinite() && m.m31().isFinite() && m.m32().isFinite() && m.m33().isFinite()

    private class ResolvedModel(
        val elements: List<Element>,
        val textures: Map<String, Model.Texture>
    )

    private class Rect2d(
        val u1: Double,
        val v1: Double,
        val u2: Double,
        val v2: Double
    )

}

private val Direction.opposite: Direction
    get() = when (this) {
        Direction.NORTH -> Direction.SOUTH
        Direction.SOUTH -> Direction.NORTH
        Direction.EAST -> Direction.WEST
        Direction.WEST -> Direction.EAST
        Direction.UP -> Direction.DOWN
        Direction.DOWN -> Direction.UP
    }
