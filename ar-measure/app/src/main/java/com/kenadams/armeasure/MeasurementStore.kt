package com.kenadams.armeasure

import android.content.Context
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.util.LinkedList

/**
 * One saved measurement record. [detail] carries a composite readout
 * (e.g. room "W x L - area - perimeter" or object "W x H x T") when the
 * single [valueMeters] number is not the whole story.
 */
data class HistoryItem(
    val timestamp: Long,
    val type: String,
    val valueMeters: Double,
    val detail: String? = null,
)

/**
 * Persists completed measurements to SharedPreferences as a JSON array.
 * Capped at [MAX_ITEMS] entries, oldest dropped first.
 */
class MeasurementStore(context: Context) {

    private val prefs =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun save(type: String, valueMeters: Double, timestamp: Long) {
        save(type, valueMeters, timestamp, null)
    }

    fun save(type: String, valueMeters: Double, timestamp: Long, detail: String?) {
        try {
            val arr = loadArray()
            val obj = JSONObject()
                .put("t", timestamp)
                .put("ty", type)
                .put("v", valueMeters)
            if (detail != null) obj.put("d", detail)
            arr.put(obj)
            while (arr.length() > MAX_ITEMS) {
                arr.remove(0)
            }
            prefs.edit().putString(KEY, arr.toString()).apply()
        } catch (e: Exception) {
            Log.w(TAG, "Failed to save measurement", e)
        }
    }

    fun loadAll(): List<HistoryItem> {
        val items = LinkedList<HistoryItem>()
        try {
            val arr = loadArray()
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                items.add(
                    HistoryItem(
                        timestamp = o.optLong("t"),
                        type = o.optString("ty"),
                        valueMeters = o.optDouble("v"),
                        detail = if (o.has("d")) o.optString("d") else null
                    )
                )
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to load measurements", e)
        }
        return items
    }

    fun clearAll() {
        prefs.edit().remove(KEY).apply()
    }

    private fun loadArray(): JSONArray {
        val raw = prefs.getString(KEY, null) ?: return JSONArray()
        return JSONArray(raw)
    }

    companion object {
        private const val TAG = "MeasurementStore"
        private const val PREFS_NAME = "ar_measure_history"
        private const val KEY = "measurements"
        private const val MAX_ITEMS = 200
    }
}
