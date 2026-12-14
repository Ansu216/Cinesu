package com.ansu.anime.anilist

/**
 * A Home row. There are no built-in rows: each one is a catalogue of an installed addon, published by
 * [AddonCatalog.syncFeeds]. [name] is a stable key used in routes and in the saved Home layout.
 */
data class AniListFeed(val name: String, val title: String) {
    companion object {
        /** Fills the hero banner from the first movie and series catalogues. Not a row. */
        val TRENDING_NOW = AniListFeed("featured", "Featured")

        @Volatile
        var entries: List<AniListFeed> = emptyList()
    }
}
