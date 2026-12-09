package xyz.xenondevs.nova.resources.builder.task

import xyz.xenondevs.nova.config.MAIN_CONFIG
import xyz.xenondevs.nova.config.entry
import xyz.xenondevs.nova.resources.builder.ResourcePackBuilder
import xyz.xenondevs.nova.resources.builder.model.DisplayEntityModelAnalyzer
import xyz.xenondevs.nova.resources.builder.model.ModelFaceCuller
import xyz.xenondevs.nova.resources.builder.task.basepack.BasePacks
import kotlin.io.path.exists

private val MODEL_FACE_CULLING by MAIN_CONFIG.entry(true, "resource_pack", "generation", "model_face_culling")

/**
 * Strips provably invisible faces (zero-area, exact duplicate coplanar, and buried opaque faces)
 * from used custom models before they are written to the resource pack.
 */
internal class ModelFaceCullingTask(private val builder: ResourcePackBuilder) : PackTask {

    override val stage = BuildStage.POST_WORLD
    override val runsAfter = setOf(
        ExtractTask::class,
        BasePacks.Include::class,
        ModelContent.LoadCustom::class,
        BlockModelTask::class,
        ItemModelContent.GenerateItemDefinitions::class,
        VanillaBlockModelOverrideTask::class
    )
    override val runsBefore = setOf(ModelContent.Write::class)

    private val modelContent by builder.getBuildDataLazily<ModelContent>()

    override suspend fun run() {
        if (!MODEL_FACE_CULLING)
            return

        val usedCustomPaths = modelContent.asSequence()
            .map { it.key }
            .filter(modelContent::isUsed)
            .toList()
        if (usedCustomPaths.isEmpty())
            return

        val resolveOpacity = DisplayEntityModelAnalyzer.createOpacityResolver(builder)

        val stats = ModelFaceCuller.cullAll(
            usedCustomPaths = usedCustomPaths,
            getCustomModel = modelContent::getCustom,
            getAnyModel = modelContent::get,
            hasUnknownExternalChildren = { path ->
                path.namespace == "minecraft" && builder.resolveVanilla(path).exists()
            },
            resolveOpacity = resolveOpacity,
            onModelUpdated = { path, updated -> modelContent[path] = updated }
        )

        if (stats.changed) {
            builder.logger.info(
                "Culled ${stats.totalFacesRemoved} invisible model faces across " +
                        "${stats.modelsModified}/${stats.modelsScanned} models " +
                        "(zero-area: ${stats.zeroAreaRemoved}, duplicate: ${stats.duplicateRemoved}, " +
                        "buried: ${stats.buriedRemoved}, empty elements removed: ${stats.emptyElementsRemoved})"
            )
        }
    }

}
