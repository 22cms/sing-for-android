package org.francasio.sing.provider

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.Binder
import java.io.File
import java.io.FileNotFoundException

class SingSettingsProvider : ContentProvider() {

    @Volatile
    private var localLoaded = false

    private fun enforceTrustedCaller() {
        val ctx = context ?: throw SecurityException("Provider unavailable")
        val uid = Binder.getCallingUid()
        if (uid == ctx.applicationInfo.uid) return
        if (ctx.packageManager.getPackagesForUid(uid)?.contains("com.apple.android.music") == true) return
        throw SecurityException("Only Sing and Apple Music may access this provider")
    }

    override fun onCreate(): Boolean {
        context?.let { ctx ->
            SingSettings.loadLocal(ctx)
            localLoaded = true
        }
        return true
    }

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        enforceTrustedCaller()
        val ctx = context ?: return null
        return when (method) {
            SingSettings.METHOD_GET_SETTINGS -> {
                // The provider runs in the module process alongside MainActivity, whose writes
                // update the in-memory specs and preferences directly. Only load once on startup.
                if (!localLoaded) {
                    SingSettings.loadLocal(ctx)
                    localLoaded = true
                }
                val hasModels = SingSettings.updateHasDownloadedModels(ctx)
                Bundle().apply {
                    SingSettings.writeToBundle(this, hasModels)
                    // Expose the module APK path over the provider so the host
                    // process can resolve native libs without relying on the
                    // (fragile) broadcast reply.
                    putString("module_apk_path", ctx.applicationInfo.sourceDir)
                    val selected = File(ctx.filesDir, "selected_model.json")
                    if (SingSettings.selectedModelId.isNotEmpty() && selected.isFile) {
                        putString("selected_model_json", selected.readText())
                    }
                }
            }
            SingSettings.METHOD_HEARTBEAT -> {
                val ts = System.currentTimeMillis()
                val manager = extras?.getString("manager_info")
                val activeProvider = extras?.getString("active_provider")
                val engineVersion = extras?.getString("engine_version")
                SingSettings.saveHeartbeat(ctx, ts, manager, activeProvider, engineVersion)
                Bundle().apply { putBoolean("success", true) }
            }
            SingSettings.METHOD_GET_WHATS_NEW -> {
                val shouldShow = runCatching {
                    val force = SingSettings.getForceWhatsNewSheet(ctx)
                    WhatsNewStore.evaluateLaunch(ctx, force = force).shouldShow
                }.getOrElse { t ->
                    android.util.Log.w(
                        "AppleSing_Provider",
                        "Could not evaluate what's new state: ${t.message}"
                    )
                    false
                }
                Bundle().apply {
                    putBoolean(SingSettings.KEY_WHATS_NEW_SHOULD_SHOW, shouldShow)
                }
            }
            SingSettings.METHOD_MARK_WHATS_NEW_SEEN -> {
                WhatsNewStore.markSeen(ctx)
                Bundle().apply { putBoolean("success", true) }
            }
            SingSettings.METHOD_SET_SETTING -> {
                if (extras != null) {
                    val key = extras.getString("key")
                    if (key != null) {
                        @Suppress("DEPRECATION")
                        val value = extras.get("value")
                        require(SettingsValidation.isValidSetting(key, value)) { "Invalid setting: $key" }
                        when (value) {
                            is Boolean -> SingSettings.saveLocal(ctx, key, value)
                            is Int -> SingSettings.saveLocalInt(ctx, key, value)
                            is String -> SingSettings.saveLocalString(ctx, key, value)
                        }
                    }
                }
                Bundle().apply { putBoolean("success", true) }
            }
            else -> null
        }
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor? {
        enforceTrustedCaller()
        if (mode != "r") throw FileNotFoundException("Read-only provider")
        val fileName = uri.lastPathSegment ?: throw FileNotFoundException("No file name in URI: $uri")
        if (!SettingsValidation.isModelFileName(fileName)) throw FileNotFoundException("Invalid model filename")
        val ctx = context ?: throw FileNotFoundException("Context is null")
        if (fileName == "models.json") {
            val jsonFile = File(ctx.filesDir, "models.json")
            if (jsonFile.exists() && jsonFile.length() > 0L) {
                return ParcelFileDescriptor.open(jsonFile, ParcelFileDescriptor.MODE_READ_ONLY)
            }
        }
        val candidates = org.francasio.sing.util.ModelLoader.getCandidateModelFiles(ctx, fileName)
        for (f in candidates) {
            if (f.exists() && f.length() > 0L) {
                try {
                    return ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY)
                } catch (t: Throwable) {
                    // A legacy /sdcard copy owned by an old install fails with
                    // EACCES here; keep trying the remaining candidates instead
                    // of failing the whole request.
                    android.util.Log.w("AppleSing_Provider", "Cannot open ${f.absolutePath}: ${t.message}")
                }
            }
        }
        throw FileNotFoundException("Model file $fileName does not exist")
    }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = null
    override fun getType(uri: Uri): String? = "vnd.android.cursor.item/vnd.org.francasio.sing.settings"
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0
}
