package com.ansu.anime.extension.stremio

import android.content.Context
import com.ansu.anime.core.model.*
import com.ansu.anime.extension.api.AnimeCatalogueSource
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import java.security.MessageDigest

private fun JsonObject.text(key: String) = (this[key] as? JsonPrimitive)?.contentOrNull
private fun JsonObject.objects(key: String) = (this[key] as? JsonArray)?.filterIsInstance<JsonObject>().orEmpty()
private fun JsonObject.strings(key: String) =
    (this[key] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.orEmpty()

/** An installed Stremio addon: its manifest address and the manifest itself. */
class Addon(val url: String, val manifest: JsonObject) {
    val id = manifest.text("id").orEmpty()
    val name = manifest.text("name") ?: id
    val version = manifest.text("version") ?: "?"
    val adult = ((manifest["behaviorHints"] as? JsonObject)?.get("adult") as? JsonPrimitive)?.booleanOrNull == true
    private val base = url.substringBeforeLast("/manifest.json")

    val catalogs = manifest.objects("catalogs")

    /** Whether the addon answers [resource] for this [type] and video [contentId]. */
    fun serves(resource: String, type: String, contentId: String): Boolean =
        (manifest["resources"] as? JsonArray).orEmpty().any { entry ->
            val obj = entry as? JsonObject
            val name = obj?.text("name") ?: (entry as? JsonPrimitive)?.contentOrNull
            val types = obj?.strings("types")?.takeIf { it.isNotEmpty() } ?: manifest.strings("types")
            val prefixes = obj?.strings("idPrefixes")?.takeIf { it.isNotEmpty() } ?: manifest.strings("idPrefixes")
            name == resource && type in types && (prefixes.isEmpty() || prefixes.any { contentId.startsWith(it) })
        }

    /** `<base>/<resource>/<type>/<id>[/<extra>].json`, with each part escaped. */
    fun endpoint(resource: String, type: String, id: String, extra: Pair<String, String>? = null): String {
        val builder = base.toHttpUrl().newBuilder().addPathSegment(resource).addPathSegment(type)
        if (extra == null) {
            builder.addPathSegment("$id.json")
        } else {
            builder.addPathSegment(id)
            val value = java.net.URLEncoder.encode(extra.second, "UTF-8").replace("+", "%20")
            builder.addEncodedPathSegment("${extra.first}=$value.json")
        }
        return builder.build().toString()
    }
}

/** What a meta addon says beyond the basic title: artwork, people and trailers. */
class MetaExtras(
    val logo: String?,
    val runtimeMinutes: Int?,
    /** Actor, character played (when given), photo (when given). */
    val cast: List<Triple<String, String?, String?>>,
    val directors: List<String>,
    /** YouTube ids with their titles. */
    val trailers: List<Pair<String, String>>,
)

/** The added addons, kept on the phone so loading them needs no network. */
class AddonStore(context: Context) {
    private val prefs = context.getSharedPreferences("stremio_addons", Context.MODE_PRIVATE)

    fun all(): List<Addon> = prefs.all.mapNotNull { (url, raw) ->
        runCatching { Addon(url, Json.parseToJsonElement(raw as String).jsonObject) }.getOrNull()
    }.sortedBy { it.name.lowercase() }

    fun add(url: String, manifest: JsonObject) = prefs.edit().putString(url, manifest.toString()).apply()

    fun remove(addonId: String) {
        val editor = prefs.edit()
        all().filter { it.id == addonId }.forEach { editor.remove(it.url) }
        editor.apply()
    }
}

/**
 * One addon seen as a source. Catalogues and details come from addons; streams and subtitles are asked
 * of every installed addon that offers them, the way Stremio and Nuvio combine addons.
 */
class StremioSource(
    private val addon: Addon,
    private val client: OkHttpClient,
    private val installed: () -> List<Addon>,
) : AnimeCatalogueSource {
    override val id: Long = MessageDigest.getInstance("MD5").digest("stremio/${addon.id}".toByteArray())
        .take(8).fold(0L) { acc, b -> (acc shl 8) or (b.toLong() and 0xff) } and Long.MAX_VALUE
    override val name = addon.name
    override val lang = "all"
    override val baseUrl = addon.url

    /** Items seen so far per catalogue, which is what the protocol's `skip` counts. */
    private val seen = java.util.concurrent.ConcurrentHashMap<String, Int>()
    private val pageLock = Mutex()
    private val metaCache = java.util.concurrent.ConcurrentHashMap<String, JsonObject>()

    private suspend fun get(url: String): JsonObject = withContext(Dispatchers.IO) {
        client.newCall(Request.Builder().url(url).build()).execute().use { response ->
            check(response.isSuccessful) { "HTTP ${response.code} from ${addon.name}" }
            Json.parseToJsonElement(response.body.string()).jsonObject
        }
    }

    private fun JsonObject.extras() = objects("extra").mapNotNull { it.text("name") } + strings("extraSupported")

    private fun JsonObject.requiredExtras() =
        objects("extra").filter { it.text("isRequired") == "true" }.mapNotNull { it.text("name") } +
            strings("extraRequired")

    private suspend fun catalog(catalog: JsonObject, page: Int, query: String?): AnimesPage = pageLock.withLock {
        val type = catalog.text("type").orEmpty()
        val catalogId = catalog.text("id").orEmpty()
        val key = "$type/$catalogId/${query.orEmpty()}"
        val skip = if (page <= 1) 0 else seen[key] ?: 0
        if (page > 1 && "skip" !in catalog.extras()) return@withLock AnimesPage(emptyList(), false)
        val extra = when {
            query != null -> "search" to query
            skip > 0 -> "skip" to skip.toString()
            else -> null
        }
        val metas = get(addon.endpoint("catalog", type, catalogId, extra)).objects("metas")
        seen[key] = skip + metas.size
        AnimesPage(metas.mapNotNull { toShow(it, type) }, query == null && metas.isNotEmpty() && "skip" in catalog.extras())
    }

    /** A catalogue that can be listed without asking the person for anything. */
    class Row(val key: String, val title: String, val movie: Boolean, val load: suspend (Int) -> AnimesPage)

    fun homeRows(): List<Row> = addon.catalogs.filter { it.requiredExtras().isEmpty() }.map { c ->
        val type = c.text("type").orEmpty()
        val key = "addon_${id}_${type}_${c.text("id")}".replace(Regex("[^A-Za-z0-9_-]"), "-")
        val kind = if (type == "movie") "Movies" else type.replaceFirstChar { it.uppercase() }
        Row(key, "${c.text("name") ?: name} · $kind", type == "movie") { page -> catalog(c, page, null) }
    }

    override suspend fun getPopularAnime(page: Int): AnimesPage {
        val first = addon.catalogs.firstOrNull { it.requiredExtras().isEmpty() } ?: return AnimesPage(emptyList(), false)
        return catalog(first, page, null)
    }

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        if (page > 1) return AnimesPage(emptyList(), false)
        val found = addon.catalogs.filter { "search" in it.extras() }
            .flatMap { runCatching { catalog(it, 1, query).animes }.getOrDefault(emptyList()) }
        return AnimesPage(found.distinctBy { it.id }, false)
    }

    private fun toShow(meta: JsonObject, fallbackType: String): SAnime? {
        val metaId = meta.text("id") ?: return null
        val type = meta.text("type") ?: fallbackType
        return SAnime(
            id = "$id:$type/$metaId",
            title = meta.text("name") ?: return null,
            posterUrl = meta.text("poster"),
            bannerUrl = meta.text("background"),
            description = meta.text("description"),
            genres = meta.strings("genres"),
            releaseYear = meta.text("releaseInfo")?.take(4)?.toIntOrNull(),
            rating = meta.text("imdbRating")?.toDoubleOrNull(),
            format = if (type == "movie") "Movie" else "TV",
            origin = MediaOrigin.Extension(id, "$type/$metaId"),
        )
    }

    /** The full meta, from this addon when it has one, else from any addon that answers for the id. */
    private suspend fun meta(path: String): JsonObject? {
        metaCache[path]?.let { return it }
        val type = path.substringBefore('/')
        val metaId = path.substringAfter('/')
        val providers = (listOf(addon) + installed()).distinctBy { it.url }.filter { it.serves("meta", type, metaId) }
        for (provider in providers) {
            val found = runCatching { get(provider.endpoint("meta", type, metaId))["meta"] as? JsonObject }.getOrNull()
            if (found != null) return found.also { metaCache[path] = it }
        }
        return null
    }

    suspend fun extras(path: String): MetaExtras? {
        val m = meta(path) ?: return null
        val rich = (m["app_extras"] as? JsonObject)?.objects("cast").orEmpty().mapNotNull {
            Triple(it.text("name") ?: return@mapNotNull null, it.text("character"), it.text("photo"))
        }
        val trailers = m.objects("trailerStreams").mapNotNull { t -> t.text("ytId")?.let { it to (t.text("title") ?: "Trailer") } } +
            m.objects("trailers").mapNotNull { t -> t.text("source")?.let { it to (t.text("type") ?: "Trailer") } }
        return MetaExtras(
            logo = m.text("logo"),
            runtimeMinutes = m.text("runtime")?.takeWhile { it.isDigit() }?.toIntOrNull(),
            cast = rich.ifEmpty { m.strings("cast").map { Triple(it, null, null) } },
            directors = m.strings("director"),
            trailers = trailers.distinctBy { it.first },
        )
    }

    override suspend fun getAnimeDetails(anime: SAnime): SAnime {
        val path = (anime.origin as MediaOrigin.Extension).urlPath
        return meta(path)?.let { toShow(it, path.substringBefore('/')) } ?: anime
    }

    override suspend fun getEpisodeList(anime: SAnime): List<SEpisode> {
        val path = (anime.origin as MediaOrigin.Extension).urlPath
        val type = path.substringBefore('/')
        val videos = meta(path)?.objects("videos").orEmpty()
        if (videos.isEmpty()) return listOf(SEpisode(id = path, name = anime.title, episodeNumber = 1f))
        fun season(v: JsonObject) = v.text("season")?.toIntOrNull() ?: 1
        fun number(v: JsonObject) = (v.text("episode") ?: v.text("number"))?.toIntOrNull() ?: 0
        // Specials (season 0) go last. Numbers run across seasons, because the app has one flat episode list.
        return videos.sortedWith(compareBy({ season(it) == 0 }, ::season, ::number)).mapIndexedNotNull { index, v ->
            val videoId = v.text("id") ?: return@mapIndexedNotNull null
            val title = v.text("title") ?: v.text("name") ?: "Episode ${number(v)}"
            SEpisode(
                id = "$type/$videoId",
                name = "S${season(v)}E${number(v)} · $title",
                episodeNumber = index + 1f,
                thumbnailUrl = v.text("thumbnail"),
                description = v.text("overview") ?: v.text("description"),
                airDate = v.text("released")?.take(10),
            )
        }
    }

    override suspend fun getVideoList(episode: SEpisode): List<Video> {
        val all = mutableListOf<Video>()
        streamVideos(episode, {}) { all += it }
        return all
    }

    override suspend fun streamVideos(episode: SEpisode, log: (String) -> Unit, onVideos: suspend (List<Video>) -> Unit) {
        val type = episode.id.substringBefore('/')
        val videoId = episode.id.substringAfter('/')
        val addons = installed()
        coroutineScope {
            val subtitles = async {
                addons.filter { it.serves("subtitles", type, videoId) }.map { provider ->
                    async {
                        withTimeoutOrNull(6_000) {
                            runCatching { get(provider.endpoint("subtitles", type, videoId)).objects("subtitles") }.getOrNull()
                        }.orEmpty()
                    }
                }.awaitAll().flatten().mapNotNull { s ->
                    s.text("url")?.let { SubtitleTrack(it, s.text("lang") ?: "und") }
                }
            }
            val results = kotlinx.coroutines.channels.Channel<List<Video>>(kotlinx.coroutines.channels.Channel.UNLIMITED)
            val jobs = addons.filter { it.serves("stream", type, videoId) }.map { provider ->
                launch {
                    try {
                        val streams = get(provider.endpoint("stream", type, videoId)).objects("streams")
                        // Only direct links: torrent (infoHash), YouTube and web-page streams cannot be played here.
                        val videos = streams.mapNotNull { toVideo(it, provider.name) }
                        log("${provider.name}: ${videos.size} playable of ${streams.size}")
                        results.send(videos)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        log("${provider.name}: ${e.message}")
                    }
                }
            }
            launch { jobs.joinAll(); results.close() }
            val extraSubtitles = subtitles.await()
            for (videos in results) {
                if (videos.isNotEmpty()) onVideos(videos.map { it.copy(subtitleTracks = it.subtitleTracks + extraSubtitles) })
            }
        }
    }

    private fun toVideo(stream: JsonObject, provider: String): Video? {
        val url = stream.text("url")?.takeIf { it.startsWith("http") } ?: return null
        val hints = stream["behaviorHints"] as? JsonObject
        val headers = ((hints?.get("proxyHeaders") as? JsonObject)?.get("request") as? JsonObject)
            ?.mapValues { (it.value as? JsonPrimitive)?.contentOrNull.orEmpty() }.orEmpty()
        val label = listOfNotNull(stream.text("name"), stream.text("title") ?: stream.text("description"))
            .joinToString(" · ").replace('\n', ' ')
        return Video(
            url = url,
            quality = label.ifBlank { provider },
            sourceLabel = provider,
            headers = headers,
            subtitleTracks = stream.objects("subtitles").mapNotNull { s ->
                s.text("url")?.let { SubtitleTrack(it, s.text("lang") ?: "und") }
            },
        )
    }
}
