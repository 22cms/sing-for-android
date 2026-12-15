package org.francasio.sing.provider

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.pm.ApplicationInfo
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Looper
import android.util.Log
import java.util.concurrent.Executors
import kotlin.properties.ReadWriteProperty
import kotlin.reflect.KProperty

object SingSettings {
    const val ACTION_SETTINGS_UPDATE = "org.francasio.sing.SETTINGS_UPDATE"
    const val ACTION_REQUEST_SETTINGS = "org.francasio.sing.REQUEST_SETTINGS"

    const val KEY_PRESERVE_SIDE = "preserve_side"
    const val KEY_TWO_WAY_SLIDER = "two_way_slider"
    const val KEY_CENTER_GROUP_LYRICS = "center_group_lyrics"
    const val KEY_BLUR_UNFOCUSED_LYRICS = "blur_unfocused_lyrics"
    const val KEY_ENGLISH_TRANSLATION_FALLBACK = "english_translation_fallback"
    const val KEY_THIRD_PARTY_LYRICS = "third_party_lyrics"
    const val KEY_SPICY_LYRICS_KEY = "spicy_lyrics_key"
    const val KEY_LYRICS_TRANSLATION = "lyrics_translation"
    const val KEY_GEMINI_TRANSLATION = "gemini_translation"
    const val KEY_GEMINI_API_KEY = "gemini_api_key"
    const val KEY_GEMINI_MODEL = "gemini_model"
    const val KEY_THREAD_COUNT = "thread_count"
    const val KEY_ECO_MODE = "eco_mode"
    const val KEY_MNN_LOW_PRECISION = "mnn_low_precision"
    const val KEY_HARDWARE_TARGET = "hardware_target"
    const val KEY_FORCE_CPU = "force_cpu"
    const val KEY_SELECTED_MODEL = "selected_model"
    const val KEY_HAS_DOWNLOADED_MODELS = "has_downloaded_models"

    const val TARGET_NPU = "NPU"
    const val TARGET_GPU = "GPU"
    const val TARGET_NNAPI = "NNAPI"
    const val TARGET_CPU = "CPU"
    const val KEY_ALLOW_ZERO_FLOOR = "allow_zero_floor"
    const val KEY_SMOOTH_VOCAL_RAMP = "smooth_vocal_ramp"
    const val KEY_PITCH_SEMITONES = "pitch_semitones"
    const val KEY_ENABLE_PITCH_SHIFTING = "enable_pitch_shifting"
    const val KEY_PRESERVE_VOCAL_FORMANTS = "preserve_vocal_formants"
    const val KEY_PITCH_SHIFT_ECO_MODE = "pitch_shift_eco_mode"
    const val KEY_USE_LATIN_NOTATION = "use_latin_notation"
    const val KEY_PITCH_SINGLE_ROW_MODE = "pitch_single_row_mode"
    const val KEY_FORCE_SONG_ELIGIBILITY = "force_song_eligibility"
    const val KEY_MATERIAL_YOU = "material_you"
    const val KEY_BACK_TIP_LEARNED = "back_tip_learned"
    const val KEY_QNN_UNMAPPED_SOC_MODE = "qnn_unmapped_soc_mode"
    const val QNN_UNMAPPED_ALL_SKELETONS = "all_skeletons"
    const val QNN_UNMAPPED_STANDARD_ORT = "standard_ort"
    const val KEY_FORCE_UNKNOWN_QCOM_SOC_STATE = "force_unknown_qcom_soc_state"
    const val KEY_FORCE_NO_HTP_SOC_STATE = "force_no_htp_soc_state"
    const val KEY_FORCE_HTP_FP16_SUPPORTED = "force_htp_fp16_supported"
    const val KEY_HTP_FP16_RUNTIME_SUPPORTED = "htp_fp16_runtime_supported"
    const val KEY_DEBUG_MODEL_FETCHING = "debug_model_fetching"
    const val KEY_ACTIVE_PROVIDER = "active_provider"

    const val ENGINE_ONNX = "onnx"
    const val ENGINE_LITERT = "litert"
    const val ENGINE_NATIVE = "native"
    const val ENGINE_MNN = "mnn"

    const val KEY_HEARTBEAT_TIME = "heartbeat_time"
    const val KEY_HEARTBEAT_MANAGER = "heartbeat_manager"
    private const val KEY_HEARTBEAT_ENGINE_VERSION = "heartbeat_engine_version"

    const val METHOD_GET_SETTINGS = "getSettings"
    const val METHOD_SET_SETTING = "setSetting"
    const val METHOD_HEARTBEAT = "heartbeat"

    const val DEFAULT_MODEL_ID = ""
    private const val MODULE_PACKAGE = "org.francasio.sing"
    private const val PREFS_MODULE = "apple_sing_settings"
    private const val PREFS_CACHE = "apple_sing_cache"
    private const val TAG = "AppleSing_Settings"

    var isDebugOverride: Boolean? = null

    fun isDebug(context: Context?): Boolean {
        isDebugOverride?.let { return it }
        if (context == null) return debugModelFetching
        return getDebugModelFetching(context)
    }

    val isArm64: Boolean
        get() = Build.SUPPORTED_ABIS.firstOrNull()?.startsWith("arm64") == true

    fun sanitizeModelId(id: String?): String = when (id) {
        "apple_sing", "apple_sing_fp16", "apple_sing_onnx_fp16", "apple_sing_onnx_fp32",
        "apple_sing_tflite", "apple_sing_litert", "apple_sing_litert_fp32" -> "apple_sing_native_fp32"
        "kim_inst", "kim_inst_fp16" -> "kim_inst_onnx_fp16"
        "kim_inst_tflite", "kim_inst_litert", "kim_inst_litert_fp32" -> "kim_inst_onnx_fp32"
        "onnx_fp16", "uvr_mdxnet_fp16", "uvr_mdxnet_mixed" -> "uvr_mdxnet_1_9703_onnx_fp16"
        "litert_fp32", "uvr_mdxnet_litert", "litert_fp16", "uvr_mdxnet_1_9703_litert_fp32" -> "uvr_mdxnet_1_9703_onnx_fp32"
        "onnx_fp32", "uvr_mdxnet_fp32" -> "uvr_mdxnet_1_9703_onnx_fp32"
        "onnx_voc_ft", "onnx_voc_ft_fp32", "litert_voc_ft" -> "apple_sing_native_fp32"
        null, "" -> ""
        else -> id
    }

    // --- Data-driven setting registry ---

    private sealed class SettingSpec<T>(
        val key: String,
        val default: T,
        val synced: Boolean = true
    ) : ReadWriteProperty<Any?, T> {
        @Volatile
        var value: T = default

        override fun getValue(thisRef: Any?, property: KProperty<*>): T = value
        override fun setValue(thisRef: Any?, property: KProperty<*>, value: T) {
            this.value = value
        }

        abstract fun readPrefs(prefs: SharedPreferences, context: Context?, fromCache: Boolean)
        abstract fun writePrefs(editor: SharedPreferences.Editor)
        abstract fun writeBundle(bundle: Bundle)
        abstract fun writeIntent(intent: Intent)
        abstract fun readBundle(bundle: Bundle)
    }

    private class BoolSpec(
        key: String,
        default: Boolean,
        val cacheDefault: Boolean = default,
        val dynamicDefault: ((Context) -> Boolean)? = null,
        synced: Boolean = true
    ) : SettingSpec<Boolean>(key, default, synced) {
        override fun readPrefs(prefs: SharedPreferences, context: Context?, fromCache: Boolean) {
            value = if (dynamicDefault != null && context != null && !prefs.contains(key)) {
                dynamicDefault.invoke(context)
            } else {
                prefs.getBoolean(key, if (fromCache) cacheDefault else default)
            }
        }

        override fun writePrefs(editor: SharedPreferences.Editor) { editor.putBoolean(key, value) }
        override fun writeBundle(bundle: Bundle) { bundle.putBoolean(key, value) }
        override fun writeIntent(intent: Intent) { intent.putExtra(key, value) }
        override fun readBundle(bundle: Bundle) { value = bundle.getBoolean(key, value) }
    }

    private class IntSpec(
        key: String,
        default: Int,
        synced: Boolean = true
    ) : SettingSpec<Int>(key, default, synced) {
        override fun readPrefs(prefs: SharedPreferences, context: Context?, fromCache: Boolean) {
            value = prefs.getInt(key, default)
        }

        override fun writePrefs(editor: SharedPreferences.Editor) { editor.putInt(key, value) }
        override fun writeBundle(bundle: Bundle) { bundle.putInt(key, value) }
        override fun writeIntent(intent: Intent) { intent.putExtra(key, value) }
        override fun readBundle(bundle: Bundle) { value = bundle.getInt(key, value) }
    }

    private class StringSpec(
        key: String,
        default: String,
        val sanitize: (String?) -> String = { it ?: "" }
    ) : SettingSpec<String>(key, default) {
        override fun readPrefs(prefs: SharedPreferences, context: Context?, fromCache: Boolean) {
            value = sanitize(prefs.getString(key, default))
        }

        override fun writePrefs(editor: SharedPreferences.Editor) { editor.putString(key, value) }
        override fun writeBundle(bundle: Bundle) { bundle.putString(key, value) }
        override fun writeIntent(intent: Intent) { intent.putExtra(key, value) }
        override fun readBundle(bundle: Bundle) { value = sanitize(bundle.getString(key, value)) }
    }

    private val specs = mutableListOf<SettingSpec<*>>()
    private val specsByKey = mutableMapOf<String, SettingSpec<*>>()

    private fun <S : SettingSpec<*>> register(spec: S): S {
        specs.add(spec)
        specsByKey[spec.key] = spec
        return spec
    }

    private fun boolSetting(
        key: String,
        default: Boolean,
        cacheDefault: Boolean = default,
        dynamicDefault: ((Context) -> Boolean)? = null,
        synced: Boolean = true
    ) = register(BoolSpec(key, default, cacheDefault, dynamicDefault, synced))

    private fun intSetting(key: String, default: Int, synced: Boolean = true) =
        register(IntSpec(key, default, synced))

    private fun stringSetting(
        key: String,
        default: String = "",
        sanitize: (String?) -> String = { it ?: "" }
    ) = register(StringSpec(key, default, sanitize))

    // --- Registered settings (single source of truth) ---

    var preserveSide: Boolean by boolSetting(KEY_PRESERVE_SIDE, false)
    var twoWaySlider: Boolean by boolSetting(KEY_TWO_WAY_SLIDER, false)
    var centerGroupLyrics: Boolean by boolSetting(KEY_CENTER_GROUP_LYRICS, false, cacheDefault = true)
    var blurUnfocusedLyrics: Boolean by boolSetting(KEY_BLUR_UNFOCUSED_LYRICS, false, cacheDefault = true)
    var englishTranslationFallback: Boolean by boolSetting(KEY_ENGLISH_TRANSLATION_FALLBACK, true)
    var thirdPartyLyrics: Boolean by boolSetting(KEY_THIRD_PARTY_LYRICS, false)
    var spicyLyricsKey: String by stringSetting(
        KEY_SPICY_LYRICS_KEY,
        sanitize = { it?.trim().orEmpty() }
    )
    var lyricsTranslation: Boolean by boolSetting(KEY_LYRICS_TRANSLATION, false)
    var geminiTranslation: Boolean by boolSetting(KEY_GEMINI_TRANSLATION, false)
    var geminiApiKey: String by stringSetting(
        KEY_GEMINI_API_KEY,
        sanitize = { it?.trim().orEmpty() }
    )
    var geminiModel: String by stringSetting(
        KEY_GEMINI_MODEL,
        org.francasio.sing.lyrics.LyricsTranslator.DEFAULT_MODEL,
        sanitize = {
            it?.trim().orEmpty().ifEmpty { org.francasio.sing.lyrics.LyricsTranslator.DEFAULT_MODEL }
        }
    )
    var threadCount: Int by intSetting(KEY_THREAD_COUNT, 4)
    var ecoMode: Boolean by boolSetting(KEY_ECO_MODE, true)
    var mnnLowPrecision: Boolean by boolSetting(KEY_MNN_LOW_PRECISION, true)
    var hardwareTarget: String by stringSetting(KEY_HARDWARE_TARGET, TARGET_NPU)
    var selectedModelId: String by stringSetting(KEY_SELECTED_MODEL, DEFAULT_MODEL_ID, ::sanitizeModelId)
    var hasDownloadedModels: Boolean by boolSetting(KEY_HAS_DOWNLOADED_MODELS, false)
    var allowZeroFloor: Boolean by boolSetting(KEY_ALLOW_ZERO_FLOOR, false)
    var smoothVocalRamp: Boolean by boolSetting(KEY_SMOOTH_VOCAL_RAMP, true)
    var pitchSemitones: Int by intSetting(KEY_PITCH_SEMITONES, 0, synced = false)
    var enablePitchShifting: Boolean by boolSetting(KEY_ENABLE_PITCH_SHIFTING, false)
    var preserveVocalFormants: Boolean by boolSetting(KEY_PRESERVE_VOCAL_FORMANTS, false)
    var pitchShiftEcoMode: Boolean by boolSetting(KEY_PITCH_SHIFT_ECO_MODE, false)
    var useLatinNotation: Boolean by boolSetting(KEY_USE_LATIN_NOTATION, false)
    var pitchSingleRowMode: Boolean by boolSetting(KEY_PITCH_SINGLE_ROW_MODE, false)
    var forceSongEligibility: Boolean by boolSetting(KEY_FORCE_SONG_ELIGIBILITY, false)
    var materialYou: Boolean by boolSetting(KEY_MATERIAL_YOU, true, synced = false)
    var backTipLearned: Boolean by boolSetting(KEY_BACK_TIP_LEARNED, false, synced = false)
    var qnnUnmappedSocMode: String by stringSetting(KEY_QNN_UNMAPPED_SOC_MODE)
    var forceUnknownQcomSocState: Boolean by boolSetting(KEY_FORCE_UNKNOWN_QCOM_SOC_STATE, false)
    var forceNoQnnSocState: Boolean by boolSetting(KEY_FORCE_NO_HTP_SOC_STATE, false)
    var forceHtpFp16SupportedState: Boolean by boolSetting(KEY_FORCE_HTP_FP16_SUPPORTED, false)
    var htpFp16RuntimeSupported: String by stringSetting(KEY_HTP_FP16_RUNTIME_SUPPORTED)
    var debugModelFetching: Boolean by boolSetting(
        KEY_DEBUG_MODEL_FETCHING,
        default = false,
        dynamicDefault = { ctx -> (ctx.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0 }
    )

    val booleanKeys: Set<String> by lazy {
        specs.filterIsInstance<BoolSpec>().mapTo(linkedSetOf(KEY_FORCE_CPU)) { it.key }
    }

    var forceCpu: Boolean
        get() = hardwareTarget == TARGET_CPU
        set(value) {
            hardwareTarget = if (value) TARGET_CPU else TARGET_NPU
        }

    // --- Non-synced / runtime & heartbeat state ---

    /** Session state: pitch shifting is engaged in the player ( RubberBand stays warm even at 0 st). */
    @Volatile var pitchShiftEngaged: Boolean = false

    @Volatile var lastHeartbeatTime: Long = 0L
    @Volatile var lastHeartbeatManager: String? = null
    @Volatile var resolvedModulePath: String? = null
    @Volatile var activeProvider: String = ""
    @Volatile var moduleReachable: Boolean = false
    @Volatile var moduleVersion: String? = null

    var onLocalSettingsChanged: (() -> Unit)? = null
    private var onChangeCallback: (() -> Unit)? = null
    private var settingsSyncRetryCount = 0
    private val asyncExecutor = Executors.newSingleThreadExecutor()

    private fun prefsNameFor(context: Context): String =
        if (context.packageName == MODULE_PACKAGE) PREFS_MODULE else PREFS_CACHE

    private fun resolveTarget(prefs: SharedPreferences, fallbackCpu: Boolean): String =
        prefs.getString(KEY_HARDWARE_TARGET, null) ?: if (fallbackCpu) TARGET_CPU else TARGET_NPU

    // Called by MainActivity (module app) & SingSettingsProvider
    fun loadLocal(context: Context) {
        val prefs = context.getSharedPreferences(PREFS_MODULE, Context.MODE_PRIVATE)
        for (spec in specs) {
            spec.readPrefs(prefs, context, fromCache = false)
        }
        hardwareTarget = resolveTarget(prefs, prefs.getBoolean(KEY_FORCE_CPU, false))
        if (selectedModelId.isNotEmpty()) {
            org.francasio.sing.util.ModelLoader.loadSelectedModel(context)
        }
        lastHeartbeatTime = prefs.getLong(KEY_HEARTBEAT_TIME, 0L)
        lastHeartbeatManager = prefs.getString(KEY_HEARTBEAT_MANAGER, null)
        moduleVersion = prefs.getString(KEY_HEARTBEAT_ENGINE_VERSION, null)
        activeProvider = prefs.getString(KEY_ACTIVE_PROVIDER, "") ?: ""
    }

    fun loadCached(context: Context) {
        val prefs = context.getSharedPreferences(PREFS_CACHE, Context.MODE_PRIVATE)
        for (spec in specs) {
            if (spec.synced) {
                spec.readPrefs(prefs, context = null, fromCache = true)
            }
        }
        hardwareTarget = resolveTarget(prefs, prefs.getBoolean(KEY_FORCE_CPU, false))
    }

    private fun readBoolFlag(context: Context?, spec: BoolSpec, stickyTrue: Boolean = true): Boolean {
        if (stickyTrue && spec.value) return true
        if (context == null) return spec.value
        val prefs = context.getSharedPreferences(prefsNameFor(context), Context.MODE_PRIVATE)
        spec.readPrefs(prefs, context, fromCache = prefsNameFor(context) == PREFS_CACHE)
        return spec.value
    }

    private fun writeBoolFlag(context: Context, spec: BoolSpec, enabled: Boolean) {
        spec.value = enabled
        context.getSharedPreferences(prefsNameFor(context), Context.MODE_PRIVATE)
            .edit().putBoolean(spec.key, enabled).apply()
        broadcastSettings(context)
        onLocalSettingsChanged?.invoke()
    }

    fun getForceUnknownQcomSocState(context: Context?): Boolean =
        readBoolFlag(context, specsByKey[KEY_FORCE_UNKNOWN_QCOM_SOC_STATE] as BoolSpec)

    fun setForceUnknownQcomSocState(context: Context, enabled: Boolean) =
        writeBoolFlag(context, specsByKey[KEY_FORCE_UNKNOWN_QCOM_SOC_STATE] as BoolSpec, enabled)

    fun getForceHtpFp16SupportedState(context: Context?): Boolean =
        readBoolFlag(context, specsByKey[KEY_FORCE_HTP_FP16_SUPPORTED] as BoolSpec)

    fun setForceHtpFp16SupportedState(context: Context, enabled: Boolean) =
        writeBoolFlag(context, specsByKey[KEY_FORCE_HTP_FP16_SUPPORTED] as BoolSpec, enabled)

    fun getForceNoQnnSocState(context: Context?): Boolean =
        readBoolFlag(context, specsByKey[KEY_FORCE_NO_HTP_SOC_STATE] as BoolSpec)

    fun setForceNoQnnSocState(context: Context, enabled: Boolean) =
        writeBoolFlag(context, specsByKey[KEY_FORCE_NO_HTP_SOC_STATE] as BoolSpec, enabled)

    fun getDebugModelFetching(context: Context?): Boolean =
        readBoolFlag(context, specsByKey[KEY_DEBUG_MODEL_FETCHING] as BoolSpec, stickyTrue = false)

    fun setDebugModelFetching(context: Context, enabled: Boolean) =
        writeBoolFlag(context, specsByKey[KEY_DEBUG_MODEL_FETCHING] as BoolSpec, enabled)

    fun getHtpFp16RuntimeSupported(context: Context?): Boolean? {
        if (htpFp16RuntimeSupported.isEmpty() && context != null) {
            val prefs = context.getSharedPreferences(prefsNameFor(context), Context.MODE_PRIVATE)
            htpFp16RuntimeSupported = prefs.getString(KEY_HTP_FP16_RUNTIME_SUPPORTED, "") ?: ""
        }
        return when (htpFp16RuntimeSupported) {
            "true" -> true
            "false" -> false
            else -> null
        }
    }

    fun setHtpFp16RuntimeSupported(context: Context, supported: Boolean) {
        val raw = if (supported) "true" else "false"
        if (htpFp16RuntimeSupported == raw) return
        htpFp16RuntimeSupported = raw
        context.getSharedPreferences(prefsNameFor(context), Context.MODE_PRIVATE)
            .edit().putString(KEY_HTP_FP16_RUNTIME_SUPPORTED, raw).apply()
        broadcastSettings(context)
        onLocalSettingsChanged?.invoke()
    }

    fun getQnnUnmappedSocMode(context: Context): String {
        if (qnnUnmappedSocMode.isNotEmpty()) return qnnUnmappedSocMode
        val prefs = context.getSharedPreferences(prefsNameFor(context), Context.MODE_PRIVATE)
        val mode = prefs.getString(KEY_QNN_UNMAPPED_SOC_MODE, "") ?: ""
        if (mode.isNotEmpty()) {
            qnnUnmappedSocMode = mode
            return mode
        }
        if (context.packageName != MODULE_PACKAGE) {
            try {
                val uri = Uri.parse("content://org.francasio.sing.provider")
                val bundle = context.contentResolver.call(uri, METHOD_GET_SETTINGS, null, null)
                val provMode = bundle?.getString(KEY_QNN_UNMAPPED_SOC_MODE)
                if (!provMode.isNullOrEmpty()) {
                    qnnUnmappedSocMode = provMode
                    prefs.edit().putString(KEY_QNN_UNMAPPED_SOC_MODE, provMode).apply()
                    return provMode
                }
            } catch (t: Throwable) {
                Log.w(TAG, "Failed querying qnnUnmappedSocMode from provider: ${t.message}")
            }
        }
        return ""
    }

    fun setQnnUnmappedSocMode(context: Context, mode: String) {
        qnnUnmappedSocMode = mode
        context.getSharedPreferences(prefsNameFor(context), Context.MODE_PRIVATE)
            .edit().putString(KEY_QNN_UNMAPPED_SOC_MODE, mode).apply()
        broadcastSettings(context)
        onLocalSettingsChanged?.invoke()
    }

    fun saveHeartbeat(
        context: Context,
        timestamp: Long,
        manager: String? = null,
        activeProvider: String? = null,
        engineVersion: String? = null
    ) {
        lastHeartbeatTime = timestamp
        moduleVersion = engineVersion?.takeIf { it.isNotBlank() }
        if (manager != null) lastHeartbeatManager = manager
        if (!activeProvider.isNullOrEmpty()) this.activeProvider = activeProvider
        try {
            val prefs = context.getSharedPreferences(PREFS_MODULE, Context.MODE_PRIVATE)
            val editor = prefs.edit().putLong(KEY_HEARTBEAT_TIME, timestamp)
                .putString(KEY_HEARTBEAT_ENGINE_VERSION, moduleVersion)
            if (manager != null) editor.putString(KEY_HEARTBEAT_MANAGER, manager)
            if (!activeProvider.isNullOrEmpty()) editor.putString(KEY_ACTIVE_PROVIDER, activeProvider)
            editor.apply()
        } catch (_: Throwable) {}
    }

    fun isHeartbeatActive(context: Context): Boolean {
        val now = System.currentTimeMillis()
        if (lastHeartbeatTime > 0 && (now - lastHeartbeatTime) < 120_000) return true
        val prefs = context.getSharedPreferences(PREFS_MODULE, Context.MODE_PRIVATE)
        val ts = prefs.getLong(KEY_HEARTBEAT_TIME, 0L)
        if (ts > 0 && (now - ts) < 120_000) {
            lastHeartbeatTime = ts
            lastHeartbeatManager = prefs.getString(KEY_HEARTBEAT_MANAGER, null)
            return true
        }
        return false
    }

    fun getHeartbeatManagerInfo(context: Context): String? {
        val manager = lastHeartbeatManager ?: run {
            val prefs = context.getSharedPreferences(PREFS_MODULE, Context.MODE_PRIVATE)
            prefs.getString(KEY_HEARTBEAT_MANAGER, null)
        } ?: return null

        val ts = if (lastHeartbeatTime > 0) lastHeartbeatTime else {
            val prefs = context.getSharedPreferences(PREFS_MODULE, Context.MODE_PRIVATE)
            prefs.getLong(KEY_HEARTBEAT_TIME, 0L)
        }
        return if ((System.currentTimeMillis() - ts) < 120_000) "$manager (Active)" else manager
    }

    fun saveLocal(context: Context, key: String, value: Boolean) {
        val prefs = context.getSharedPreferences(PREFS_MODULE, Context.MODE_PRIVATE)
        prefs.edit().putBoolean(key, value).apply()
        if (key == KEY_FORCE_CPU) {
            forceCpu = value
            prefs.edit().putString(KEY_HARDWARE_TARGET, hardwareTarget).apply()
        } else {
            (specsByKey[key] as? BoolSpec)?.value = value
        }
        onLocalSettingsChanged?.invoke()
    }

    fun setBackTipLearned(context: Context, learned: Boolean = true) =
        saveLocal(context, KEY_BACK_TIP_LEARNED, learned)

    fun setMaterialYou(context: Context, enabled: Boolean) =
        saveLocal(context, KEY_MATERIAL_YOU, enabled)

    fun saveLocalString(context: Context, key: String, value: String) {
        val prefs = context.getSharedPreferences(PREFS_MODULE, Context.MODE_PRIVATE)
        prefs.edit().putString(key, value).apply()
        (specsByKey[key] as? StringSpec)?.let { it.value = it.sanitize(value) }
        when (key) {
            KEY_SELECTED_MODEL -> {
                if (value.isNotEmpty()) {
                    org.francasio.sing.util.ModelLoader.findCatalogModel(value)?.let {
                        org.francasio.sing.util.ModelLoader.saveSelectedModel(context, it)
                    }
                } else {
                    org.francasio.sing.util.ModelLoader.clearSelectedModel(context)
                }
            }
            KEY_HARDWARE_TARGET -> {
                prefs.edit().putBoolean(KEY_FORCE_CPU, value == TARGET_CPU).apply()
            }
        }
        onLocalSettingsChanged?.invoke()
    }

    fun saveLocalInt(context: Context, key: String, value: Int) {
        val prefs = context.getSharedPreferences(PREFS_MODULE, Context.MODE_PRIVATE)
        prefs.edit().putInt(key, value).apply()
        (specsByKey[key] as? IntSpec)?.value = value
        onLocalSettingsChanged?.invoke()
    }

    /**
     * Reads the third-party toggle from this process' cache, so a hook sees the value even when
     * the first settings sync has not finished yet.
     */
    fun isThirdPartyLyricsEnabled(context: Context?): Boolean {
        if (context == null) return thirdPartyLyrics
        val prefs = context.getSharedPreferences(prefsNameFor(context), Context.MODE_PRIVATE)
        return prefs.getBoolean(KEY_THIRD_PARTY_LYRICS, thirdPartyLyrics)
    }

    /** The Spicy Lyrics key the user typed, or the synced value when the cache has none. */
    fun getSpicyLyricsKey(context: Context?): String {
        if (context == null) return spicyLyricsKey
        val stored = context.getSharedPreferences(prefsNameFor(context), Context.MODE_PRIVATE)
            .getString(KEY_SPICY_LYRICS_KEY, "")?.trim().orEmpty()
        return stored.ifEmpty { spicyLyricsKey }
    }

    /** Saves the Spicy Lyrics key typed in Settings, then tells Apple Music about it. */
    fun setSpicyLyricsKey(context: Context, key: String) {
        saveLocalString(context, KEY_SPICY_LYRICS_KEY, key.trim())
        broadcastSettings(context)
    }

    /** True when the lyrics card shows the translate button. */
    fun isLyricsTranslationEnabled(context: Context?): Boolean =
        readBoolFlag(context, specsByKey[KEY_LYRICS_TRANSLATION] as BoolSpec)

    /** True when Gemini translates the lyrics; off means the keyless Google route. */
    fun isGeminiTranslationEnabled(context: Context?): Boolean =
        readBoolFlag(context, specsByKey[KEY_GEMINI_TRANSLATION] as BoolSpec)

    /** The Gemini key the user typed, or the synced value when the cache has none. */
    fun getGeminiApiKey(context: Context?): String =
        readStringSetting(context, KEY_GEMINI_API_KEY) ?: geminiApiKey

    /** Saves the Gemini key typed in Settings, then tells Apple Music about it. */
    fun setGeminiApiKey(context: Context, key: String) {
        saveLocalString(context, KEY_GEMINI_API_KEY, key.trim())
        broadcastSettings(context)
    }

    /** The Gemini model the user picked, or the default model when none is saved. */
    fun getGeminiModel(context: Context?): String =
        (readStringSetting(context, KEY_GEMINI_MODEL) ?: geminiModel)
            .ifEmpty { org.francasio.sing.lyrics.LyricsTranslator.DEFAULT_MODEL }

    /** Saves the Gemini model picked in Settings, then tells Apple Music about it. */
    fun setGeminiModel(context: Context, model: String) {
        saveLocalString(context, KEY_GEMINI_MODEL, model.trim())
        broadcastSettings(context)
    }

    /** A string setting from this process' preferences, or null when it holds none. */
    private fun readStringSetting(context: Context?, key: String): String? {
        if (context == null) return null
        val stored = try {
            context.getSharedPreferences(prefsNameFor(context), Context.MODE_PRIVATE)
                .getString(key, "")?.trim().orEmpty()
        } catch (_: Throwable) {
            ""
        }
        return stored.ifEmpty { null }
    }

    fun getPitchSingleRowMode(context: Context): Boolean {
        if (pitchSingleRowMode) return true
        val prefs = context.getSharedPreferences(prefsNameFor(context), Context.MODE_PRIVATE)
        return prefs.getBoolean(KEY_PITCH_SINGLE_ROW_MODE, false)
    }

    fun setPitchSingleRowMode(context: Context, enabled: Boolean) =
        saveLocal(context, KEY_PITCH_SINGLE_ROW_MODE, enabled)

    /**
     * Pushes a single setting change from inside the Apple Music process to the module provider so
     * the module app stays in sync, then runs the in-process change callback so the audio pipeline
     * and the hooked UI pick the new value up immediately.
     */
    private fun pushRemoteSetting(context: Context, key: String, value: Any) {
        try {
            val uri = Uri.parse("content://org.francasio.sing.provider")
            val extras = Bundle().apply {
                putString("key", key)
                when (value) {
                    is Boolean -> putBoolean("value", value)
                    is Int -> putInt("value", value)
                    is String -> putString("value", value)
                }
            }
            context.contentResolver.call(uri, METHOD_SET_SETTING, null, extras)
        } catch (t: Throwable) {
            Log.w(TAG, "Could not push setting '$key' to provider: ${t.message}")
        }
    }

    /** Persists a boolean setting from inside the Apple Music process via the module provider. */
    fun saveRemoteBooleanSetting(context: Context, key: String, value: Boolean) {
        (specsByKey[key] as? BoolSpec)?.value = value
        pushRemoteSetting(context, key, value)
        onChangeCallback?.invoke()
    }

    /**
     * Notifies the in-process audio pipeline that a setting was changed directly on the SingSettings
     * object (e.g. by the in-player pitch controls). [pitchSemitones] is a non-synced runtime value,
     * so it lives only in the host process and never round-trips through the module provider.
     */
    fun notifyInProcessChange() {
        onChangeCallback?.invoke()
    }

    fun updateHasDownloadedModels(context: Context): Boolean {
        val has = if (context.packageName == MODULE_PACKAGE) {
            org.francasio.sing.util.ModelDownloader.hasAnyModelDownloaded(context)
        } else {
            hasDownloadedModels
        }
        hasDownloadedModels = has
        try {
            context.getSharedPreferences(prefsNameFor(context), Context.MODE_PRIVATE)
                .edit().putBoolean(KEY_HAS_DOWNLOADED_MODELS, has).apply()
        } catch (_: Throwable) {}
        return has
    }

    fun writeToBundle(bundle: Bundle, hasModels: Boolean = hasDownloadedModels) {
        for (spec in specs) {
            if (spec.synced) spec.writeBundle(bundle)
        }
        bundle.putBoolean(KEY_HAS_DOWNLOADED_MODELS, hasModels)
        bundle.putBoolean(KEY_FORCE_CPU, forceCpu)
    }

    fun createSettingsUpdateIntent(context: Context, targetPackage: String? = null): Intent {
        val modelInfo = org.francasio.sing.util.ModelLoader.findCatalogModel(selectedModelId)
        return Intent(ACTION_SETTINGS_UPDATE).apply {
            if (targetPackage != null) setPackage(targetPackage) else setPackage("com.apple.android.music")
            for (spec in specs) {
                if (spec.synced) spec.writeIntent(this)
            }
            putExtra(KEY_FORCE_CPU, forceCpu)
            putExtra("module_apk_path", context.applicationInfo.sourceDir)
            if (modelInfo != null) {
                putExtra("model_target_stem", modelInfo.targetStem)
                putExtra("model_network_type", modelInfo.networkType)
                putExtra("model_num_bins", modelInfo.numBins)
                putExtra("model_num_frames", modelInfo.numFrames)
                putExtra("model_fft_size", modelInfo.fftSize)
                putExtra("model_compensation", modelInfo.compensation)
                putExtra("model_hop_size", modelInfo.hopSize)
                putExtra("model_chunk_samples", modelInfo.chunkSamples)
                putExtra("model_crossfade_samples", modelInfo.crossfadeSamples)
                putExtra("model_hop_samples", modelInfo.hopSamples)
                putExtra("model_block_size", modelInfo.blockSize)
                putExtra("model_lookahead_size", modelInfo.lookaheadSize)
                putExtra("model_file_name", modelInfo.fileName)
                putExtra("model_engine", modelInfo.engine)
                putExtra("model_precision", modelInfo.precision)
            }
        }
    }

    fun broadcastSettings(context: Context) {
        try {
            if (context.packageName == MODULE_PACKAGE) {
                updateHasDownloadedModels(context)
            }
            val baseUri = Uri.parse("content://org.francasio.sing.provider/")
            try {
                context.grantUriPermission(
                    "com.apple.android.music",
                    baseUri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PREFIX_URI_PERMISSION
                )
            } catch (_: Throwable) {}

            context.sendBroadcast(createSettingsUpdateIntent(context))
            val modelInfo = org.francasio.sing.util.ModelLoader.findCatalogModel(selectedModelId)
            Log.i(TAG, "Broadcasted settings: preserveSide=$preserveSide, twoWaySlider=$twoWaySlider, centerGroupLyrics=$centerGroupLyrics, threads=$threadCount, ecoMode=$ecoMode, target=$hardwareTarget (forceCpu=$forceCpu), model=$selectedModelId (${modelInfo?.fileName ?: "catalog entry not found"}), allowZeroFloor=$allowZeroFloor, smoothVocalRamp=$smoothVocalRamp, forceSongEligibility=$forceSongEligibility")
        } catch (t: Throwable) {
            Log.w(TAG, "Failed to broadcast settings: ${t.message}")
        }
    }

    fun syncSettingsFromProviderDirect(context: Context): Boolean {
        try {
            val uri = Uri.parse("content://org.francasio.sing.provider")
            val bundle = context.contentResolver.call(uri, METHOD_GET_SETTINGS, null, null)
            if (bundle != null) {
                for (spec in specs) {
                    if (spec.synced) spec.readBundle(bundle)
                }
                hardwareTarget = bundle.getString(KEY_HARDWARE_TARGET)
                    ?: if (bundle.getBoolean(KEY_FORCE_CPU, forceCpu)) TARGET_CPU else TARGET_NPU

                bundle.getString("selected_model_json")?.let { json ->
                    org.francasio.sing.util.ModelLoader.registerSelectedModelJson(json)?.let { info ->
                        if (info.id == selectedModelId) org.francasio.sing.util.ModelLoader.saveSelectedModel(context, info)
                    }
                }

                bundle.getString("module_apk_path")?.let { apkPath ->
                    if (apkPath.isNotBlank() && java.io.File(apkPath).exists()) {
                        resolvedModulePath = apkPath
                        Log.i(TAG, "Updated resolvedModulePath from provider: $apkPath")
                    }
                }

                try {
                    val editor = context.getSharedPreferences(PREFS_CACHE, Context.MODE_PRIVATE).edit()
                    for (spec in specs) {
                        if (spec.synced) spec.writePrefs(editor)
                    }
                    editor.putBoolean(KEY_FORCE_CPU, forceCpu)
                    editor.apply()
                } catch (_: Throwable) {}

                Log.i(TAG, "Synced settings from provider: preserveSide=$preserveSide, twoWaySlider=$twoWaySlider, threads=$threadCount, ecoMode=$ecoMode, target=$hardwareTarget (forceCpu=$forceCpu), model=$selectedModelId, allowZeroFloor=$allowZeroFloor, smoothVocalRamp=$smoothVocalRamp, forceSongEligibility=$forceSongEligibility")
                moduleReachable = true
                settingsSyncRetryCount = 0
                return true
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Could not sync settings from provider: ${t.message}")
        }
        return false
    }

    fun syncSettingsFromProvider(context: Context) {
        asyncExecutor.execute {
            val success = syncSettingsFromProviderDirect(context)
            if (success) {
                onChangeCallback?.invoke()
            } else if (settingsSyncRetryCount < 3) {
                settingsSyncRetryCount++
                try {
                    android.os.Handler(Looper.getMainLooper()).postDelayed({
                        syncSettingsFromProvider(context)
                    }, 2500L * settingsSyncRetryCount)
                } catch (_: Throwable) {}
            }
        }
    }

    fun sendHeartbeat(context: Context, managerInfo: String? = null, activeProvider: String? = null) {
        asyncExecutor.execute {
            try {
                val uri = Uri.parse("content://org.francasio.sing.provider")
                val extras = Bundle().apply {
                    putLong("timestamp", System.currentTimeMillis())
                    putString("engine_version", ENGINE_VERSION)
                    if (managerInfo != null) putString("manager_info", managerInfo)
                    if (activeProvider != null) putString("active_provider", activeProvider)
                }
                context.contentResolver.call(uri, METHOD_HEARTBEAT, null, extras)
                Log.i(TAG, "Sent heartbeat to org.francasio.sing.provider (activeProvider=$activeProvider)")
            } catch (t: Throwable) {
                Log.w(TAG, "Failed to send heartbeat via ContentResolver: ${t.message}")
            }

            try {
                val req = Intent(ACTION_REQUEST_SETTINGS).apply {
                    setPackage(MODULE_PACKAGE)
                    putExtra("timestamp", System.currentTimeMillis())
                    putExtra("engine_version", ENGINE_VERSION)
                    putExtra("caller_package", context.packageName)
                    if (managerInfo != null) putExtra("manager_info", managerInfo)
                    if (activeProvider != null) putExtra("active_provider", activeProvider)
                }
                context.sendBroadcast(req)
                Log.i(TAG, "Sent ACTION_REQUEST_SETTINGS broadcast to $MODULE_PACKAGE")
            } catch (t: Throwable) {
                Log.w(TAG, "Failed to send ACTION_REQUEST_SETTINGS broadcast: ${t.message}")
            }
        }
    }

    private fun handleSettingsUpdate(ctx: Context) {
        // A package-targeted broadcast is not authenticated. Ignore its payload
        // and resolve settings/catalog through the caller-checked provider instead.
        if (!syncSettingsFromProviderDirect(ctx)) return
        org.francasio.sing.util.ModelLoader.loadModels(ctx)
        onChangeCallback?.invoke()
    }

    // Called by SingAudioProcessor (inside Apple Music process)
    @SuppressLint("UnspecifiedRegisterReceiverFlag")
    fun initInAppleMusic(context: Context, managerInfo: String? = null, onChanged: () -> Unit) {
        onChangeCallback = onChanged

        try {
            loadCached(context)
            Log.i(TAG, "Loaded cached settings: preserveSide=$preserveSide, twoWaySlider=$twoWaySlider, threads=$threadCount, ecoMode=$ecoMode, target=$hardwareTarget (forceCpu=$forceCpu), model=$selectedModelId, allowZeroFloor=$allowZeroFloor, smoothVocalRamp=$smoothVocalRamp, forceSongEligibility=$forceSongEligibility")
        } catch (t: Throwable) {
            Log.w(TAG, "Could not load cached settings: ${t.message}")
        }

        if (Looper.myLooper() != Looper.getMainLooper()) {
            syncSettingsFromProviderDirect(context)
        } else {
            syncSettingsFromProvider(context)
        }

        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context, intent: Intent) {
                if (intent.action == ACTION_SETTINGS_UPDATE) {
                    val pending = goAsync()
                    asyncExecutor.execute {
                        try {
                            handleSettingsUpdate(ctx)
                        } catch (t: Throwable) {
                            Log.e(TAG, "Error handling settings update in background", t)
                        } finally {
                            try {
                                pending.finish()
                            } catch (_: Throwable) {}
                        }
                    }
                }
            }
        }

        val filter = IntentFilter(ACTION_SETTINGS_UPDATE)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
            } else {
                context.registerReceiver(receiver, filter)
            }
            Log.i(TAG, "Registered settings BroadcastReceiver in Apple Music")
        } catch (t: Throwable) {
            Log.w(TAG, "Failed to register settings BroadcastReceiver: ${t.message}")
        }

        try {
            val req = Intent(ACTION_REQUEST_SETTINGS).apply {
                setPackage(MODULE_PACKAGE)
                if (managerInfo != null) putExtra("manager_info", managerInfo)
            }
            context.sendBroadcast(req)
            Log.i(TAG, "Sent REQUEST_SETTINGS to $MODULE_PACKAGE")
        } catch (t: Throwable) {
            Log.w(TAG, "Failed to send REQUEST_SETTINGS: ${t.message}")
        }
    }
}
