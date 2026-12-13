package com.lagradost.cloudstream3.plugins

import android.content.Context
import android.util.Log
import com.lagradost.cloudstream3.CloudStreamApp.Companion.getKey
import com.lagradost.cloudstream3.CloudStreamApp.Companion.setKey
import com.lagradost.cloudstream3.mvvm.logError
import com.lagradost.cloudstream3.ui.settings.extensions.REPOSITORIES_KEY
import com.lagradost.cloudstream3.ui.settings.extensions.RepositoryData
import com.lagradost.cloudstream3.utils.AppUtils.parseJson
import java.io.File
import java.util.zip.ZipInputStream

object PrebuiltExtensionsSeeder {
    private const val TAG = "PrebuiltSeeder"
    private const val PREBUILT_SEEDED_KEY = "PREBUILT_EXTENSIONS_SEEDED_V1"
    private const val REPOS_ASSET = "prebuilt_repos.json"
    private const val PLUGINS_ASSET = "prebuilt_plugins.json"
    private const val EXTENSIONS_ZIP_ASSET = "prebuilt_extensions.zip"

    @Synchronized
    fun seedIfFreshInstall(context: Context) {
        try {
            if (getKey<Boolean>(PREBUILT_SEEDED_KEY, false) == true) return

            val existingRepos = getKey<Array<RepositoryData>>(REPOSITORIES_KEY)
            val existingPlugins = getKey<Array<PluginData>>(PLUGINS_KEY)
            if (!existingRepos.isNullOrEmpty() || !existingPlugins.isNullOrEmpty()) {
                setKey(PREBUILT_SEEDED_KEY, true)
                return
            }

            val assets = context.assets

            val reposJson = assets.open(REPOS_ASSET).bufferedReader().use { it.readText() }
            val repos = parseJson<Array<RepositoryData>>(reposJson)

            val extensionsDir = File(context.filesDir, RepositoryManager.ONLINE_PLUGINS_FOLDER)
            if (!extensionsDir.exists()) {
                extensionsDir.mkdirs()
            }
            val canonicalExtensionsPath = extensionsDir.canonicalPath + File.separator

            ZipInputStream(assets.open(EXTENSIONS_ZIP_ASSET).buffered()).use { zis ->
                var entry = zis.nextEntry
                val buffer = ByteArray(16 * 1024)
                while (entry != null) {
                    if (!entry.isDirectory) {
                        val outFile = File(extensionsDir, entry.name)
                        if (outFile.canonicalPath.startsWith(canonicalExtensionsPath)) {
                            outFile.parentFile?.mkdirs()
                            outFile.outputStream().buffered().use { out ->
                                while (true) {
                                    val read = zis.read(buffer)
                                    if (read <= 0) break
                                    out.write(buffer, 0, read)
                                }
                            }
                        }
                    }
                    zis.closeEntry()
                    entry = zis.nextEntry
                }
            }

            val pluginsJson = assets.open(PLUGINS_ASSET).bufferedReader().use { it.readText() }
            val rawPlugins = parseJson<Array<PluginData>>(pluginsJson)
            val resolvedPlugins = rawPlugins.map { plugin ->
                val targetFile = File(extensionsDir, plugin.filePath)
                plugin.copy(filePath = targetFile.absolutePath)
            }.toTypedArray()

            setKey(REPOSITORIES_KEY, repos)
            setKey(PLUGINS_KEY, resolvedPlugins)
            setKey(PREBUILT_SEEDED_KEY, true)
            Log.i(TAG, "Seeded ${repos.size} repositories and ${resolvedPlugins.size} extensions")
        } catch (t: Throwable) {
            logError(t)
        }
    }
}
