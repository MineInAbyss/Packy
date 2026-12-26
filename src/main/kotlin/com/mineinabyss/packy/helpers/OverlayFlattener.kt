package com.mineinabyss.packy.helpers

import team.unnamed.creative.ResourcePack
import team.unnamed.creative.metadata.overlays.OverlaysMeta
import team.unnamed.creative.metadata.pack.FormatVersion

/** Overlay files replace whole files as they do on the client, merging their contents would change what it resolves */
fun ResourcePack.flattenOverlays(format: FormatVersion) {
    overlaysMeta()?.entries().orEmpty().filter { it.formats().isInRange(format) }.mapNotNull { overlay(it.directory()) }.forEach { overlay ->
        overlay.atlases().forEach(this::atlas)
        overlay.blockStates().forEach(this::blockState)
        overlay.equipment().forEach(this::equipment)
        overlay.fonts().forEach(this::font)
        overlay.items().forEach(this::item)
        overlay.languages().forEach(this::language)
        overlay.models().forEach(this::model)
        overlay.soundRegistries().forEach(this::soundRegistry)
        overlay.sounds().forEach(this::sound)
        overlay.waypointStyles().forEach(this::waypointStyle)
        overlay.textures().forEach {
            // The .mcmeta is a file of its own, so without one in the overlay the client still applies the one below it
            val shadowedMeta = texture(it.key())?.meta()
            texture(if (it.meta().parts().isEmpty() && shadowedMeta != null) it.meta(shadowedMeta) else it)
        }
        // The client only reads root files like pack.mcmeta from the pack itself
        overlay.unknownFiles().filterKeys { it.startsWith("assets/") }.forEach(this::unknownFile)
    }

    overlays().clear()
    metadata(metadata().toBuilder().parts(metadata().parts().filter { it !is OverlaysMeta }).build())
}
