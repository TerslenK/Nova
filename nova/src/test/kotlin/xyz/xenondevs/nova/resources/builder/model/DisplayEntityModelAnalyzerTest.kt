package xyz.xenondevs.nova.resources.builder.model

import org.joml.Matrix4d
import org.joml.Vector3d
import org.junit.jupiter.api.Test
import xyz.xenondevs.nova.resources.ResourcePath
import xyz.xenondevs.nova.resources.ResourceType
import xyz.xenondevs.nova.resources.builder.model.Model.Direction
import xyz.xenondevs.nova.resources.builder.model.Model.Element
import xyz.xenondevs.nova.resources.builder.model.Model.Element.Face
import xyz.xenondevs.nova.resources.builder.model.Model.Element.Rotation
import java.util.BitSet
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

internal class DisplayEntityModelAnalyzerTest {

    private val defaultDisplayTransform = Matrix4d().rotateY(Math.PI)
    private val allOpaque: (ResourcePath<ResourceType.Texture>) -> TextureOpacity = { TextureOpacity.FullyOpaque }

    private fun boxElement(
        from: Vector3d,
        to: Vector3d,
        texture: String = "#all",
        directions: Collection<Direction> = Direction.entries,
        rotation: Rotation? = null,
        withCullface: Boolean = true
    ): Element = Element(
        from = from,
        to = to,
        rotation = rotation,
        faces = directions.associateWith { dir ->
            Face(texture = texture, cullface = if (withCullface) dir else null)
        }
    )

    private fun fullCubeModel(
        texture: Model.Texture = Model.Texture("minecraft:block/stone")
    ): Model = Model(
        textures = mapOf("all" to texture),
        elements = listOf(boxElement(Vector3d(0.0, 0.0, 0.0), Vector3d(16.0, 16.0, 16.0)))
    )

    @Test
    fun `computeBounds for unit cube and partial block`() {
        val cubeBounds = DisplayEntityModelAnalyzer.computeBounds(fullCubeModel(), defaultDisplayTransform) { null }
        assertTrue(cubeBounds.withinUnitBlock)
        assertEquals(1.05f, cubeBounds.cullingWidth, 1e-4f)
        assertEquals(1.05f, cubeBounds.cullingHeight, 1e-4f)

        val kegModel = Model(
            textures = mapOf("all" to Model.Texture("minecraft:block/oak_planks")),
            elements = listOf(
                boxElement(Vector3d(1.0, 2.0, 0.0), Vector3d(15.0, 16.0, 16.0)),
                boxElement(Vector3d(2.0, 0.0, 1.0), Vector3d(4.0, 2.0, 3.0))
            )
        )
        val kegBounds = DisplayEntityModelAnalyzer.computeBounds(kegModel, defaultDisplayTransform) { null }
        assertTrue(kegBounds.withinUnitBlock)
        assertEquals(1.05f, kegBounds.cullingWidth, 1e-4f)
        assertEquals(1.05f, kegBounds.cullingHeight, 1e-4f)
    }

    @Test
    fun `computeBounds for tall positive-Y model produces tight culling box`() {
        val tallModel = Model(
            textures = mapOf("all" to Model.Texture("minecraft:block/stone")),
            elements = listOf(boxElement(Vector3d(2.0, 0.0, 2.0), Vector3d(14.0, 32.0, 14.0)))
        )
        val bounds = DisplayEntityModelAnalyzer.computeBounds(tallModel, defaultDisplayTransform) { null }
        assertFalse(bounds.withinUnitBlock)
        assertEquals(0.8f, bounds.cullingWidth, 1e-4f)
        assertEquals(2.05f, bounds.cullingHeight, 1e-4f)
    }

    @Test
    fun `computeBounds disables culling when model protrudes below y=0`() {
        val hangingModel = Model(
            textures = mapOf("all" to Model.Texture("minecraft:block/stone")),
            elements = listOf(boxElement(Vector3d(0.0, -4.0, 0.0), Vector3d(16.0, 16.0, 16.0)))
        )
        val bounds = DisplayEntityModelAnalyzer.computeBounds(hangingModel, defaultDisplayTransform) { null }
        assertFalse(bounds.withinUnitBlock)
        assertEquals(0f, bounds.cullingWidth)
        assertEquals(0f, bounds.cullingHeight)
    }

    @Test
    fun `computeBounds accounts for rotated element corners`() {
        val rotatedX = Model(
            textures = mapOf("all" to Model.Texture("minecraft:block/stone")),
            elements = listOf(
                boxElement(
                    Vector3d(0.0, 0.0, 0.0),
                    Vector3d(16.0, 16.0, 16.0),
                    rotation = Rotation(x = 45.0, origin = Vector3d(8.0, 8.0, 8.0))
                )
            )
        )
        val boundsX = DisplayEntityModelAnalyzer.computeBounds(rotatedX, defaultDisplayTransform) { null }
        assertFalse(boundsX.withinUnitBlock)
        assertEquals(0f, boundsX.cullingWidth)
        assertEquals(0f, boundsX.cullingHeight)

        val rotatedY = Model(
            textures = mapOf("all" to Model.Texture("minecraft:block/stone")),
            elements = listOf(
                boxElement(
                    Vector3d(0.0, 0.0, 0.0),
                    Vector3d(16.0, 16.0, 16.0),
                    rotation = Rotation(y = 45.0, origin = Vector3d(8.0, 8.0, 8.0))
                )
            )
        )
        val boundsY = DisplayEntityModelAnalyzer.computeBounds(rotatedY, defaultDisplayTransform) { null }
        assertFalse(boundsY.withinUnitBlock)
        assertTrue(boundsY.cullingWidth > 1.45f)
        assertEquals(1.05f, boundsY.cullingHeight, 1e-4f)
    }

    @Test
    fun `isOpaqueFullCube accepts opaque unit cube, 90-degree rotations, parent inheritance, and composite slabs`() {
        val parentPath = ResourcePath(ResourceType.Model, "minecraft", "block/cube_all")
        val parentModel = Model(
            elements = listOf(boxElement(Vector3d(0.0, 0.0, 0.0), Vector3d(16.0, 16.0, 16.0)))
        )
        val childModel = Model(
            parent = parentPath,
            textures = mapOf("all" to Model.Texture("minecraft:block/stone"))
        )
        val getModel: (ResourcePath<ResourceType.Model>) -> Model? = { path ->
            if (path == parentPath) parentModel else null
        }

        assertTrue(
            DisplayEntityModelAnalyzer.isOpaqueFullCube(
                listOf(childModel to defaultDisplayTransform),
                getModel,
                allOpaque
            )
        )

        val rotated90 = Matrix4d().rotateY(Math.PI / 2.0).mul(defaultDisplayTransform)
        assertTrue(
            DisplayEntityModelAnalyzer.isOpaqueFullCube(
                listOf(childModel to rotated90),
                getModel,
                allOpaque
            )
        )

        val stackedSlabs = Model(
            textures = mapOf("all" to Model.Texture("minecraft:block/stone")),
            elements = listOf(
                boxElement(Vector3d(0.0, 0.0, 0.0), Vector3d(16.0, 8.0, 16.0)),
                boxElement(Vector3d(0.0, 8.0, 0.0), Vector3d(16.0, 16.0, 16.0))
            )
        )
        assertTrue(
            DisplayEntityModelAnalyzer.isOpaqueFullCube(
                listOf(stackedSlabs to defaultDisplayTransform),
                { null },
                allOpaque
            )
        )
    }

    @Test
    fun `isOpaqueFullCube rejects non-full, transparent, translucent, missing-face, and non-axis-aligned models`() {
        val kegModel = Model(
            textures = mapOf("all" to Model.Texture("minecraft:block/oak_planks")),
            elements = listOf(
                boxElement(Vector3d(1.0, 2.0, 0.0), Vector3d(15.0, 16.0, 16.0)),
                boxElement(Vector3d(2.0, 0.0, 1.0), Vector3d(4.0, 2.0, 3.0))
            )
        )
        assertFalse(
            DisplayEntityModelAnalyzer.isOpaqueFullCube(
                listOf(kegModel to defaultDisplayTransform),
                { null },
                allOpaque
            )
        )

        val missingBottom = Model(
            textures = mapOf("all" to Model.Texture("minecraft:block/stone")),
            elements = listOf(
                boxElement(
                    Vector3d(0.0, 0.0, 0.0),
                    Vector3d(16.0, 16.0, 16.0),
                    directions = Direction.entries.filter { it != Direction.DOWN }
                )
            )
        )
        assertFalse(
            DisplayEntityModelAnalyzer.isOpaqueFullCube(
                listOf(missingBottom to defaultDisplayTransform),
                { null },
                allOpaque
            )
        )

        val translucentCube = fullCubeModel(Model.Texture("minecraft:block/stone", forceTranslucent = true))
        assertFalse(
            DisplayEntityModelAnalyzer.isOpaqueFullCube(
                listOf(translucentCube to defaultDisplayTransform),
                { null },
                allOpaque
            )
        )

        val partialPixels = BitSet(4).apply { set(0, 3) } // 1 transparent pixel out of 2x2
        val partialOpacity = TextureOpacity.Partial(2, 2, partialPixels, isAnimated = false)
        assertFalse(
            DisplayEntityModelAnalyzer.isOpaqueFullCube(
                listOf(fullCubeModel() to defaultDisplayTransform),
                { null }
            ) { partialOpacity }
        )

        assertFalse(
            DisplayEntityModelAnalyzer.isOpaqueFullCube(
                listOf(fullCubeModel() to defaultDisplayTransform),
                { null }
            ) { TextureOpacity.Unknown }
        )

        val rotated45 = Matrix4d().rotateY(Math.PI / 4.0).mul(defaultDisplayTransform)
        assertFalse(
            DisplayEntityModelAnalyzer.isOpaqueFullCube(
                listOf(fullCubeModel() to rotated45),
                { null },
                allOpaque
            )
        )

        val reflected = Matrix4d().scale(-1.0, 1.0, 1.0).mul(defaultDisplayTransform)
        assertFalse(
            DisplayEntityModelAnalyzer.isOpaqueFullCube(
                listOf(fullCubeModel() to reflected),
                { null },
                allOpaque
            )
        )
    }

}
