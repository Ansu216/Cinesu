package com.ansu.anime.extension

import android.content.Context
import android.graphics.drawable.Drawable
import com.ansu.anime.extension.api.AnimeCatalogueSource
import com.ansu.anime.extension.cloudstream.CloudStreamExtensionLoader
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import java.io.File

/**
 * An extension the app found installed on the device, whether or not it
 * loaded successfully.
 */
data class InstalledExtension(
    val packageName: String,
    val displayName: String,
    val versionName: String,
    val sources: List<AnimeCatalogueSource>,
    val isNsfw: Boolean = false,
    val loadError: String? = null,
    /** Android version code, used to tell whether a repo offers a newer build. */
    val versionCode: Long = 0,
    /** True when the file was downloaded inside Ansu and lives in its private storage, */
    val isPrivate: Boolean = false,
    /** True for a CloudStream plugin (`.cs3`). */
    val isCloudStreamFormat: Boolean = false,
    val icon: Drawable? = null,
) {
    val isValid: Boolean get() = loadError == null && sources.isNotEmpty()
}

/** Stores, loads and removes the extensions downloaded inside the app. */
class ExtensionManager(private val context: Context) {

    companion object {
        /** Extension files downloaded inside Ansu are kept as `<package>.ext` in this folder of the app's private storage. */
        private const val PRIVATE_DIR = "exts"
        private const val PRIVATE_SUFFIX = ".ext"
    }

    /** Set by AppContainer; extensions that fail to load are written to the exported logs. */
    var diagnostics: com.ansu.anime.core.diagnostics.Diagnostics? = null

    private val cloudStreamLoader by lazy { CloudStreamExtensionLoader(context) }

    private val addonStore = com.ansu.anime.extension.stremio.AddonStore(context)
    private val addonClient = okhttp3.OkHttpClient.Builder()
        .callTimeout(20, java.util.concurrent.TimeUnit.SECONDS).build()

    /** Adds a Stremio addon from its manifest and loads it. */
    fun installAddon(url: String, manifest: kotlinx.serialization.json.JsonObject) {
        addonStore.add(url, manifest)
        reloadAll()
    }

    private val privateDir: File get() = File(context.filesDir, PRIVATE_DIR).apply { mkdirs() }

    private fun privateFile(packageName: String) = File(privateDir, packageName + PRIVATE_SUFFIX)

    private val prefs = context.getSharedPreferences("extension_sources", Context.MODE_PRIVATE)
    private val _disabledSourceIds = MutableStateFlow(
        prefs.getStringSet("disabled_ids", emptySet()).orEmpty().mapNotNull { it.toLongOrNull() }.toSet(),
    )

    /** Ids of sources the person switched off on the Extensions screen; they stay installed but are skipped by Home and Search. */
    val disabledSourceIds: StateFlow<Set<Long>> = _disabledSourceIds

    private val _showNsfw = MutableStateFlow(prefs.getBoolean("show_nsfw", true))

    /**
     * "Show 18+ sources" in the Extensions screen's three-dot menu (on by default). It only decides whether 18+
     * extensions are listed in the Available tab: installed ones always load and stream. The title filter (no hentai
     * in Search, Home or Details) is separate and always on.
     */
    val showNsfw: StateFlow<Boolean> = _showNsfw

    /** Remembers the choice; it only changes what the Available tab lists. */
    fun setShowNsfw(on: Boolean) {
        _showNsfw.value = on
        prefs.edit().putBoolean("show_nsfw", on).apply()
    }

    fun setSourceEnabled(id: Long, enabled: Boolean) {
        val next = if (enabled) _disabledSourceIds.value - id else _disabledSourceIds.value + id
        _disabledSourceIds.value = next
        prefs.edit().putStringSet("disabled_ids", next.map { it.toString() }.toSet()).apply()
    }

    private val _extensions = MutableStateFlow<List<InstalledExtension>>(emptyList())
    val extensions: StateFlow<List<InstalledExtension>> = _extensions

    @Volatile
    private var sourcesById: Map<Long, AnimeCatalogueSource> = emptyMap()

    /**
     * Completed by the first [reloadAll]. The scan reads every installed package and loads its code, which is far
     * too slow for the main thread, so it runs in the background while the first screen is already composing;
     * anything that needs a source before it finished waits here instead of seeing an empty list.
     */
    private val firstLoad = kotlinx.coroutines.CompletableDeferred<Unit>()

    /** Waits for the background extension scan to finish. Returns at once once it has run. */
    suspend fun awaitLoaded() {
        if (!firstLoad.isCompleted) firstLoad.await()
    }

    /** Installs a downloaded plugin into the app's private storage and loads it. */
    fun installPrivate(file: File): Result<InstalledExtension> = runCatching {
        val manifest = cloudStreamLoader.readManifest(file) ?: error("The downloaded file is not a valid plugin")
        installCloudStream(file, manifest)
    }

    /** Stores a downloaded CloudStream plugin (`.cs3`) in the private folder, like an APK, and loads it. */
    private fun installCloudStream(file: File, manifest: CloudStreamExtensionLoader.Manifest): InstalledExtension {
        val target = privateFile(manifest.packageName)
        if (target.exists()) {
            target.setWritable(true)
            target.delete()
        }
        file.copyTo(target, overwrite = true)
        file.delete()
        target.setReadOnly()
        val loaded = reloadAll()
        return loaded.firstOrNull { it.packageName == manifest.packageName }
            ?: error("Plugin could not be loaded, or was blocked by the built-in 18+ content filter")
    }

    /** Every CloudStream plugin in the private folder, with its manifest. */
    private fun findPrivateCloudStream(): List<Pair<File, CloudStreamExtensionLoader.Manifest>> =
        privateDir.listFiles { f -> f.isFile && f.name.endsWith(PRIVATE_SUFFIX) }.orEmpty()
            .mapNotNull { file -> cloudStreamLoader.readManifest(file)?.let { file to it } }

    /**
     * Re-scans the device and the private folder and (re)loads every discoverable extension. Call off the main thread.
     * While the Extensions NSFW checkbox is off, an adult extension is skipped (kept on disk, not loaded), so none of
     * its sources reach Home, title matching or the player; switching it on and reloading brings them back.
     */
    @Synchronized
    fun reloadAll(): List<InstalledExtension> = try {
        loadAllExtensions()
    } finally {
        // Even a failed scan releases the waiters: they then see whatever sources did load (the built-in one).
        firstLoad.complete(Unit)
    }

    private fun loadAllExtensions(): List<InstalledExtension> {
        // Every plugin is unregistered
        // first (the plugin registry is global) and then loaded again.
        cloudStreamLoader.unloadAll()
        val cloudStream = findPrivateCloudStream().mapNotNull { (file, manifest) ->
            val ext = runCatching { cloudStreamLoader.load(file, manifest) }.getOrElse {
                InstalledExtension(
                    packageName = manifest.packageName,
                    displayName = manifest.name,
                    versionName = manifest.version.toString(),
                    sources = emptyList(),
                    loadError = it.message ?: it::class.simpleName,
                    versionCode = manifest.version.toLong(),
                    isCloudStreamFormat = true,
                )
            }
            ext.copy(isPrivate = true)
        }
        val addons = addonStore.all()
        val stremio = addons.map { addon ->
            InstalledExtension(
                packageName = "stremio.${addon.id}",
                displayName = addon.name,
                versionName = addon.version,
                sources = listOf(com.ansu.anime.extension.stremio.StremioSource(addon, addonClient) { addons }),
                isNsfw = addon.adult,
                isPrivate = true,
            )
        }
        val everything = cloudStream + stremio
        everything.filter { it.loadError != null }.forEach {
            diagnostics?.log(com.ansu.anime.core.diagnostics.LogCategory.APP, "Extension failed to load: ${it.displayName} (${it.packageName}): ${it.loadError}")
        }
        val next = LinkedHashMap<Long, AnimeCatalogueSource>()
        everything.forEach { ext -> ext.sources.forEach { next[it.id] = it } }
        sourcesById = next
        _extensions.update { everything }
        return everything
    }

    /** Deletes a plugin's stored file. */
    private fun deletePrivate(packageName: String) {
        val file = privateFile(packageName)
        if (file.exists()) {
            file.setWritable(true)
            file.delete()
        }
    }

    fun getSource(id: Long): AnimeCatalogueSource? = sourcesById[id]

    /** Every source that is switched on; Home and Search fan out over this list. */
    fun allSources(): List<AnimeCatalogueSource> =
        sourcesById.values.filter { it.id !in _disabledSourceIds.value }

    /** Every source including switched-off ones, for the Extensions screen. */
    fun allSourcesIncludingDisabled(): List<AnimeCatalogueSource> = sourcesById.values.toList()

    /** Removes a downloaded plugin. */
    fun uninstall(packageName: String) {
        if (packageName.startsWith("stremio.")) addonStore.remove(packageName.removePrefix("stremio."))
        else deletePrivate(packageName)
        reloadAll()
    }
}
