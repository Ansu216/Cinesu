package com.ansu.anime.anilist

import android.content.Context
import com.ansu.anime.core.model.MediaOrigin
import com.ansu.anime.core.model.SAnime
import com.ansu.anime.core.model.SEpisode
import com.ansu.anime.extension.ExtensionManager
import com.ansu.anime.extension.stremio.StremioSource
import kotlinx.coroutines.CancellationException
import org.json.JSONObject

/**
 * Feeds the existing screens from the installed addons. Every addon title is handed to them in the
 * AniList models they already draw, under a negative id so it can never be mistaken for an AniList one.
 * The id-to-addon mapping is kept on the phone, so lists and Continue Watching reopen the right title.
 */
class AddonCatalog(context: Context, private val manager: ExtensionManager) {
    private val prefs = context.getSharedPreferences("addon_titles", Context.MODE_PRIVATE)
    private val known = java.util.concurrent.ConcurrentHashMap<Int, SAnime>()

    val changes get() = manager.extensions

    /** The addon title behind [id], or null for an id that did not come from an addon. */
    fun find(id: Int): SAnime? {
        if (id >= 0) return null
        known[id]?.let { return it }
        return runCatching {
            val o = JSONObject(prefs.getString(id.toString(), null) ?: return null)
            fun text(name: String) = o.optString(name).ifEmpty { null }
            SAnime(
                id = o.getString("id"), title = o.getString("title"), posterUrl = text("poster"),
                bannerUrl = text("banner"), format = text("format"), anilistId = id,
                origin = MediaOrigin.Extension(o.getString("source").toLong(), o.getString("path")),
            )
        }.getOrNull()?.also { known[id] = it }
    }

    private fun media(anime: SAnime): AniListMedia {
        val id = -((anime.id.hashCode() and 0x3fffffff) + 1)
        val origin = anime.origin as MediaOrigin.Extension
        val keyed = anime.copy(anilistId = id)
        if (known.put(id, keyed) != keyed) {
            val o = JSONObject()
                .put("id", anime.id).put("title", anime.title).put("poster", anime.posterUrl.orEmpty())
                .put("banner", anime.bannerUrl.orEmpty()).put("format", anime.format.orEmpty())
                .put("source", origin.sourceId.toString()).put("path", origin.urlPath)
            prefs.edit().putString(id.toString(), o.toString()).apply()
        }
        return AniListMedia(
            id = id,
            title = anime.title,
            posterUrl = anime.posterUrl,
            bannerUrl = anime.bannerUrl,
            description = anime.description,
            genres = anime.genres,
            averageScore = anime.rating?.times(10)?.toInt(),
            episodes = anime.episodes,
            year = anime.releaseYear,
            format = if (anime.format == "Movie") "MOVIE" else "TV",
        )
    }

    private suspend fun <T> attempt(block: suspend () -> T): T? = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Throwable) {
        null
    }

    /** One row per addon catalogue; a CloudStream plugin, which has no catalogues, gets one row. */
    private fun rows(): List<StremioSource.Row> = manager.allSources().flatMap { source ->
        if (source is StremioSource) source.homeRows()
        else listOf(StremioSource.Row("plugin_${source.id}", source.name, false) { source.getPopularAnime(it) })
    }

    /** Called when the addons have loaded or changed, so the Home layout settings can list the rows. */
    var onFeedsChanged: () -> Unit = {}

    suspend fun syncFeeds() {
        manager.awaitLoaded()
        AniListFeed.entries = rows().map { AniListFeed(it.key, it.title) }.distinctBy { it.name }
        onFeedsChanged()
    }

    suspend fun page(feed: AniListFeed, page: Int): AniListMediaPage {
        manager.awaitLoaded()
        val rows = rows()
        val chosen = if (feed == AniListFeed.TRENDING_NOW) {
            listOfNotNull(rows.firstOrNull { it.movie }, rows.firstOrNull { !it.movie })
        } else {
            rows.filter { it.key == feed.name }
        }
        val pages = chosen.mapNotNull { row -> attempt { row.load(page) } }
        val lists = pages.map { it.animes }
        val mixed = (0 until (lists.maxOfOrNull { it.size } ?: 0)).flatMap { i -> lists.mapNotNull { it.getOrNull(i) } }
        return AniListMediaPage(mixed.map(::media).distinctBy { it.id }, pages.any { it.hasNextPage })
    }

    suspend fun search(query: String, page: Int): AniListMediaPage {
        if (query.isBlank()) return page(AniListFeed.TRENDING_NOW, page)
        manager.awaitLoaded()
        if (page > 1) return AniListMediaPage(emptyList(), false)
        val found = manager.allSources().flatMap { source ->
            attempt { source.getSearchAnime(1, query, emptyList()).animes }.orEmpty()
        }
        return AniListMediaPage(found.map(::media).distinctBy { it.id }, false)
    }

    private fun sourceOf(anime: SAnime) = manager.getSource((anime.origin as MediaOrigin.Extension).sourceId)

    private suspend fun extras(id: Int): com.ansu.anime.extension.stremio.MetaExtras? {
        manager.awaitLoaded()
        val saved = find(id) ?: return null
        val source = sourceOf(saved) as? StremioSource ?: return null
        return attempt { source.extras((saved.origin as MediaOrigin.Extension).urlPath) }
    }

    suspend fun artwork(id: Int): com.ansu.anime.data.repository.AnimeArtwork {
        val saved = find(id)
        val logo = extras(id)?.logo
        return com.ansu.anime.data.repository.AnimeArtwork(
            logoUrl = logo, englishLogoUrl = logo, posterUrl = saved?.posterUrl,
            backdropUrl = saved?.bannerUrl, bannerUrl = saved?.bannerUrl,
        )
    }

    suspend fun trailers(id: Int): List<com.ansu.anime.data.repository.Trailer> =
        extras(id)?.trailers.orEmpty().map { (youtubeId, title) -> com.ansu.anime.data.repository.Trailer(youtubeId, title) }

    suspend fun details(id: Int): AniListMediaDetails? {
        manager.awaitLoaded()
        val saved = find(id) ?: return null
        val anime = attempt { sourceOf(saved)?.getAnimeDetails(saved) } ?: saved
        val m = media(anime)
        val extra = extras(id)
        // People have no AniList id: negative ones keep their person pages from being asked for.
        val cast = extra?.cast.orEmpty().take(20).mapIndexed { i, (actor, character, photo) ->
            AniListCharacter(-(i + 1), character ?: actor, photo, "", null, actor.takeIf { character != null }, null)
        }
        val directors = extra?.directors.orEmpty().mapIndexed { i, person ->
            AniListStaffMember(-(i + 1), person, null, "Director", null)
        }
        return AniListMediaDetails(
            id = id, title = m.title, posterUrl = m.posterUrl, bannerUrl = m.bannerUrl,
            description = m.description, genres = m.genres, averageScore = m.averageScore,
            episodes = m.episodes, year = m.year, format = m.format, isFavourite = false,
            characters = cast, staff = directors, related = emptyList(),
            durationMinutes = extra?.runtimeMinutes, trailerYoutubeId = extra?.trailers?.firstOrNull()?.first,
        )
    }

    suspend fun episodes(anime: SAnime): List<SEpisode> {
        manager.awaitLoaded()
        return attempt { sourceOf(anime)?.getEpisodeList(anime) }.orEmpty()
    }
}
