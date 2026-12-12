package com.m55.camera

import android.content.Context
import com.m55.camera.engine.CaptureFormat
import com.m55.camera.engine.CaptureMode
import com.m55.camera.engine.ManualControlsState
import com.m55.camera.engine.WhiteBalanceMode
import org.json.JSONArray
import org.json.JSONObject

data class ProPreset(
    val id: String,
    val name: String,
    val builtIn: Boolean,
    val captureMode: CaptureMode,
    val captureFormat: CaptureFormat,
    val controls: ManualControlsState,
)

class ProPresetRepository(appContext: Context) {

    private val prefs = appContext.getSharedPreferences("m55_pro_presets", Context.MODE_PRIVATE)

    fun loadAll(): List<ProPreset> {
        val custom = loadCustom()
        return BUILT_IN_PRESETS + custom
    }

    fun saveCustomPreset(
        name: String,
        captureMode: CaptureMode,
        captureFormat: CaptureFormat,
        controls: ManualControlsState,
    ): List<ProPreset> {
        val cleanName = name.trim().take(40).ifEmpty { "Custom ${System.currentTimeMillis() % 1000}" }
        val custom = loadCustom().toMutableList()
        custom.add(
            ProPreset(
                id = "custom_${System.currentTimeMillis()}",
                name = cleanName,
                builtIn = false,
                captureMode = captureMode,
                captureFormat = captureFormat,
                controls = controls,
            ),
        )
        persistCustom(custom)
        return BUILT_IN_PRESETS + custom
    }

    fun deleteCustomPreset(id: String): List<ProPreset> {
        val updated = loadCustom().filterNot { it.id == id }
        persistCustom(updated)
        return BUILT_IN_PRESETS + updated
    }

    private fun loadCustom(): List<ProPreset> {
        val raw = runCatching { prefs.getString(KEY_CUSTOM, null) }.getOrNull() ?: return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            List(arr.length()) { i ->
                val obj = arr.getJSONObject(i)
                val mode = runCatching { CaptureMode.valueOf(obj.getString("mode")) }
                    .getOrDefault(CaptureMode.PHOTO)
                val format = runCatching { CaptureFormat.valueOf(obj.getString("format")) }
                    .getOrDefault(CaptureFormat.RAW_AND_JPEG)
                val wb = runCatching { WhiteBalanceMode.valueOf(obj.getString("wbMode")) }
                    .getOrDefault(WhiteBalanceMode.AUTO)

                ProPreset(
                    id = obj.getString("id"),
                    name = obj.getString("name").take(40),
                    builtIn = false,
                    captureMode = mode,
                    captureFormat = format,
                    controls = ManualControlsState(
                        iso = if (obj.isNull("iso")) null else obj.getInt("iso"),
                        exposureTimeNs = if (obj.isNull("expNs")) null else obj.getLong("expNs"),
                        focusDistance = if (obj.isNull("focus")) null else obj.getDouble("focus").toFloat(),
                        evIndex = obj.optInt("evIndex", 0),
                        wbMode = wb,
                        wbKelvin = obj.optInt("wbKelvin", 5200),
                        aeAfLocked = obj.optBoolean("locked", false),
                    ),
                )
            }
        }.getOrDefault(emptyList())
    }

    private fun persistCustom(list: List<ProPreset>) {
        val arr = JSONArray()
        for (p in list) {
            val obj = JSONObject().apply {
                put("id", p.id)
                put("name", p.name)
                put("mode", p.captureMode.name)
                put("format", p.captureFormat.name)
                put("iso", p.controls.iso ?: JSONObject.NULL)
                put("expNs", p.controls.exposureTimeNs ?: JSONObject.NULL)
                put("focus", p.controls.focusDistance?.toDouble() ?: JSONObject.NULL)
                put("evIndex", p.controls.evIndex)
                put("wbMode", p.controls.wbMode.name)
                put("wbKelvin", p.controls.wbKelvin)
                put("locked", p.controls.aeAfLocked)
            }
            arr.put(obj)
        }
        prefs.edit().putString(KEY_CUSTOM, arr.toString()).apply()
    }

    companion object {
        private const val KEY_CUSTOM = "custom_presets_json"

        val BUILT_IN_PRESETS = listOf(
            ProPreset(
                id = "builtin_astro",
                name = "Astro 6s",
                builtIn = true,
                captureMode = CaptureMode.PHOTO,
                captureFormat = CaptureFormat.RAW_AND_JPEG,
                controls = ManualControlsState(
                    iso = 800,
                    exposureTimeNs = 6_000_000_000L,
                    focusDistance = 0.0f,
                    wbMode = WhiteBalanceMode.MANUAL,
                    wbKelvin = 4200,
                ),
            ),
            ProPreset(
                id = "builtin_street",
                name = "Street 1/500",
                builtIn = true,
                captureMode = CaptureMode.PHOTO,
                captureFormat = CaptureFormat.RAW_AND_JPEG,
                controls = ManualControlsState(
                    iso = 400,
                    exposureTimeNs = 2_000_000L,
                    focusDistance = null,
                    wbMode = WhiteBalanceMode.AUTO,
                ),
            ),
            ProPreset(
                id = "builtin_lowlight",
                name = "Night Handheld",
                builtIn = true,
                captureMode = CaptureMode.NIGHT,
                captureFormat = CaptureFormat.RAW_AND_JPEG,
                controls = ManualControlsState(
                    iso = null,
                    exposureTimeNs = null,
                    focusDistance = null,
                    wbMode = WhiteBalanceMode.AUTO,
                ),
            ),
        )
    }
}
