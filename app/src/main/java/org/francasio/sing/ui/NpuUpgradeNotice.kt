package org.francasio.sing.ui

import android.content.Context

/**
 * One-time prompt shown after an update on Snapdragon devices whose Hexagon
 * HTP only accepts integer-quantized graphs. The user may be running a CPU
 * model (or an FP16 model that silently falls back to CPU) simply because the
 * QDQ16 variant did not exist when they picked it.
 *
 * The prompt is only a suggestion: it never changes the selection on its own.
 */
internal object NpuUpgradeNotice {
    private const val PREFS_NAME = "npu_upgrade_notice"
    private const val KEY_ASKED = "asked"

    fun wasAsked(context: Context): Boolean =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_ASKED, false)

    fun markAsked(context: Context) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_ASKED, true)
            .apply()
    }
}
