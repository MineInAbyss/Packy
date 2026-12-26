package com.mineinabyss.packy

import com.github.shynixn.mccoroutine.bukkit.asyncDispatcher
import com.github.shynixn.mccoroutine.bukkit.launch
import com.mineinabyss.idofront.plugin.Plugins
import com.mineinabyss.idofront.resourcepacks.ResourcePacks
import com.mineinabyss.idofront.textcomponents.miniMsg
import com.mineinabyss.packy.components.PackyPack
import com.mineinabyss.packy.config.PackyTemplate
import com.mineinabyss.packy.config.packy
import com.mineinabyss.packy.helpers.AtlasGenerator
import com.mineinabyss.packy.helpers.CacheMap
import com.mineinabyss.packy.helpers.TemplateIds
import com.mineinabyss.packy.helpers.flattenOverlays
import com.nexomc.nexo.api.NexoBlocks
import com.nexomc.nexo.api.NexoFurniture
import it.unimi.dsi.fastutil.objects.Object2ObjectOpenHashMap
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import net.kyori.adventure.key.Key
import team.unnamed.creative.ResourcePack
import team.unnamed.creative.base.Writable
import team.unnamed.creative.metadata.pack.FormatVersion
import kotlin.io.path.div
import kotlin.io.path.exists

object PackyGenerator {
    private val generatorDispatcher = Dispatchers.IO.limitedParallelism(1)
    private val defaultPackMutex = Mutex()
    private var requiredTemplateJob: Job? = null
    val activeGeneratorJob: MutableMap<TemplateIds, Deferred<PackyPack>> = mutableMapOf()
    val cachedPacks: CacheMap<TemplateIds, PackyPack> = CacheMap(packy.config.cachedPackAmount)
    val cachedPacksByteArray: CacheMap<TemplateIds, ByteArray> = CacheMap(packy.config.cachedPackAmount)

    fun setupRequiredPackTemplates() {
        requiredTemplateJob?.cancel()
        requiredTemplateJob = packy.launch(packy.asyncDispatcher) {
            // Several loadTriggers land at once on startup and asyncDispatcher is a pool, so unlocked one
            // rebuild clears defaultPack while another is still merging into it and templates go missing.
            // clearPack and mergePack never suspend either, so the cancel above only takes effect here
            defaultPackMutex.withLock {
                // Cleared first as loadTriggers re-run this whenever a required template changes
                ResourcePacks.clearPack(packy.defaultPack)

                // Add all forced packs to defaultPack
                packy.templates.filter(PackyTemplate::required).mapNotNull(PackyTemplate::readPack).forEach {
                    ResourcePacks.mergePack(packy.defaultPack, it)
                }

                // Required templates are baked into every cached pack, so they all hold the old defaultPack now
                withContext(generatorDispatcher) {
                    cachedPacks.clear()
                    cachedPacksByteArray.clear()
                }

                packy.logger.s("Finished configuring defaultPack")
            }
        }
    }

    fun getCachedPack(templateIds: TemplateIds): PackyPack? = cachedPacks[templateIds]

    suspend fun getOrCreateCachedPack(templateIds: TemplateIds): Deferred<PackyPack> = coroutineScope {
        PackyDownloader.startupJob?.join() // Ensure templates are downloaded
        requiredTemplateJob?.join()

        // Make sure we read data on sync thread

        // Get cached pack or create an active job, we swap to one thread for safe hashmap access but run the generators async
        withContext(generatorDispatcher) {
            cachedPacks[templateIds]?.let { return@withContext async { it } }

            activeGeneratorJob.getOrPut(templateIds) {
                async(Dispatchers.IO) {
                    val cachedPack = ResourcePack.resourcePack()
                    val format = FormatVersion.of(packy.config.mcmeta.format)

                    ResourcePacks.mergePack(cachedPack, packy.defaultPack)

                    // Filters out all required files as they are already in defaultPack
                    // Filter all TemplatePacks that are not default or not in players enabledPackAddons
                    packy.templates.filter { !it.required && it.id in templateIds }
                        .mapNotNull(PackyTemplate::readPack)
                        .forEach { ResourcePacks.mergePack(cachedPack, it) }

                    val importedAtlases = AtlasGenerator.takeImportedAtlases(cachedPack)
                    cachedPack.flattenOverlays(format)

                    // The models Nexo block variants offset and furniture previews fade only exist once all templates are merged
                    if (Plugins.isEnabled("Nexo")) {
                        NexoBlocks.generateOffsetModels(cachedPack)
                        NexoFurniture.generatePreviewModels(cachedPack)
                    }

                    // Removed before the atlases so unchanged definitions are treated as vanilla ones
                    cachedPack.items().removeIf(standardItemModels::containsValue)

                    AtlasGenerator.generateAtlasFile(cachedPack, importedAtlases).takeIf { it.isNotEmpty() }?.let { missing ->
                        packy.logger.w("${missing.size} texture(s) used by item-models do not exist: ${missing.sortedBy(Key::asString).joinToString(transform = Key::asString)}")
                    }

                    (packy.dataFolder.toPath() / packy.config.icon).takeIf { it.exists() }
                        ?.let { cachedPack.icon(Writable.path(it)) }
                    packy.config.mcmeta.description.takeIf { it.isNotEmpty() }
                        ?.let { cachedPack.packMeta(format, it.miniMsg()) }

                    val builtPack = ResourcePacks.resourcePackWriter.build(cachedPack)
                    PackyPack(builtPack, templateIds).apply {
                        cachedPacks[templateIds] = this
                        cachedPacksByteArray[templateIds] = builtPack.data().toByteArray()
                    }
                }.also {
                    launch(generatorDispatcher) {
                        it.join()
                        activeGeneratorJob.remove(templateIds)
                    }
                }
            }
        }
    }

    val standardItemModels by lazy {
        ResourcePacks.vanillaResourcePack.items().associateByTo(Object2ObjectOpenHashMap()) { it.key() }.minus(ResourcePacks.EMPTY_MODEL)
    }
}
