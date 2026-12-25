package com.com.sky.browser.browser

import com.com.sky.browser.privacy.ProfileProxyManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import kotlin.coroutines.cancellation.CancellationException

/**
 * Fetches query predictions from the search engine selected by the user.
 *
 * Suggestions are deliberately best-effort: the address bar still works when a
 * provider is unavailable, and a provider never gets a query for another
 * provider just because its response format is easier to parse.
 */
object SearchSuggestionService {

    private const val GOOGLE_SUGGEST_URL =
        "https://suggestqueries.google.com/complete/search?client=firefox&hl=en&q="
    private const val DUCKDUCKGO_SUGGEST_URL =
        "https://duckduckgo.com/ac/?type=list&q="
    private const val BING_SUGGEST_URL =
        "https://api.bing.com/osjson.aspx?query="
    private const val BRAVE_SUGGEST_URL =
        "https://search.brave.com/api/suggest?q="

    /**
     * Backwards-compatible Google-only entry point used by older callers/tests.
     */
    suspend fun getGoogleSuggestions(query: String, maxResults: Int = 7): List<String> =
        getSuggestions(query, SearchEngine.GOOGLE, maxResults)

    /** Fetches suggestions from the selected search provider. */
    suspend fun getSuggestions(
        query: String,
        searchEngine: SearchEngine,
        maxResults: Int = 7,
        isPrivateMode: Boolean = false
    ): List<String> {
        // Never leak keystroke-by-keystroke queries to remote autocomplete
        // servers in Private Mode, and never send URL-like, bang, or
        // token-like text at all (local suggestions still work for those).
        if (!shouldSendRemoteSuggestions(query, isPrivateMode)) return emptyList()
        val trimmedQuery = query.trim()
        if (maxResults <= 0) return emptyList()

        return withContext(Dispatchers.IO) {
            var connection: HttpURLConnection? = null
            try {
                val encodedQuery = URLEncoder.encode(trimmedQuery, "UTF-8")
                val endpoint = when (searchEngine) {
                    SearchEngine.GOOGLE -> GOOGLE_SUGGEST_URL + encodedQuery
                    SearchEngine.DUCKDUCKGO -> DUCKDUCKGO_SUGGEST_URL + encodedQuery
                    SearchEngine.BING -> BING_SUGGEST_URL + encodedQuery
                    SearchEngine.BRAVE -> BRAVE_SUGGEST_URL + encodedQuery
                }
                // Null means a proxy is configured but unusable: fail closed
                // instead of sending the query on a direct connection.
                val proxy = ProfileProxyManager.getActiveJavaNetProxy()
                    ?: return@withContext emptyList()
                connection = (URL(endpoint).openConnection(proxy) as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = 2500
                    readTimeout = 2500
                    setRequestProperty("User-Agent", "Mozilla/5.0 (Android; Mobile)")
                    setRequestProperty("Accept", "application/json")
                    instanceFollowRedirects = true
                }

                if (connection.responseCode != HttpURLConnection.HTTP_OK) {
                    return@withContext emptyList()
                }

                val response = connection.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                parseSuggestionsResponse(response, searchEngine, maxResults)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                emptyList()
            } finally {
                connection?.disconnect()
            }
        }
    }


    /**
     * Gate for remote autocomplete. Returns false for private mode and for
     * text that is not a plain search phrase: URLs/hosts, `!bang` commands,
     * email addresses, and token-like strings (JWTs, long hex/base64 blobs,
     * `key=value` secrets, UUIDs, phone/card-like digit runs, very long
     * pastes). Those still get local bookmark/history suggestions.
     */
    fun shouldSendRemoteSuggestions(query: String, isPrivateMode: Boolean = false): Boolean {
        if (isPrivateMode) return false
        val trimmed = query.trim()
        if (trimmed.isBlank()) return false
        // Very long input is a paste, not a search phrase being typed.
        if (trimmed.length > 120) return false
        // Bang commands resolve locally; the provider must not see them.
        if (trimmed.startsWith("!")) return false
        // URL-like text (scheme, host, localhost, IP, host/path).
        if (UrlUtils.looksLikeUrl(trimmed)) return false
        if (trimmed.contains("://")) return false
        // Any whitespace-separated token that looks like a URL/host, or an
        // email address, poisons the whole query.
        for (token in trimmed.split(Regex("\\s+"))) {
            if (token.contains('@')) return false
            if (UrlUtils.looksLikeUrl(token)) return false
            if (isTokenLike(token)) return false
        }
        val lower = trimmed.lowercase()
        // key=value secret shapes anywhere in the text.
        if (SECRET_ASSIGNMENT_REGEX.containsMatchIn(lower)) return false
        if (lower.contains("bearer ")) return false
        // Digit runs: phone numbers, card numbers, OTPs with separators.
        val digitCount = trimmed.count { it.isDigit() }
        if (digitCount >= 7 && digitCount * 2 >= trimmed.count { !it.isWhitespace() }) {
            return false
        }
        return true
    }

    private fun isTokenLike(token: String): Boolean {
        if (token.length < 16) return false
        // JWT: three base64url segments, header usually starts with eyJ.
        if (token.count { it == '.' } == 2 &&
            token.all { it.isLetterOrDigit() || it == '-' || it == '_' || it == '.' }) {
            return true
        }
        // UUID.
        if (UUID_REGEX.matches(token)) return true
        // Long hex blob (hash / API key).
        if (token.length >= 24 && token.all { it.isDigit() || it.lowercaseChar() in 'a'..'f' }) {
            return true
        }
        // Long single token mixing letters+digits with token punctuation and
        // no word structure: base64/base64url-ish secret. Plain long words
        // (letters only) and hyphenated phrases stay searchable.
        val hasLetter = token.any { it.isLetter() }
        val hasDigit = token.any { it.isDigit() }
        val hasTokenPunct = token.any { it == '_' || it == '+' || it == '/' || it == '=' }
        if (token.length >= 20 && hasLetter && hasDigit && hasTokenPunct) return true
        if (token.length >= 32 && hasLetter && hasDigit &&
            token.all { it.isLetterOrDigit() || it == '-' || it == '_' }) {
            return true
        }
        return false
    }

    private val UUID_REGEX = Regex(
        "^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$"
    )
    private val SECRET_ASSIGNMENT_REGEX = Regex(
        "(token|secret|password|passwd|api[_-]?key|auth|session|cookie|private[_-]?key)\\s*[:=]"
    )

    /** Parses the response format used by the selected provider. */
    fun parseSuggestionsResponse(
        jsonString: String,
        searchEngine: SearchEngine,
        maxResults: Int
    ): List<String> {
        if (maxResults <= 0) return emptyList()
        return when (searchEngine) {
            SearchEngine.GOOGLE, SearchEngine.BING -> parseSuggestionsJson(jsonString, maxResults)
            SearchEngine.DUCKDUCKGO -> parsePhraseObjects(jsonString, maxResults)
            SearchEngine.BRAVE -> parseBraveSuggestions(jsonString, maxResults)
        }
    }

    /**
     * Parses the Google/Bing OpenSearch response format:
     * ["query", ["suggestion 1", "suggestion 2", ...]]
     */
    fun parseSuggestionsJson(jsonString: String, maxResults: Int): List<String> {
        return try {
            val rootArray = JSONArray(jsonString)
            if (rootArray.length() < 2) return emptyList()
            val suggestionsArray = rootArray.optJSONArray(1) ?: return emptyList()
            suggestionsArray.toDistinctStrings(maxResults)
        } catch (e: Exception) {
            emptyList()
        }
    }

    /** DuckDuckGo returns [{"phrase":"..."}, ...]. */
    private fun parsePhraseObjects(jsonString: String, maxResults: Int): List<String> {
        return try {
            val rootArray = JSONArray(jsonString)
            val result = mutableListOf<String>()
            for (i in 0 until rootArray.length()) {
                val phrase = rootArray.optJSONObject(i)?.optString("phrase", "")?.trim().orEmpty()
                if (phrase.isNotBlank() && !result.contains(phrase)) result += phrase
                if (result.size >= maxResults) break
            }
            result
        } catch (e: Exception) {
            emptyList()
        }
    }

    /** Supports the current Brave object shape and its simple array fallback. */
    private fun parseBraveSuggestions(jsonString: String, maxResults: Int): List<String> {
        return try {
            val trimmed = jsonString.trim()
            if (trimmed.startsWith("[")) {
                val array = JSONArray(trimmed)
                val result = mutableListOf<String>()
                for (i in 0 until array.length()) {
                    val value = when (val item = array.opt(i)) {
                        is JSONObject -> item.optString("query", item.optString("phrase", ""))
                        else -> item?.toString().orEmpty()
                    }.trim()
                    if (value.isNotBlank() && !result.contains(value)) result += value
                    if (result.size >= maxResults) break
                }
                result
            } else {
                val root = JSONObject(trimmed)
                val suggestions = root.optJSONArray("suggestions")
                    ?: root.optJSONArray("results")
                    ?: return emptyList()
                val result = mutableListOf<String>()
                for (i in 0 until suggestions.length()) {
                    val value = when (val item = suggestions.opt(i)) {
                        is JSONObject -> item.optString("query", item.optString("phrase", ""))
                        else -> item?.toString().orEmpty()
                    }.trim()
                    if (value.isNotBlank() && !result.contains(value)) result += value
                    if (result.size >= maxResults) break
                }
                result
            }
        } catch (e: Exception) {
            emptyList()
        }
    }

    private fun JSONArray.toDistinctStrings(maxResults: Int): List<String> {
        val result = mutableListOf<String>()
        for (i in 0 until length()) {
            val suggestion = optString(i, "").trim()
            if (suggestion.isNotBlank() && !result.contains(suggestion)) result += suggestion
            if (result.size >= maxResults) break
        }
        return result
    }
}
