package xyz.xenondevs.nova.world.block.state.model

import kotlinx.serialization.json.Json
import net.kyori.adventure.key.Key
import org.joml.Matrix4f
import org.joml.Vector3f
import org.junit.jupiter.api.Test
import kotlin.math.PI
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

internal class DisplayEntityModelBoundsTest {

    private val dummyKey = Key.key("nova", "test_model")

    @Test
    fun `identity and 90-degree rotated unit models fit within unit block`() {
        assertTrue(
            DisplayEntityBlockModelData.Model(dummyKey, Matrix4f(), withinUnitBlock = true).fitsWithinUnitBlock()
        )
        assertTrue(
            DisplayEntityBlockModelData.Model(
                dummyKey,
                Matrix4f().rotateY((PI / 2.0).toFloat()),
                withinUnitBlock = true
            ).fitsWithinUnitBlock()
        )
        assertTrue(
            DisplayEntityBlockModelData.Model(
                dummyKey,
                Matrix4f().scale(0.5f).translate(0.25f, 0.25f, 0.25f),
                withinUnitBlock = true
            ).fitsWithinUnitBlock()
        )
    }

    @Test
    fun `oversized or protruding models do not fit within unit block`() {
        assertFalse(
            DisplayEntityBlockModelData.Model(dummyKey, Matrix4f(), withinUnitBlock = false).fitsWithinUnitBlock()
        )
        assertFalse(
            DisplayEntityBlockModelData.Model(
                dummyKey,
                Matrix4f().scale(1.2f),
                withinUnitBlock = true
            ).fitsWithinUnitBlock()
        )
        assertFalse(
            DisplayEntityBlockModelData.Model(
                dummyKey,
                Matrix4f().translate(0.1f, 0f, 0f),
                withinUnitBlock = true
            ).fitsWithinUnitBlock()
        )
    }

    @Test
    fun `resolveCullingDimensions uses explicit bounds or unit fallback`() {
        val explicit = DisplayEntityBlockModelData.Model(
            dummyKey,
            Matrix4f(),
            withinUnitBlock = false,
            cullingWidth = 0.8f,
            cullingHeight = 2.05f
        )
        assertEquals(0.8f to 2.05f, explicit.resolveCullingDimensions())

        val legacyUnit = DisplayEntityBlockModelData.Model(dummyKey, Matrix4f(), withinUnitBlock = true)
        assertEquals(1.05f to 1.05f, legacyUnit.resolveCullingDimensions())

        val legacyOversized = DisplayEntityBlockModelData.Model(dummyKey, Matrix4f(), withinUnitBlock = false)
        assertEquals(0f to 0f, legacyOversized.resolveCullingDimensions())
    }

    @Test
    fun `blockDisplayTransform preserves world position from bottom-center anchor`() {
        val transforms = listOf(
            Matrix4f(),
            Matrix4f().rotateY((PI / 2.0).toFloat()),
            Matrix4f().translate(0.1f, 0.25f, -0.15f).scale(0.75f).rotateY(PI.toFloat())
        )
        val samplePoints = listOf(
            Vector3f(-0.5f, -0.5f, -0.5f),
            Vector3f(0.5f, 0.5f, 0.5f),
            Vector3f(0.125f, -0.25f, 0.375f)
        )

        for (baseTransform in transforms) {
            val model = DisplayEntityBlockModelData.Model(dummyKey, baseTransform)
            val bottomAnchored = model.blockDisplayTransform()
            for (point in samplePoints) {
                val oldWorld = Vector3f(point).mulPosition(baseTransform).add(0.5f, 0.5f, 0.5f)
                val newWorld = Vector3f(point).mulPosition(bottomAnchored).add(0.5f, 0.0f, 0.5f)
                assertEquals(oldWorld.x, newWorld.x, 1e-5f)
                assertEquals(oldWorld.y, newWorld.y, 1e-5f)
                assertEquals(oldWorld.z, newWorld.z, 1e-5f)
            }
        }
    }

    @Test
    fun `legacy serialized model without culling fields deserializes cleanly`() {
        val json = """
            {
              "model": "nova:test_model",
              "transform": [1,0,0,0, 0,1,0,0, 0,0,1,0, 0,0,0,1],
              "withinUnitBlock": true
            }
        """.trimIndent()
        val model = Json.decodeFromString<DisplayEntityBlockModelData.Model>(json)
        assertEquals(0f, model.cullingWidth)
        assertEquals(0f, model.cullingHeight)
        assertEquals(1.05f to 1.05f, model.resolveCullingDimensions())
    }

}
