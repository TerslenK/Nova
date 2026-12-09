package xyz.xenondevs.nova.resources.builder.model

import org.joml.Vector3d
import org.joml.Vector4d
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import xyz.xenondevs.nova.resources.ResourcePath
import xyz.xenondevs.nova.resources.ResourceType
import xyz.xenondevs.nova.resources.builder.model.Model.Direction
import xyz.xenondevs.nova.resources.builder.model.Model.Element
import xyz.xenondevs.nova.resources.builder.model.Model.Element.Face
import xyz.xenondevs.nova.resources.builder.model.Model.Element.Rotation
import java.util.BitSet

class ModelFaceCullerTest {

    private val stonePath = ResourcePath(ResourceType.Texture, "minecraft", "block/stone")
    private val planksPath = ResourcePath(ResourceType.Texture, "minecraft", "block/oak_planks")
    private val glassPath = ResourcePath(ResourceType.Texture, "minecraft", "block/glass")
    private val sheetPath = ResourcePath(ResourceType.Texture, "test", "block/sheet")
    private val animatedSheetPath = ResourcePath(ResourceType.Texture, "test", "block/animated_sheet")

    private val partialSheetOpacity: TextureOpacity = run {
        // 16x16 sheet: top-left 8x8 opaque, rest transparent
        val bits = BitSet(16 * 16)
        for (y in 0..<8) {
            for (x in 0..<8) {
                bits.set(y * 16 + x)
            }
        }
        TextureOpacity.Partial(16, 16, bits, isAnimated = false)
    }

    private val animatedPartialOpacity: TextureOpacity = run {
        val bits = BitSet(16 * 16)
        for (y in 0..<8) {
            for (x in 0..<8) {
                bits.set(y * 16 + x)
            }
        }
        TextureOpacity.Partial(16, 16, bits, isAnimated = true)
    }

    private fun opacityResolver(path: ResourcePath<ResourceType.Texture>): TextureOpacity = when (path) {
        stonePath, planksPath -> TextureOpacity.FullyOpaque
        glassPath -> TextureOpacity.Partial(16, 16, BitSet(256), isAnimated = false)
        sheetPath -> partialSheetOpacity
        animatedSheetPath -> animatedPartialOpacity
        else -> TextureOpacity.Unknown
    }

    private fun fullFaces(
        texture: String = "#0",
        uv: Vector4d? = null,
        cullfaceSelf: Boolean = false
    ): Map<Direction, Face> = Direction.entries.associateWith { dir ->
        Face(
            uv = uv,
            texture = texture,
            cullface = if (cullfaceSelf) dir else null
        )
    }

    private fun box(
        fx: Double, fy: Double, fz: Double,
        tx: Double, ty: Double, tz: Double,
        texture: String = "#0",
        uv: Vector4d? = null,
        cullfaceSelf: Boolean = false,
        rotation: Rotation? = null,
        shadeDirectionOverride: Direction? = null,
        lightEmission: Int = 0
    ): Element = Element(
        from = Vector3d(fx, fy, fz),
        to = Vector3d(tx, ty, tz),
        rotation = rotation,
        faces = fullFaces(texture, uv, cullfaceSelf),
        shadeDirectionOverride = shadeDirectionOverride,
        lightEmission = lightEmission
    )

    private fun cullSingle(
        model: Model,
        hasUnknownExternalChildren: Boolean = false
    ): ModelFaceCullResult = ModelFaceCuller.cull(
        model = model,
        textureContexts = listOf(model.textures),
        hasUnknownExternalChildren = hasUnknownExternalChildren,
        resolveOpacity = ::opacityResolver
    )

    // ==================== Empty & null elements ====================

    @Test
    fun `null elements and empty elements are preserved`() {
        val nullModel = Model(parent = ResourcePath(ResourceType.Model, "minecraft", "block/cube_all"))
        val nullRes = cullSingle(nullModel)
        assertSame(nullModel, nullRes.model)
        assertNull(nullRes.model.elements)
        assertFalse(nullRes.stats.changed)

        val emptyModel = Model(elements = emptyList())
        val emptyRes = cullSingle(emptyModel)
        assertSame(emptyModel, emptyRes.model)
        assertNotNull(emptyRes.model.elements)
        assertTrue(emptyRes.model.elements!!.isEmpty())
        assertFalse(emptyRes.stats.changed)
    }

    // ==================== Rule 1: Zero-area faces ====================

    @Test
    fun `flat plane removes zero-area edge faces even when rotated`() {
        val plane = box(
            0.0, 0.0, 8.0,
            16.0, 16.0, 8.0,
            rotation = Rotation(y = 45.0, origin = Vector3d(8.0, 8.0, 8.0))
        )
        val model = Model(
            textures = mapOf("0" to Model.Texture("minecraft:block/stone")),
            elements = listOf(plane)
        )

        val res = cullSingle(model)
        assertEquals(4, res.stats.zeroAreaRemoved)
        assertEquals(0, res.stats.duplicateRemoved)
        assertEquals(0, res.stats.buriedRemoved)
        assertEquals(1, res.model.elements!!.size)
        assertEquals(setOf(Direction.NORTH, Direction.SOUTH), res.model.elements[0].faces.keys)
    }

    @Test
    fun `degenerate zero-volume element is removed while preserving emptyList`() {
        val point = box(8.0, 8.0, 8.0, 8.0, 8.0, 8.0)
        val model = Model(
            textures = mapOf("0" to Model.Texture("minecraft:block/stone")),
            elements = listOf(point)
        )

        val res = cullSingle(model)
        assertEquals(6, res.stats.zeroAreaRemoved)
        assertEquals(1, res.stats.emptyElementsRemoved)
        assertNotNull(res.model.elements)
        assertTrue(res.model.elements!!.isEmpty())
    }

    // ==================== Rule 2: Exact duplicate coplanar faces ====================

    @Test
    fun `exact duplicate coplanar faces are deduplicated including implicit vs explicit default UV`() {
        val elem1 = Element(
            from = Vector3d(0.0, 0.0, 0.0),
            to = Vector3d(16.0, 16.0, 16.0),
            faces = mapOf(
                Direction.UP to Face(uv = null, texture = "#0")
            )
        )
        val elem2 = Element(
            from = Vector3d(0.0, 0.0, 0.0),
            to = Vector3d(16.0, 16.0, 16.0),
            faces = mapOf(
                Direction.UP to Face(uv = Vector4d(0.0, 0.0, 16.0, 16.0), texture = "#0")
            )
        )
        val model = Model(
            textures = mapOf("0" to Model.Texture("minecraft:block/glass")),
            elements = listOf(elem1, elem2)
        )

        val res = cullSingle(model)
        assertEquals(1, res.stats.duplicateRemoved)
        assertEquals(1, res.stats.emptyElementsRemoved)
        assertEquals(1, res.model.elements!!.size)
        assertEquals(setOf(Direction.UP), res.model.elements[0].faces.keys)
    }

    @Test
    fun `coplanar faces with differing attributes are not deduplicated`() {
        val base = Face(uv = Vector4d(0.0, 0.0, 16.0, 16.0), texture = "#0")
        val variants = listOf(
            Element(Vector3d(0.0, 0.0, 0.0), Vector3d(16.0, 16.0, 16.0), faces = mapOf(Direction.UP to base)),
            // Different texture
            Element(
                Vector3d(0.0, 0.0, 0.0),
                Vector3d(16.0, 16.0, 16.0),
                faces = mapOf(Direction.UP to base.copy(texture = "#1"))
            ),
            // Different UV
            Element(
                Vector3d(0.0, 0.0, 0.0),
                Vector3d(16.0, 16.0, 16.0),
                faces = mapOf(Direction.UP to base.copy(uv = Vector4d(0.0, 0.0, 8.0, 8.0)))
            ),
            // Different rotation
            Element(
                Vector3d(0.0, 0.0, 0.0),
                Vector3d(16.0, 16.0, 16.0),
                faces = mapOf(Direction.UP to base.copy(rotation = 90))
            ),
            // Different tintIndex
            Element(
                Vector3d(0.0, 0.0, 0.0),
                Vector3d(16.0, 16.0, 16.0),
                faces = mapOf(Direction.UP to base.copy(tintIndex = 0))
            ),
            // Different cullface
            Element(
                Vector3d(0.0, 0.0, 0.0),
                Vector3d(16.0, 16.0, 16.0),
                faces = mapOf(Direction.UP to base.copy(cullface = Direction.UP))
            ),
            // Different lightEmission
            Element(
                Vector3d(0.0, 0.0, 0.0),
                Vector3d(16.0, 16.0, 16.0),
                faces = mapOf(Direction.UP to base),
                lightEmission = 15
            ),
            // Different shadeDirectionOverride
            Element(
                Vector3d(0.0, 0.0, 0.0),
                Vector3d(16.0, 16.0, 16.0),
                faces = mapOf(Direction.UP to base),
                shadeDirectionOverride = Direction.NORTH
            )
        )
        val model = Model(
            textures = mapOf(
                "0" to Model.Texture("minecraft:block/stone"),
                "1" to Model.Texture("minecraft:block/oak_planks")
            ),
            elements = variants
        )

        val res = cullSingle(model)
        assertFalse(res.stats.changed)
        assertEquals(variants.size, res.model.elements!!.size)
    }

    @Test
    fun `duplicate faces using different texture aliases are deduplicated on leaf models but preserved on parents`() {
        val parentPath = ResourcePath(ResourceType.Model, "test", "block/parent_aliases")
        val childPath = ResourcePath(ResourceType.Model, "test", "block/child_override_alias")

        val parent = Model(
            textures = mapOf(
                "a" to Model.Texture("minecraft:block/stone"),
                "b" to Model.Texture("minecraft:block/stone")
            ),
            elements = listOf(
                Element(
                    Vector3d(0.0, 0.0, 0.0),
                    Vector3d(16.0, 16.0, 16.0),
                    faces = mapOf(Direction.UP to Face(texture = "#a"))
                ),
                Element(
                    Vector3d(0.0, 0.0, 0.0),
                    Vector3d(16.0, 16.0, 16.0),
                    faces = mapOf(Direction.UP to Face(texture = "#b"))
                )
            )
        )

        // Leaf model: #a and #b resolve identically -> deduplicated
        val leafRes = cullSingle(parent)
        assertEquals(1, leafRes.stats.duplicateRemoved)
        assertEquals(1, leafRes.model.elements!!.size)

        // Parent model with child overriding #b -> NOT deduplicated
        val child = Model(
            parent = parentPath,
            textures = mapOf("b" to Model.Texture("minecraft:block/oak_planks"))
        )
        val models = mutableMapOf(parentPath to parent, childPath to child)
        val parentStats = ModelFaceCuller.cullAll(
            usedCustomPaths = models.keys.toList(),
            getCustomModel = models::get,
            getAnyModel = models::get,
            hasUnknownExternalChildren = { false },
            resolveOpacity = ::opacityResolver,
            onModelUpdated = { path, updated -> models[path] = updated }
        )
        assertFalse(parentStats.changed)
        assertEquals(2, models[parentPath]!!.elements!!.size)
    }

    // ==================== Rule 3: Buried opaque faces ====================

    @Test
    fun `stacked flush opaque boxes cull both touching interior faces`() {
        val bottom = box(0.0, 0.0, 0.0, 16.0, 8.0, 16.0, cullfaceSelf = true)
            .let { e -> e.copy(faces = e.faces + (Direction.UP to Face(texture = "#0", cullface = null))) }
        val top = box(0.0, 8.0, 0.0, 16.0, 16.0, 16.0, cullfaceSelf = true)
            .let { e -> e.copy(faces = e.faces + (Direction.DOWN to Face(texture = "#0", cullface = null))) }
        val model = Model(
            textures = mapOf("0" to Model.Texture("minecraft:block/stone")),
            elements = listOf(bottom, top)
        )

        val res = cullSingle(model)
        assertEquals(2, res.stats.buriedRemoved)
        assertEquals(2, res.model.elements!!.size)
        assertFalse(Direction.UP in res.model.elements[0].faces)
        assertEquals(5, res.model.elements[0].faces.size)
        assertFalse(Direction.DOWN in res.model.elements[1].faces)
        assertEquals(5, res.model.elements[1].faces.size)
    }

    @Test
    fun `stair geometry culls top step bottom face but keeps partially exposed slab top face`() {
        val bottomSlab = box(0.0, 0.0, 0.0, 16.0, 8.0, 16.0)
        val topStep = box(0.0, 8.0, 0.0, 16.0, 16.0, 8.0)
        val model = Model(
            textures = mapOf("0" to Model.Texture("minecraft:block/stone")),
            elements = listOf(bottomSlab, topStep)
        )

        val res = cullSingle(model)
        assertEquals(1, res.stats.buriedRemoved)
        // Bottom slab keeps UP because [0..16, 8..16] is still visible
        assertTrue(Direction.UP in res.model.elements!![0].faces)
        // Top step drops DOWN because bottom slab fully seals it
        assertFalse(Direction.DOWN in res.model.elements[1].faces)
    }

    @Test
    fun `completely nested inner cube is culled and dropped`() {
        val outer = box(0.0, 0.0, 0.0, 16.0, 16.0, 16.0)
        val inner = box(4.0, 4.0, 4.0, 12.0, 12.0, 12.0)
        val model = Model(
            textures = mapOf("0" to Model.Texture("minecraft:block/stone")),
            elements = listOf(outer, inner)
        )

        val res = cullSingle(model)
        assertEquals(6, res.stats.buriedRemoved)
        assertEquals(1, res.stats.emptyElementsRemoved)
        assertEquals(1, res.model.elements!!.size)
        assertEquals(6, res.model.elements[0].faces.size)
    }

    @Test
    fun `occluder missing any shielding side face does not cull`() {
        val bottom = box(0.0, 0.0, 0.0, 16.0, 8.0, 16.0)
        val topMissingNorth = box(0.0, 8.0, 0.0, 16.0, 16.0, 16.0).let {
            it.copy(faces = it.faces - Direction.NORTH)
        }
        val model = Model(
            textures = mapOf("0" to Model.Texture("minecraft:block/stone")),
            elements = listOf(bottom, topMissingNorth)
        )

        val res = cullSingle(model)
        // bottom.UP is NOT culled because top is missing NORTH (rays can enter through top's open north side)
        assertTrue(Direction.UP in res.model.elements!![0].faces)
        // top.DOWN IS culled because bottom still has all 5 shielding faces (DOWN, N, S, E, W)
        assertFalse(Direction.DOWN in res.model.elements[1].faces)
        assertEquals(1, res.stats.buriedRemoved)
    }

    @Test
    fun `occluder with mismatched or non-flush cullface does not cull`() {
        val bottom = box(0.0, 0.0, 0.0, 16.0, 8.0, 16.0)
        // Top only goes to y = 12, yet declares cullface = UP (not flush with y = 16!)
        val topNonFlushCullface = box(0.0, 8.0, 0.0, 16.0, 12.0, 16.0).let {
            it.copy(faces = it.faces + (Direction.UP to Face(texture = "#0", cullface = Direction.UP)))
        }
        val model1 = Model(
            textures = mapOf("0" to Model.Texture("minecraft:block/stone")),
            elements = listOf(bottom, topNonFlushCullface)
        )
        val res1 = cullSingle(model1)
        assertTrue(Direction.UP in res1.model.elements!![0].faces)

        // Top goes to y = 16, but declares mismatched cullface = NORTH on its UP face
        val topMismatchedCullface = box(0.0, 8.0, 0.0, 16.0, 16.0, 16.0).let {
            it.copy(faces = it.faces + (Direction.UP to Face(texture = "#0", cullface = Direction.NORTH)))
        }
        val model2 = Model(
            textures = mapOf("0" to Model.Texture("minecraft:block/stone")),
            elements = listOf(bottom, topMismatchedCullface)
        )
        val res2 = cullSingle(model2)
        assertTrue(Direction.UP in res2.model.elements!![0].faces)
    }

    @Test
    fun `transparent, unknown, and forceTranslucent occluders do not cull`() {
        val outer = box(0.0, 0.0, 0.0, 16.0, 16.0, 16.0)
        val inner = box(4.0, 4.0, 4.0, 12.0, 12.0, 12.0)

        val glassModel = Model(
            textures = mapOf("0" to Model.Texture("minecraft:block/glass")),
            elements = listOf(outer, inner)
        )
        assertFalse(cullSingle(glassModel).stats.changed)

        val missingModel = Model(
            textures = mapOf("0" to Model.Texture("test:block/does_not_exist")),
            elements = listOf(outer, inner)
        )
        assertFalse(cullSingle(missingModel).stats.changed)

        val forcedTranslucentModel = Model(
            textures = mapOf("0" to Model.Texture("minecraft:block/stone", forceTranslucent = true)),
            elements = listOf(outer, inner)
        )
        assertFalse(cullSingle(forcedTranslucentModel).stats.changed)
    }

    @Test
    fun `UV sheet partial texture culls only when occluder faces sample opaque UV region`() {
        val inner = box(4.0, 4.0, 4.0, 12.0, 12.0, 12.0, texture = "#stone")
        val opaqueUvOuter = box(0.0, 0.0, 0.0, 16.0, 16.0, 16.0, texture = "#sheet", uv = Vector4d(0.0, 0.0, 8.0, 8.0))
        val transparentUvOuter =
            box(0.0, 0.0, 0.0, 16.0, 16.0, 16.0, texture = "#sheet", uv = Vector4d(8.0, 8.0, 16.0, 16.0))

        val opaqueRes = cullSingle(
            Model(
                textures = mapOf(
                    "stone" to Model.Texture("minecraft:block/stone"),
                    "sheet" to Model.Texture("test:block/sheet")
                ),
                elements = listOf(opaqueUvOuter, inner)
            )
        )
        assertEquals(6, opaqueRes.stats.buriedRemoved)
        assertEquals(1, opaqueRes.model.elements!!.size)

        val transparentRes = cullSingle(
            Model(
                textures = mapOf(
                    "stone" to Model.Texture("minecraft:block/stone"),
                    "sheet" to Model.Texture("test:block/sheet")
                ),
                elements = listOf(transparentUvOuter, inner)
            )
        )
        assertFalse(transparentRes.stats.changed)

        // Animated partial texture must NOT use UV sub-region opacity
        val animatedRes = cullSingle(
            Model(
                textures = mapOf(
                    "stone" to Model.Texture("minecraft:block/stone"),
                    "sheet" to Model.Texture("test:block/animated_sheet")
                ),
                elements = listOf(opaqueUvOuter, inner)
            )
        )
        assertFalse(animatedRes.stats.changed)
    }

    @Test
    fun `rotated and inverted elements are skipped for Rule 2 and Rule 3`() {
        val rotatedOuter = box(
            0.0, 0.0, 0.0, 16.0, 16.0, 16.0,
            rotation = Rotation(y = 22.5, origin = Vector3d(8.0, 8.0, 8.0))
        )
        val inner = box(4.0, 4.0, 4.0, 12.0, 12.0, 12.0)
        val rotatedRes = cullSingle(
            Model(
                textures = mapOf("0" to Model.Texture("minecraft:block/stone")),
                elements = listOf(rotatedOuter, inner)
            )
        )
        assertFalse(rotatedRes.stats.changed)

        val invertedOuter = box(16.0, 0.0, 0.0, 0.0, 16.0, 16.0)
        val invertedRes = cullSingle(
            Model(
                textures = mapOf("0" to Model.Texture("minecraft:block/stone")),
                elements = listOf(invertedOuter, inner)
            )
        )
        assertFalse(invertedRes.stats.changed)
    }

    // ==================== Parent / child inheritance safety via cullAll ====================

    @Test
    fun `cullAll does not cull parent elements if any inheriting child overrides texture with transparent texture`() {
        val parentPath = ResourcePath(ResourceType.Model, "test", "block/parent_stacked")
        val childOpaquePath = ResourcePath(ResourceType.Model, "test", "block/child_opaque")
        val childGlassPath = ResourcePath(ResourceType.Model, "test", "block/child_glass")

        val parentModel = Model(
            textures = mapOf("0" to Model.Texture("minecraft:block/stone")),
            elements = listOf(
                box(0.0, 0.0, 0.0, 16.0, 8.0, 16.0),
                box(0.0, 8.0, 0.0, 16.0, 16.0, 16.0)
            )
        )
        val childOpaque = Model(
            parent = parentPath,
            textures = mapOf("0" to Model.Texture("minecraft:block/oak_planks"))
        )
        val childGlass = Model(
            parent = parentPath,
            textures = mapOf("0" to Model.Texture("minecraft:block/glass"))
        )

        // With transparent child: parent must NOT be culled
        val modelsWithGlass = mutableMapOf(
            parentPath to parentModel,
            childOpaquePath to childOpaque,
            childGlassPath to childGlass
        )
        val statsWithGlass = ModelFaceCuller.cullAll(
            usedCustomPaths = modelsWithGlass.keys.toList(),
            getCustomModel = modelsWithGlass::get,
            getAnyModel = modelsWithGlass::get,
            hasUnknownExternalChildren = { false },
            resolveOpacity = ::opacityResolver,
            onModelUpdated = { path, updated -> modelsWithGlass[path] = updated }
        )
        assertFalse(statsWithGlass.changed)

        // With only opaque child: parent IS culled
        val modelsOpaqueOnly = mutableMapOf(
            parentPath to parentModel,
            childOpaquePath to childOpaque
        )
        val statsOpaqueOnly = ModelFaceCuller.cullAll(
            usedCustomPaths = modelsOpaqueOnly.keys.toList(),
            getCustomModel = modelsOpaqueOnly::get,
            getAnyModel = modelsOpaqueOnly::get,
            hasUnknownExternalChildren = { false },
            resolveOpacity = ::opacityResolver,
            onModelUpdated = { path, updated -> modelsOpaqueOnly[path] = updated }
        )
        assertEquals(2, statsOpaqueOnly.buriedRemoved)
        assertFalse(Direction.UP in modelsOpaqueOnly[parentPath]!!.elements!![0].faces)
        assertFalse(Direction.DOWN in modelsOpaqueOnly[parentPath]!!.elements!![1].faces)
    }

    @Test
    fun `cullAll ignores child that overrides elements when checking parent opacity`() {
        val parentPath = ResourcePath(ResourceType.Model, "test", "block/parent_stacked")
        val childOverrideElementsPath = ResourcePath(ResourceType.Model, "test", "block/child_custom_elements")

        val parentModel = Model(
            textures = mapOf("0" to Model.Texture("minecraft:block/stone")),
            elements = listOf(
                box(0.0, 0.0, 0.0, 16.0, 8.0, 16.0),
                box(0.0, 8.0, 0.0, 16.0, 16.0, 16.0)
            )
        )
        val childCustom = Model(
            parent = parentPath,
            textures = mapOf("0" to Model.Texture("minecraft:block/glass")),
            elements = listOf(box(0.0, 0.0, 0.0, 16.0, 16.0, 16.0))
        )

        val models = mutableMapOf(
            parentPath to parentModel,
            childOverrideElementsPath to childCustom
        )
        val stats = ModelFaceCuller.cullAll(
            usedCustomPaths = models.keys.toList(),
            getCustomModel = models::get,
            getAnyModel = models::get,
            hasUnknownExternalChildren = { false },
            resolveOpacity = ::opacityResolver,
            onModelUpdated = { path, updated -> models[path] = updated }
        )
        assertEquals(2, stats.buriedRemoved)
        assertEquals(1, stats.modelsModified)
    }

    @Test
    fun `unknown external children blocks variable texture Rule 3 culling but allows literal opaque textures`() {
        val variableModel = Model(
            textures = mapOf("0" to Model.Texture("minecraft:block/stone")),
            elements = listOf(
                box(0.0, 0.0, 0.0, 16.0, 16.0, 16.0, texture = "#0"),
                box(4.0, 4.0, 4.0, 12.0, 12.0, 12.0, texture = "#0")
            )
        )
        assertFalse(cullSingle(variableModel, hasUnknownExternalChildren = true).stats.changed)

        val literalModel = Model(
            elements = listOf(
                box(0.0, 0.0, 0.0, 16.0, 16.0, 16.0, texture = "minecraft:block/stone"),
                box(4.0, 4.0, 4.0, 12.0, 12.0, 12.0, texture = "minecraft:block/stone")
            )
        )
        assertEquals(6, cullSingle(literalModel, hasUnknownExternalChildren = true).stats.buriedRemoved)
    }

    @Test
    fun `defaultFaceUv matches Minecraft FaceBakery conventions for all six directions`() {
        val elem = Element(
            from = Vector3d(2.0, 4.0, 6.0),
            to = Vector3d(10.0, 12.0, 14.0),
            faces = emptyMap()
        )
        assertEquals(Vector4d(2.0, 2.0, 10.0, 10.0), ModelFaceCuller.defaultFaceUv(elem, Direction.DOWN))
        assertEquals(Vector4d(2.0, 6.0, 10.0, 14.0), ModelFaceCuller.defaultFaceUv(elem, Direction.UP))
        assertEquals(Vector4d(6.0, 4.0, 14.0, 12.0), ModelFaceCuller.defaultFaceUv(elem, Direction.NORTH))
        assertEquals(Vector4d(2.0, 4.0, 10.0, 12.0), ModelFaceCuller.defaultFaceUv(elem, Direction.SOUTH))
        assertEquals(Vector4d(6.0, 4.0, 14.0, 12.0), ModelFaceCuller.defaultFaceUv(elem, Direction.WEST))
        assertEquals(Vector4d(2.0, 4.0, 10.0, 12.0), ModelFaceCuller.defaultFaceUv(elem, Direction.EAST))
    }

}
