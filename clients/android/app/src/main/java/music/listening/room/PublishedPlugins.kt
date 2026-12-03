package music.listening.room

import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

private const val CATALOG_URL = "https://github.com/Warkanlock/listening-plugins-public/releases/latest/download/catalog.json"
private const val MAX_CATALOG_BYTES = 512L * 1024
private val publisherClient = OkHttpClient.Builder()
    .callTimeout(12, TimeUnit.SECONDS)
    .followSslRedirects(false)
    .build()

internal data class PublishedPlugin(val id: String, val version: String, val capabilities: List<String>)

internal fun publishedPlugins(catalog: JSONObject): List<PublishedPlugin> {
    val builds = catalog.getJSONArray("engines")
    return (0 until builds.length()).map { index ->
        val build = builds.getJSONObject(index)
        val id = build.getString("id")
        val version = build.getString("version")
        if (id.isBlank() || version.isBlank()) throw JSONException("Missing plugin ID or version")
        val capabilities = build.optJSONArray("capabilities")
        val names = if (capabilities == null) emptyList()
            else (0 until capabilities.length()).map { capabilities.getString(it) }
        PublishedPlugin(id, version, names)
    }.groupBy { it.id to it.version }.map { (_, builds) ->
        builds.first().copy(capabilities = builds.flatMap { it.capabilities }.distinct())
    }.sortedWith(compareBy({ it.id }, { it.version }))
}

internal fun fetchPublishedPlugins(request: MetadataRequest): List<PublishedPlugin> {
    val call = publisherClient.newCall(Request.Builder().url(CATALOG_URL).build())
    request.bind(call)
    try {
        call.execute().use { response ->
            if (!response.isSuccessful) throw IOException("HTTP ${response.code}")
            val body = response.peekBody(MAX_CATALOG_BYTES + 1)
            if (body.contentLength() > MAX_CATALOG_BYTES) throw IOException("Catalog exceeds size limit")
            return publishedPlugins(JSONObject(body.string()))
        }
    } catch (error: IOException) {
        throw IOException("Couldn’t load the publisher’s catalog from GitHub. Check your connection and refresh.", error)
    } catch (error: JSONException) {
        throw IOException("Couldn’t read the publisher’s catalog. Try refreshing later.", error)
    }
}
