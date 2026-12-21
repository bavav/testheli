// SPDX-License-Identifier: GPL-3.0-only
package helium314.keyboard.latin

import android.content.Context
import android.os.Handler
import android.os.Looper
import helium314.keyboard.latin.dictionary.Dictionary
import helium314.keyboard.latin.settings.Settings
import helium314.keyboard.latin.suggestions.PunctuationSuggestions
import helium314.keyboard.latin.suggestions.SuggestedWordInfo
import helium314.keyboard.latin.suggestions.SuggestedWords
import helium314.keyboard.latin.utils.Log
import helium314.keyboard.latin.utils.prefs
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

/** Asks a user-provided server for completions and merges them into the suggestion strip. */
object AiCompletion {
    fun interface Show { fun accept(words: SuggestedWords) }

    private const val TAG = "AiCompletion"
    private const val MARK = "ai"
    private const val DEBOUNCE_MS = 150L
    private const val TIMEOUT_MS = 1500
    private val main = Handler(Looper.getMainLooper())
    private val network = Executors.newSingleThreadExecutor()
    @Volatile private var generation = 0
    private var pending: Runnable? = null

    fun cancel() {
        generation++
        pending?.let { main.removeCallbacks(it) }
        pending = null
    }

    /** Must be called on the main thread. [textBeforeCursor] is only read when a server is configured. */
    fun request(context: Context, base: SuggestedWords, textBeforeCursor: () -> CharSequence?,
                lang: String, allowed: Boolean, show: Show) {
        cancel()
        if (!allowed) return
        if (base.inputStyle == InputStyle.UPDATE_BATCH || base.inputStyle == InputStyle.APPLICATION_SPECIFIED) return
        val url = context.prefs().getString(Settings.PREF_AI_SERVER_URL, "")?.trim().orEmpty()
        if (url.isEmpty()) return
        val id = generation
        val task = Runnable {
            val text = textBeforeCursor()?.toString().orEmpty()
            if (text.isBlank()) return@Runnable
            network.execute {
                if (id != generation) return@execute
                val words = fetch(url, text, lang)
                if (words.isEmpty()) return@execute
                main.post {
                    if (id == generation && textBeforeCursor()?.toString().orEmpty() == text)
                        show.accept(merge(base, words))
                }
            }
        }
        pending = task
        main.postDelayed(task, DEBOUNCE_MS)
    }

    private fun fetch(url: String, text: String, lang: String): List<String> {
        var connection: HttpURLConnection? = null
        return try {
            connection = URL(url).openConnection() as HttpURLConnection
            connection.connectTimeout = TIMEOUT_MS
            connection.readTimeout = TIMEOUT_MS
            connection.requestMethod = "POST"
            connection.doOutput = true
            connection.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            val body = JSONObject().put("text", text).put("lang", lang).toString()
            connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            val answer = connection.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            val array = JSONObject(answer).getJSONArray("suggestions")
            (0 until minOf(array.length(), 3)).map { array.getString(it) }.filter { it.isNotBlank() }
        } catch (e: Exception) {
            Log.w(TAG, "completion request failed: ${e.javaClass.simpleName}")
            emptyList()
        } finally {
            connection?.disconnect()
        }
    }

    private fun merge(base: SuggestedWords, words: List<String>): SuggestedWords {
        val empty = base.isEmpty() || base is PunctuationSuggestions
        val list = if (empty) mutableListOf() else base.suggestedWordInfoList.filter { it.debugString != MARK }.toMutableList()
        val style = if (empty) InputStyle.PREDICTION else base.inputStyle
        val prediction = style == InputStyle.PREDICTION || style == InputStyle.BEGINNING_OF_SENTENCE_PREDICTION
        // never displace the typed word (0) or the autocorrection (1)
        var index = minOf(list.size, if (prediction) 0 else if (base.willAutoCorrect) 2 else 1)
        for (word in words) {
            if (list.any { it.word == word }) continue
            val info = SuggestedWordInfo(word, "", SuggestedWordInfo.MAX_SCORE,
                if (prediction) SuggestedWordInfo.KIND_PREDICTION else SuggestedWordInfo.KIND_CORRECTION,
                Dictionary.DICTIONARY_USER_TYPED, SuggestedWordInfo.NOT_AN_INDEX, SuggestedWordInfo.NOT_A_CONFIDENCE, null)
            info.debugString = MARK
            list.add(index++, info)
        }
        return SuggestedWords(list, null, if (empty) null else base.typedWordInfo, !empty && base.typedWordValid,
            !empty && base.willAutoCorrect, false, style, base.sequenceNumber)
    }
}
