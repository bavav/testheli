// SPDX-License-Identifier: GPL-3.0-only
package helium314.keyboard.latin

import android.content.Context
import android.content.res.Configuration
import helium314.keyboard.keyboard.Key
import helium314.keyboard.keyboard.Keyboard
import helium314.keyboard.keyboard.internal.keyboard_parser.floris.KeyCode
import helium314.keyboard.latin.utils.prefs
import org.json.JSONArray
import org.json.JSONObject

/**
 * Invisible per-letter touch zones. The server computes where the user really hits each letter,
 * the phone applies it locally, so typing never waits for the network. Main thread only.
 */
object TouchModel {
    private const val PREF_ZONES = "ai_touch_zones"
    private const val BATCH = 200
    private const val MAX_SHIFT = 0.33f
    private var loaded = false
    // offsets of the real touch centre, in key widths / heights
    private var portrait = emptyMap<Int, Pair<Float, Float>>()
    private var landscape = emptyMap<Int, Pair<Float, Float>>()
    private var taps = JSONArray()
    private var keys = JSONObject()
    private var keyboardOfBatch: Keyboard? = null
    private var batchIsLandscape = false

    private fun isLetter(code: Int) = code > 0 && Character.isLetter(code)

    // shifted keyboards have upper case codes for the same physical keys
    private fun letter(code: Int) = Character.toLowerCase(code)

    fun load(context: Context) {
        loaded = true
        val json = runCatching { JSONObject(context.prefs().getString(PREF_ZONES, "{}")!!) }.getOrDefault(JSONObject())
        portrait = parse(json.optJSONObject("portrait"))
        landscape = parse(json.optJSONObject("landscape"))
    }

    private fun parse(json: JSONObject?): Map<Int, Pair<Float, Float>> {
        if (json == null) return emptyMap()
        return json.keys().asSequence().mapNotNull { name ->
            val code = name.toIntOrNull() ?: return@mapNotNull null
            val pair = json.optJSONArray(name) ?: return@mapNotNull null
            val dx = pair.optDouble(0, 0.0).toFloat().coerceIn(-MAX_SHIFT, MAX_SHIFT)
            val dy = pair.optDouble(1, 0.0).toFloat().coerceIn(-MAX_SHIFT, MAX_SHIFT)
            code to (dx to dy)
        }.toMap()
    }

    /** Returns the letter whose learned centre is closest to the touch. Other keys are never changed. */
    @JvmStatic
    fun adjust(keyboard: Keyboard, x: Int, y: Int, hit: Key?): Key? {
        if (hit == null || !isLetter(hit.code)) return hit
        val isLandscape = keyboard.mOccupiedWidth > keyboard.mOccupiedHeight * 2
        val zones = if (isLandscape) landscape else portrait
        if (zones.isEmpty()) return hit
        return keyboard.getNearestKeys(x, y).filter { isLetter(it.code) }.minByOrNull { key ->
            val box = key.hitBox
            val (dx, dy) = zones[letter(key.code)] ?: (0f to 0f)
            val distanceX = (x - box.exactCenterX()) / box.width() - dx
            val distanceY = (y - box.exactCenterY()) / box.height() - dy
            distanceX * distanceX + distanceY * distanceY
        } ?: hit
    }

    /** Remembers a tap on the letters keyboard. Nothing is kept in password fields or incognito. */
    @JvmStatic
    fun record(context: Context, keyboard: Keyboard, key: Key, x: Int, y: Int) {
        if (!loaded) load(context)
        if (!AiCompletion.loggingAllowed || AiCompletion.serverUrl(context).isEmpty()) return
        if (!keyboard.mId.element.isAlphabet) return
        if (keyboard !== keyboardOfBatch) {
            keyboardOfBatch = keyboard
            val newKeys = JSONObject()
            for (k in keyboard.sortedKeys) {
                if (!isLetter(k.code)) continue
                val box = k.hitBox
                newKeys.put(letter(k.code).toString(), JSONArray(listOf(box.exactCenterX().toDouble(),
                    box.exactCenterY().toDouble(), box.width(), box.height())))
            }
            // only another language or size starts a new batch, shift does not
            if (newKeys.toString() != keys.toString()) {
                flush(context)
                keys = newKeys
                batchIsLandscape = keyboard.mOccupiedWidth > keyboard.mOccupiedHeight * 2
            }
        }
        // letters by code, delete as 0, everything else as -1 (needed to spot corrections)
        val code = if (isLetter(key.code)) letter(key.code) else if (key.code == KeyCode.DELETE) 0 else -1
        taps.put(JSONArray(listOf(code, x, y)))
        if (taps.length() >= BATCH) flush(context)
    }

    /** Sends the collected taps and fetches fresh zones. */
    fun flush(context: Context) {
        if (taps.length() == 0) return
        val batch = JSONObject().put("landscape", batchIsLandscape).put("keys", keys).put("taps", taps)
        taps = JSONArray()
        val url = AiCompletion.serverUrl(context)
        if (url.isEmpty()) return
        val appContext = context.applicationContext
        AiCompletion.send(url, batch, "/taps")
        AiCompletion.fetchZones(url) { answer ->
            appContext.prefs().edit().putString(PREF_ZONES, answer).apply()
            load(appContext)
        }
    }
}
