package xyz.xenondevs.nova.resources.builder.model

import org.joml.Vector4d
import org.joml.Vector4dc
import xyz.xenondevs.commons.collections.enumMap
import xyz.xenondevs.nova.resources.ResourcePath
import xyz.xenondevs.nova.resources.ResourceType
import xyz.xenondevs.nova.resources.builder.model.Model.Direction
import xyz.xenondevs.nova.resources.builder.model.Model.Element
import xyz.xenondevs.nova.resources.builder.model.Model.Element.Face
import kotlin.math.abs

private const val GEOM_EPS = 1e-5
private const val MAX_TEXTURE_INDIRECTION = 32

private const val SHIELD_UNCOMPUTED: Byte = 0
private const val SHIELD_OPAQUE: Byte = 1
private const val SHIELD_NOT_OPAQUE: Byte = -1

/**
 * Face-culling statistics accumulated across one or more models.
 */
internal data class ModelFaceCullStats(
    val modelsScanned: Int = 0,
    val modelsModified: Int = 0,
    val zeroAreaRemoved: Int = 0,
    val duplicateRemoved: Int = 0,
    val buriedRemoved: Int = 0,
    val emptyElementsRemoved: Int = 0
) {

    val totalFacesRemoved: Int
        get() = zeroAreaRemoved + duplicateRemoved + buriedRemoved

    val changed: Boolean
        get() = totalFacesRemoved > 0 || emptyElementsRemoved > 0

    operator fun plus(other: ModelFaceCullStats): ModelFaceCullStats = ModelFaceCullStats(
        modelsScanned = modelsScanned + other.modelsScanned,
        modelsModified = modelsModified + other.modelsModified,
        zeroAreaRemoved = zeroAreaRemoved + other.zeroAreaRemoved,
        duplicateRemoved = duplicateRemoved + other.duplicateRemoved,
        buriedRemoved = buriedRemoved + other.buriedRemoved,
        emptyElementsRemoved = emptyElementsRemoved + other.emptyElementsRemoved
    )

}

/**
 * Result of culling a single [Model].
 */
internal data class ModelFaceCullResult(
    val model: Model,
    val stats: ModelFaceCullStats
)

/**
 * Conservative pack-time face culler for Minecraft [Models][Model].
 *
 * Removes only provably invisible faces:
 * 1. **Zero-area faces**: faces whose element has zero extent along either face axis.
 * 2. **Exact duplicate coplanar faces**: axis-aligned non-inverted faces with identical geometry,
 *    UVs, texture, rotation, tint, cullface, shading override, and light emission.
 * 3. **Buried opaque faces**: axis-aligned non-inverted faces whose 2D footprint is completely covered
 *    on the outward side by another axis-aligned non-inverted element sealed by 5 provably opaque faces.
 */
internal object ModelFaceCuller {

    /**
     * Culls provably invisible faces from [model].
     *
     * @param model The model to optimize. Models with `elements == null` are returned unchanged.
     * @param textureContexts Merged texture maps for every model that renders [model]'s elements
     * (including [model] itself and any inheriting descendant models).
     * @param hasUnknownExternalChildren Whether external models outside the known set (e.g. vanilla models)
     * might inherit [model]'s elements with arbitrary texture overrides.
     * @param resolveOpacity Provider returning cached [TextureOpacity] for a resolved texture path.
     */
    fun cull(
        model: Model,
        textureContexts: List<Map<String, Model.Texture>>,
        hasUnknownExternalChildren: Boolean = false,
        resolveOpacity: (ResourcePath<ResourceType.Texture>) -> TextureOpacity
    ): ModelFaceCullResult {
        val elements = model.elements
            ?: return ModelFaceCullResult(model, ModelFaceCullStats())
        if (elements.isEmpty())
            return ModelFaceCullResult(model, ModelFaceCullStats(modelsScanned = 1))

        val canResolveDuplicateTexture = textureContexts.size == 1 && !hasUnknownExternalChildren
        val singleTextureMap = if (canResolveDuplicateTexture) textureContexts[0] else null

        val infos = Array(elements.size) { index -> ElementInfo.of(elements[index]) }
        val shieldCache = ByteArray(elements.size * 6)
        val seenDuplicates = if (elements.size > 1) ArrayList<DuplicateFaceEntry>() else null

        var zeroAreaRemoved = 0
        var duplicateRemoved = 0
        var buriedRemoved = 0
        var emptyElementsRemoved = 0
        var anyModified = false

        val newElements = ArrayList<Element>(elements.size)

        for (elemIdx in elements.indices) {
            val element = elements[elemIdx]
            val info = infos[elemIdx]

            if (element.faces.isEmpty()) {
                emptyElementsRemoved++
                anyModified = true
                continue
            }

            if (!info.isFinite) {
                newElements += element
                continue
            }

            var keptFaces: MutableMap<Direction, Face>? = null
            var elementModified = false

            for ([dir, face] in element.faces) {
                // Rule 1: Zero-area face (safe even on rotated/inverted elements and parent models)
                if (info.isZeroArea(dir)) {
                    zeroAreaRemoved++
                    elementModified = true
                    continue
                }

                if (info.isAxisAligned && info.isNonInverted && elements.size > 1) {
                    val plane = info.facePlane(dir)
                    val u1 = info.faceU1(dir)
                    val u2 = info.faceU2(dir)
                    val v1 = info.faceV1(dir)
                    val v2 = info.faceV2(dir)

                    // Rule 2: Exact duplicate coplanar face
                    val dupEntry = DuplicateFaceEntry(
                        direction = dir,
                        plane = plane,
                        u1 = u1,
                        u2 = u2,
                        v1 = v1,
                        v2 = v2,
                        uv = face.uv ?: defaultFaceUv(element, dir),
                        textureKey = duplicateTextureKey(face.texture, singleTextureMap),
                        rotation = normalizeRotation(face.rotation),
                        tintIndex = face.tintIndex,
                        cullface = face.cullface,
                        shadeDirectionOverride = element.shadeDirectionOverride,
                        lightEmission = element.lightEmission
                    )
                    if (seenDuplicates!!.any { it.matches(dupEntry) }) {
                        duplicateRemoved++
                        elementModified = true
                        continue
                    }
                    seenDuplicates += dupEntry

                    // Rule 3: Buried behind an opaque axis-aligned element
                    if (isBuried(
                            elemIdx, dir, plane, u1, u2, v1, v2,
                            elements, infos, shieldCache,
                            textureContexts, hasUnknownExternalChildren, resolveOpacity
                        )
                    ) {
                        buriedRemoved++
                        elementModified = true
                        continue
                    }
                }

                if (keptFaces == null)
                    keptFaces = enumMap()
                keptFaces[dir] = face
            }

            if (keptFaces.isNullOrEmpty()) {
                emptyElementsRemoved++
                anyModified = true
            } else if (elementModified) {
                newElements += element.copy(faces = keptFaces)
                anyModified = true
            } else {
                newElements += element
            }
        }

        val stats = ModelFaceCullStats(
            modelsScanned = 1,
            modelsModified = if (anyModified) 1 else 0,
            zeroAreaRemoved = zeroAreaRemoved,
            duplicateRemoved = duplicateRemoved,
            buriedRemoved = buriedRemoved,
            emptyElementsRemoved = emptyElementsRemoved
        )

        if (!anyModified)
            return ModelFaceCullResult(model, stats)

        // Preserve emptyList() rather than null: in Minecraft, elements = [] renders nothing
        // whereas elements = null inherits the parent model's elements.
        return ModelFaceCullResult(model.copy(elements = newElements), stats)
    }

    /**
     * Culls all custom models in [usedCustomPaths] while taking parent/child model inheritance into account.
     *
     * @param usedCustomPaths Custom model paths that will be written to the resource pack.
     * @param getCustomModel Looks up a custom model by path, or returns `null` if not a custom model.
     * @param getAnyModel Looks up a custom or vanilla model by path, or returns `null` if missing.
     * @param hasUnknownExternalChildren Returns whether a model path may be inherited by external (e.g. vanilla) models.
     * @param resolveOpacity Returns cached [TextureOpacity] for a resolved texture path.
     * @param onModelUpdated Invoked for each custom model whose elements or faces were modified.
     */
    fun cullAll(
        usedCustomPaths: Collection<ResourcePath<ResourceType.Model>>,
        getCustomModel: (ResourcePath<ResourceType.Model>) -> Model?,
        getAnyModel: (ResourcePath<ResourceType.Model>) -> Model?,
        hasUnknownExternalChildren: (ResourcePath<ResourceType.Model>) -> Boolean,
        resolveOpacity: (ResourcePath<ResourceType.Texture>) -> TextureOpacity,
        onModelUpdated: (ResourcePath<ResourceType.Model>, Model) -> Unit
    ): ModelFaceCullStats {
        if (usedCustomPaths.isEmpty())
            return ModelFaceCullStats()

        val elementUsers =
            LinkedHashMap<ResourcePath<ResourceType.Model>, MutableList<ResourcePath<ResourceType.Model>>>()
        for (path in usedCustomPaths) {
            val owner = findElementOwner(path, getAnyModel) ?: continue
            if (getCustomModel(owner) != null) {
                elementUsers.getOrPut(owner, ::ArrayList) += path
            }
        }

        val mergedTexturesCache = HashMap<ResourcePath<ResourceType.Model>, Map<String, Model.Texture>>()
        fun getMergedTextures(path: ResourcePath<ResourceType.Model>): Map<String, Model.Texture> =
            mergedTexturesCache.getOrPut(path) { computeMergedTextures(path, getAnyModel) }

        var totalStats = ModelFaceCullStats()
        for ([ownerPath, users] in elementUsers) {
            val model = getCustomModel(ownerPath) ?: continue
            val textureContexts = users.map(::getMergedTextures)
            val result = cull(
                model = model,
                textureContexts = textureContexts,
                hasUnknownExternalChildren = hasUnknownExternalChildren(ownerPath),
                resolveOpacity = resolveOpacity
            )
            totalStats += result.stats
            if (result.stats.changed) {
                onModelUpdated(ownerPath, result.model)
            }
        }

        return totalStats
    }

    private fun findElementOwner(
        startPath: ResourcePath<ResourceType.Model>,
        getAnyModel: (ResourcePath<ResourceType.Model>) -> Model?
    ): ResourcePath<ResourceType.Model>? {
        val visited = HashSet<ResourcePath<ResourceType.Model>>()
        var current: ResourcePath<ResourceType.Model>? = startPath
        while (current != null && visited.add(current)) {
            val model = getAnyModel(current) ?: return null
            if (model.elements != null)
                return current
            current = model.parent
        }
        return null
    }

    private fun computeMergedTextures(
        startPath: ResourcePath<ResourceType.Model>,
        getAnyModel: (ResourcePath<ResourceType.Model>) -> Model?
    ): Map<String, Model.Texture> {
        val chain = ArrayList<Model>()
        val visited = HashSet<ResourcePath<ResourceType.Model>>()
        var current: ResourcePath<ResourceType.Model>? = startPath
        while (current != null && visited.add(current)) {
            val model = getAnyModel(current) ?: break
            chain += model
            current = model.parent
        }
        val merged = HashMap<String, Model.Texture>()
        for (i in chain.lastIndex downTo 0) {
            merged.putAll(chain[i].textures)
        }
        return merged
    }

    /**
     * Computes Minecraft's exact default UV coordinates (`FaceBakery.defaultFaceUV`) for [direction]
     * when [Face.uv] is `null`.
     */
    internal fun defaultFaceUv(element: Element, direction: Direction): Vector4dc {
        val fx = element.from.x()
        val fy = element.from.y()
        val fz = element.from.z()
        val tx = element.to.x()
        val ty = element.to.y()
        val tz = element.to.z()
        return when (direction) {
            Direction.DOWN -> Vector4d(fx, 16.0 - tz, tx, 16.0 - fz)
            Direction.UP -> Vector4d(fx, fz, tx, tz)
            Direction.NORTH -> Vector4d(16.0 - tx, 16.0 - ty, 16.0 - fx, 16.0 - fy)
            Direction.SOUTH -> Vector4d(fx, 16.0 - ty, tx, 16.0 - fy)
            Direction.WEST -> Vector4d(fz, 16.0 - ty, tz, 16.0 - fy)
            Direction.EAST -> Vector4d(16.0 - tz, 16.0 - ty, 16.0 - fz, 16.0 - fy)
        }
    }

    /**
     * Resolves a Minecraft texture reference (following `#var` indirections) against [textures].
     * Returns `null` if an unresolved variable or cycle is encountered.
     */
    internal fun resolveTexture(reference: String, textures: Map<String, Model.Texture>): ResolvedTexture? {
        var current = reference
        var forceTranslucent = false
        var steps = 0
        while (current.startsWith('#')) {
            if (++steps > MAX_TEXTURE_INDIRECTION)
                return null
            val entry = textures[current.substring(1)] ?: return null
            if (entry.forceTranslucent)
                forceTranslucent = true
            current = entry.sprite
        }
        return ResolvedTexture(current, forceTranslucent)
    }

    private fun isBuried(
        elemIdx: Int,
        dir: Direction,
        plane: Double,
        u1: Double,
        u2: Double,
        v1: Double,
        v2: Double,
        elements: List<Element>,
        infos: Array<ElementInfo>,
        shieldCache: ByteArray,
        textureContexts: List<Map<String, Model.Texture>>,
        hasUnknownExternalChildren: Boolean,
        resolveOpacity: (ResourcePath<ResourceType.Texture>) -> TextureOpacity
    ): Boolean {
        val positive = dir.isPositive
        val opposite = dir.opposite

        for (otherIdx in elements.indices) {
            if (otherIdx == elemIdx)
                continue

            val other = infos[otherIdx]
            if (!other.isFinite || !other.isAxisAligned || !other.isNonInverted)
                continue

            // Check 2D footprint coverage on the face plane
            if (other.faceU1(dir) - GEOM_EPS > u1 || u2 > other.faceU2(dir) + GEOM_EPS)
                continue
            if (other.faceV1(dir) - GEOM_EPS > v1 || v2 > other.faceV2(dir) + GEOM_EPS)
                continue

            // Check strictly positive depth of `other` on the outward (+dir) side of `plane`.
            // Strict inequality prevents coplanar same-facing deletion and cyclic mutual deletion.
            val bMin = other.axisMin(dir)
            val bMax = other.axisMax(dir)
            val coversOutward = if (positive) {
                bMin - GEOM_EPS <= plane && plane < bMax - GEOM_EPS
            } else {
                bMin + GEOM_EPS < plane && plane <= bMax + GEOM_EPS
            }
            if (!coversOutward)
                continue

            // Verify all 5 shielding faces of `other` (all directions except opposite) are provably opaque.
            var allShieldsOpaque = true
            for (shieldDir in Direction.entries) {
                if (shieldDir == opposite)
                    continue
                if (!isOpaqueShield(
                        otherIdx, elements[otherIdx], other, shieldDir,
                        shieldCache, textureContexts, hasUnknownExternalChildren, resolveOpacity
                    )
                ) {
                    allShieldsOpaque = false
                    break
                }
            }

            if (allShieldsOpaque)
                return true
        }

        return false
    }

    private fun isOpaqueShield(
        elemIdx: Int,
        element: Element,
        info: ElementInfo,
        shieldDir: Direction,
        shieldCache: ByteArray,
        textureContexts: List<Map<String, Model.Texture>>,
        hasUnknownExternalChildren: Boolean,
        resolveOpacity: (ResourcePath<ResourceType.Texture>) -> TextureOpacity
    ): Boolean {
        val cacheIdx = elemIdx * 6 + shieldDir.ordinal
        val cached = shieldCache[cacheIdx]
        if (cached != SHIELD_UNCOMPUTED)
            return cached == SHIELD_OPAQUE

        val opaque = computeOpaqueShield(
            element, info, shieldDir,
            textureContexts, hasUnknownExternalChildren, resolveOpacity
        )
        shieldCache[cacheIdx] = if (opaque) SHIELD_OPAQUE else SHIELD_NOT_OPAQUE
        return opaque
    }

    private fun computeOpaqueShield(
        element: Element,
        info: ElementInfo,
        shieldDir: Direction,
        textureContexts: List<Map<String, Model.Texture>>,
        hasUnknownExternalChildren: Boolean,
        resolveOpacity: (ResourcePath<ResourceType.Texture>) -> TextureOpacity
    ): Boolean {
        val face = element.faces[shieldDir] ?: return false

        // A cullface is only safe if it matches the face's own direction AND lies flush on the unit-cube
        // boundary within [0, 16], because only then does Minecraft guarantee an opaque neighbor seals it.
        val cullface = face.cullface
        if (cullface != null) {
            if (cullface != shieldDir)
                return false
            val expectedPlane = if (shieldDir.isPositive) 16.0 else 0.0
            if (abs(info.facePlane(shieldDir) - expectedPlane) > GEOM_EPS)
                return false
            if (info.faceU1(shieldDir) < -GEOM_EPS || info.faceU2(shieldDir) > 16.0 + GEOM_EPS)
                return false
            if (info.faceV1(shieldDir) < -GEOM_EPS || info.faceV2(shieldDir) > 16.0 + GEOM_EPS)
                return false
        }

        val effectiveUv = face.uv ?: defaultFaceUv(element, shieldDir)

        if (face.texture.startsWith('#')) {
            if (hasUnknownExternalChildren || textureContexts.isEmpty())
                return false
            for (textures in textureContexts) {
                val resolved = resolveTexture(face.texture, textures) ?: return false
                if (resolved.forceTranslucent)
                    return false
                if (!isSpriteUvOpaque(resolved.sprite, effectiveUv, resolveOpacity))
                    return false
            }
            return true
        }

        return isSpriteUvOpaque(face.texture, effectiveUv, resolveOpacity)
    }

    private fun isSpriteUvOpaque(
        sprite: String,
        effectiveUv: Vector4dc,
        resolveOpacity: (ResourcePath<ResourceType.Texture>) -> TextureOpacity
    ): Boolean {
        if (!ResourcePath.isValid(sprite))
            return false
        val path = ResourcePath.of(ResourceType.Texture, sprite, "minecraft")
        return resolveOpacity(path).isUvOpaque(effectiveUv)
    }

    private fun duplicateTextureKey(
        rawTexture: String,
        singleTextureMap: Map<String, Model.Texture>?
    ): Any {
        if (singleTextureMap == null)
            return rawTexture
        val resolved = resolveTexture(rawTexture, singleTextureMap) ?: return UnresolvedTextureKey(rawTexture)
        return resolved
    }

    private fun normalizeRotation(rotation: Int): Int =
        ((rotation % 360) + 360) % 360

    internal data class ResolvedTexture(val sprite: String, val forceTranslucent: Boolean)

    private data class UnresolvedTextureKey(val raw: String)

    private class DuplicateFaceEntry(
        val direction: Direction,
        val plane: Double,
        val u1: Double,
        val u2: Double,
        val v1: Double,
        val v2: Double,
        val uv: Vector4dc,
        val textureKey: Any,
        val rotation: Int,
        val tintIndex: Int,
        val cullface: Direction?,
        val shadeDirectionOverride: Direction?,
        val lightEmission: Int
    ) {

        fun matches(other: DuplicateFaceEntry): Boolean =
            direction == other.direction &&
                    rotation == other.rotation &&
                    tintIndex == other.tintIndex &&
                    cullface == other.cullface &&
                    shadeDirectionOverride == other.shadeDirectionOverride &&
                    lightEmission == other.lightEmission &&
                    textureKey == other.textureKey &&
                    abs(plane - other.plane) <= GEOM_EPS &&
                    abs(u1 - other.u1) <= GEOM_EPS &&
                    abs(u2 - other.u2) <= GEOM_EPS &&
                    abs(v1 - other.v1) <= GEOM_EPS &&
                    abs(v2 - other.v2) <= GEOM_EPS &&
                    abs(uv.x() - other.uv.x()) <= GEOM_EPS &&
                    abs(uv.y() - other.uv.y()) <= GEOM_EPS &&
                    abs(uv.z() - other.uv.z()) <= GEOM_EPS &&
                    abs(uv.w() - other.uv.w()) <= GEOM_EPS

    }

    private class ElementInfo(
        val fx: Double,
        val fy: Double,
        val fz: Double,
        val tx: Double,
        val ty: Double,
        val tz: Double,
        val isFinite: Boolean,
        val isAxisAligned: Boolean,
        val isNonInverted: Boolean
    ) {

        fun isZeroArea(dir: Direction): Boolean = when (dir) {
            Direction.NORTH, Direction.SOUTH -> abs(tx - fx) <= GEOM_EPS || abs(ty - fy) <= GEOM_EPS
            Direction.EAST, Direction.WEST -> abs(tz - fz) <= GEOM_EPS || abs(ty - fy) <= GEOM_EPS
            Direction.UP, Direction.DOWN -> abs(tx - fx) <= GEOM_EPS || abs(tz - fz) <= GEOM_EPS
        }

        fun facePlane(dir: Direction): Double = when (dir) {
            Direction.WEST -> fx
            Direction.EAST -> tx
            Direction.DOWN -> fy
            Direction.UP -> ty
            Direction.NORTH -> fz
            Direction.SOUTH -> tz
        }

        fun axisMin(dir: Direction): Double = when (dir) {
            Direction.WEST, Direction.EAST -> fx
            Direction.DOWN, Direction.UP -> fy
            Direction.NORTH, Direction.SOUTH -> fz
        }

        fun axisMax(dir: Direction): Double = when (dir) {
            Direction.WEST, Direction.EAST -> tx
            Direction.DOWN, Direction.UP -> ty
            Direction.NORTH, Direction.SOUTH -> tz
        }

        fun faceU1(dir: Direction): Double = when (dir) {
            Direction.NORTH, Direction.SOUTH, Direction.UP, Direction.DOWN -> fx
            Direction.EAST, Direction.WEST -> fz
        }

        fun faceU2(dir: Direction): Double = when (dir) {
            Direction.NORTH, Direction.SOUTH, Direction.UP, Direction.DOWN -> tx
            Direction.EAST, Direction.WEST -> tz
        }

        fun faceV1(dir: Direction): Double = when (dir) {
            Direction.NORTH, Direction.SOUTH, Direction.EAST, Direction.WEST -> fy
            Direction.UP, Direction.DOWN -> fz
        }

        fun faceV2(dir: Direction): Double = when (dir) {
            Direction.NORTH, Direction.SOUTH, Direction.EAST, Direction.WEST -> ty
            Direction.UP, Direction.DOWN -> tz
        }

        companion object {

            fun of(element: Element): ElementInfo {
                val fx = element.from.x()
                val fy = element.from.y()
                val fz = element.from.z()
                val tx = element.to.x()
                val ty = element.to.y()
                val tz = element.to.z()
                val finite = fx.isFinite() && fy.isFinite() && fz.isFinite() &&
                        tx.isFinite() && ty.isFinite() && tz.isFinite()
                val rot = element.rotation
                val axisAligned = rot == null || (
                        rot.x.isFinite() && rot.y.isFinite() && rot.z.isFinite() &&
                                abs(rot.x) <= GEOM_EPS && abs(rot.y) <= GEOM_EPS && abs(rot.z) <= GEOM_EPS
                        )
                val nonInverted = finite && fx <= tx + GEOM_EPS && fy <= ty + GEOM_EPS && fz <= tz + GEOM_EPS
                return ElementInfo(fx, fy, fz, tx, ty, tz, finite, axisAligned, nonInverted)
            }

        }

    }

}

private val Direction.isPositive: Boolean
    get() = when (this) {
        Direction.EAST, Direction.UP, Direction.SOUTH -> true
        Direction.WEST, Direction.DOWN, Direction.NORTH -> false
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
