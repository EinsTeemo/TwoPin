package app.twopin.duo

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/** GIF search of klipy.com. The phone talks to it directly; TwoPin's own server is not involved. */
object Klipy {
    private const val SERVER = "https://api.klipy.com/api/v1"

    class Gif(val title: String, val small: Media, val large: Media)
    class Page(val gifs: List<Gif>, val more: Boolean)

    class WrongKey : IOException("KLIPY did not accept the key")

    /** Without a [query] it returns what is popular right now. */
    suspend fun search(key: String, query: String, page: Int): Page = withContext(Dispatchers.IO) {
        fun enc(s: String) = URLEncoder.encode(s, "UTF-8")
        val what = if (query.isBlank()) "trending?" else "search?q=${enc(query.trim())}&"
        val c = URL("$SERVER/${enc(key)}/gifs/${what}page=$page&per_page=24&format_filter=webp,gif").openConnection() as HttpURLConnection
        try {
            c.connectTimeout = 15_000
            c.readTimeout = 15_000
            c.useCaches = false
            when (val code = c.responseCode) {
                200 -> parse(c.inputStream.use { it.readBytes().decodeToString() })
                401, 403, 404 -> throw WrongKey()
                429 -> throw IOException("Too many searches for this key. Try again later.")
                else -> throw IOException("KLIPY answered with error $code")
            }
        } finally {
            c.disconnect()
        }
    }

    fun parse(answer: String): Page {
        val data = JSONObject(answer).getJSONObject("data")
        val list = data.getJSONArray("data")
        val gifs = List(list.length()) { list.optJSONObject(it) }.mapNotNull { item ->
            val file = item?.optJSONObject("file") ?: return@mapNotNull null // for example an advertisement
            fun pick(vararg sizes: String) = sizes.firstNotNullOfOrNull { size ->
                listOf("webp", "gif").firstNotNullOfOrNull { format ->
                    file.optJSONObject(size)?.optJSONObject(format)?.let {
                        Media.from(JSONObject().put("url", it.optString("url")).put("w", it.optInt("width")).put("h", it.optInt("height")).put("gif", true))
                    }
                }
            }
            Gif(item.optString("title"), pick("sm", "xs", "md") ?: return@mapNotNull null, pick("md", "hd", "sm") ?: return@mapNotNull null)
        }
        return Page(gifs, data.optBoolean("has_next", list.length() >= 24))
    }
}
