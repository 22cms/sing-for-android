package org.francasio.sing.provider

/** Shared validation for IPC and file paths; deliberately independent of Android APIs. */
internal object SettingsValidation {
    fun isValidSetting(key: String, value: Any?): Boolean = when (key) {
        SingSettings.KEY_SELECTED_MODEL -> value is String &&
            (value.isEmpty() || value.matches(Regex("[A-Za-z0-9_-]{1,128}")))
        SingSettings.KEY_HARDWARE_TARGET -> value in setOf(
            SingSettings.TARGET_CPU, SingSettings.TARGET_GPU, SingSettings.TARGET_NPU, SingSettings.TARGET_NNAPI)
        SingSettings.KEY_THREAD_COUNT -> value is Int && value in 1..64
        else -> key in SingSettings.booleanKeys && value is Boolean
    }

    fun isModelFileName(name: String): Boolean = name == "models.json" ||
        name.matches(Regex("[A-Za-z0-9][A-Za-z0-9_.-]*\\.(onnx|mnn|vinet)"))
}
