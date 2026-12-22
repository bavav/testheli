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
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID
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
    private val feedbackSender = Executors.newSingleThreadExecutor()
    // one session per input view, so the server can tell which observations belong together
    private var session = UUID.randomUUID().toString()
    var loggingAllowed = false
        private set
    private var lastText = ""

    fun cancel() {
        generation++
        pending?.let { main.removeCallbacks(it) }
        pending = null
    }

    /**
     * Remembers the text as it is typed. When the field gets emptied (usually because the message
     * was sent) or closed, the last remembered text is reported as the final one.
     */
    fun observe(context: Context, textBeforeCursor: CharSequence?, allowed: Boolean) {
        if (!allowed) {
            lastText = ""
            return
        }
        val text = textBeforeCursor?.toString() ?: return // null: selection or unknown, keep what we have
        if (text.isBlank()) sendFinal(context)
        else lastText = text
    }

    private fun sendFinal(context: Context) {
        val text = lastText
        lastText = ""
        val url = serverUrl(context)
        if (text.isBlank() || url.isEmpty()) return
        send(url, JSONObject().put("type", "final").put("session", session).put("text", text))
    }

    fun endSession(context: Context) {
        TouchModel.flush(context)
        TouchModel.load(context)
        sendFinal(context)
        cancel()
        loggingAllowed = false
        session = UUID.randomUUID().toString()
    }

    /** The user tapped a suggestion (from the model or from the dictionary). */
    fun picked(context: Context, textBeforeCursor: CharSequence?, word: SuggestedWordInfo, strip: SuggestedWords) {
        if (!loggingAllowed) return
        val url = serverUrl(context)
        if (url.isEmpty()) return
        send(url, JSONObject().put("type", "pick").put("session", session)
            .put("text", textBeforeCursor?.toString().orEmpty())
            .put("word", word.word).put("from_ai", word.debugString == MARK)
            .put("strip", JSONArray(strip.suggestedWordInfoList.map { it.word })))
    }

    fun serverUrl(context: Context) =
        context.prefs().getString(Settings.PREF_AI_SERVER_URL, "")?.trim().orEmpty()

    fun send(completeUrl: String, event: JSONObject, path: String = "/feedback") {
        val url = completeUrl.removeSuffix("/complete") + path
        event.put("time", System.currentTimeMillis())
        feedbackSender.execute {
            var connection: HttpURLConnection? = null
            try {
                connection = URL(url).openConnection() as HttpURLConnection
                connection.connectTimeout = TIMEOUT_MS
                connection.readTimeout = TIMEOUT_MS
                connection.requestMethod = "POST"
                connection.doOutput = true
                connection.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                connection.outputStream.use { it.write(event.toString().toByteArray(Charsets.UTF_8)) }
                connection.responseCode
            } catch (e: Exception) {
                Log.w(TAG, "feedback not sent: ${e.javaClass.simpleName}")
            } finally {
                connection?.disconnect()
            }
        }
    }

    /** Queued after the taps, so the answer already includes them. */
    fun fetchZones(completeUrl: String, onAnswer: (String) -> Unit) {
        val url = completeUrl.removeSuffix("/complete") + "/zones"
        feedbackSender.execute {
            var connection: HttpURLConnection? = null
            try {
                connection = URL(url).openConnection() as HttpURLConnection
                connection.connectTimeout = TIMEOUT_MS
                connection.readTimeout = TIMEOUT_MS
                val answer = connection.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                JSONObject(answer) // reject anything that is not JSON
                main.post { onAnswer(answer) }
            } catch (e: Exception) {
                Log.w(TAG, "touch zones not received: ${e.javaClass.simpleName}")
            } finally {
                connection?.disconnect()
            }
        }
    }

    /** Must be called on the main thread. [textBeforeCursor] is only read when a server is configured. */
    fun request(context: Context, base: SuggestedWords, textBeforeCursor: () -> CharSequence?,
                lang: String, allowed: Boolean, show: Show) {
        cancel()
        loggingAllowed = allowed
        observe(context, if (allowed) textBeforeCursor() else null, allowed)
        if (!allowed) return
        if (base.inputStyle == InputStyle.UPDATE_BATCH || base.inputStyle == InputStyle.APPLICATION_SPECIFIED) return
        val url = serverUrl(context)
        if (url.isEmpty()) return
        val id = generation
        val currentSession = session
        val task = Runnable {
            val text = textBeforeCursor()?.toString().orEmpty()
            if (text.isBlank()) return@Runnable
            network.execute {
                if (id != generation) return@execute
                val words = fetch(url, text, lang, currentSession)
                if (words.isEmpty()) return@execute
                main.post {
                    if (id == generation && textBeforeCursor()?.toString().orEmpty() == text) {
                        show.accept(merge(base, words))
                        // only what really appeared on screen counts for training
                        send(url, JSONObject().put("type", "shown").put("session", currentSession)
                            .put("text", text).put("suggestions", JSONArray(words)))
                    }
                }
            }
        }
        pending = task
        main.postDelayed(task, DEBOUNCE_MS)
    }

    private fun fetch(url: String, text: String, lang: String, session: String): List<String> {
        var connection: HttpURLConnection? = null
        return try {
            connection = URL(url).openConnection() as HttpURLConnection
            connection.connectTimeout = TIMEOUT_MS
            connection.readTimeout = TIMEOUT_MS
            connection.requestMethod = "POST"
            connection.doOutput = true
            connection.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            val body = JSONObject().put("text", text).put("lang", lang).put("session", session).toString()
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
