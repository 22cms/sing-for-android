package org.francasio.sing.provider

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Process
import android.util.Log
import java.util.concurrent.Executors

class SettingsRequestReceiver : BroadcastReceiver() {

    companion object {
        private val worker = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "AppleSing_SettingsReceiver").apply { isDaemon = true }
        }
    }

    /**
     * On Android 14+ the framework reports the sending app for a broadcast. Only the module
     * itself, Apple Music, or a system component may trigger a settings reply.
     */
    private fun isTrustedRequestSender(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < 34) return true
        val uid = sentFromUid
        // Manifest-declared receivers report an unknown sender (-1) on some Android
        // versions/OEM builds. These requests are non-sensitive notifications, so
        // accept them instead of disabling cross-process communication.
        if (uid < 0) return true
        if (uid == Process.SYSTEM_UID || uid == context.applicationInfo.uid) return true
        val senderPackage = sentFromPackage
        if (senderPackage == "com.apple.android.music" || senderPackage == context.packageName) return true
        try {
            val appleMusicUid = context.packageManager.getPackageUid("com.apple.android.music", 0)
            if (uid == appleMusicUid) return true
        } catch (_: Throwable) {
        }
        val packages = try {
            context.packageManager.getPackagesForUid(uid)
        } catch (_: Throwable) {
            null
        }
        if (packages?.any { it == "com.apple.android.music" || it == context.packageName } == true) return true
        Log.w(
            "AppleSing_Settings",
            "Untrusted broadcast sender: uid=$uid package=$senderPackage packages=${packages?.joinToString()}"
        )
        return false
    }

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        val isQueryWhatsNew = action == WhatsNewStore.ACTION_QUERY_WHATS_NEW
        val isMarkWhatsNewSeen = action == WhatsNewStore.ACTION_WHATS_NEW_SEEN
        if (action != Intent.ACTION_MY_PACKAGE_REPLACED &&
            action != SingSettings.ACTION_REQUEST_SETTINGS &&
            !isQueryWhatsNew &&
            !isMarkWhatsNewSeen
        ) {
            return
        }
        if (action != Intent.ACTION_MY_PACKAGE_REPLACED && !isTrustedRequestSender(context)) {
            Log.w("AppleSing_Settings", "Ignoring $action from untrusted sender")
            return
        }
        val appContext = context.applicationContext ?: context

        if (isQueryWhatsNew) {
            val shouldShow = try {
                val force = SingSettings.getForceWhatsNewSheet(appContext)
                WhatsNewStore.evaluateLaunch(appContext, force = force).shouldShow
            } catch (t: Throwable) {
                Log.w("AppleSing_Settings", "Could not evaluate what's new state: ${t.message}")
                false
            }
            setResultCode(Activity.RESULT_OK)
            setResultExtras(Bundle().apply {
                putBoolean(SingSettings.KEY_WHATS_NEW_SHOULD_SHOW, shouldShow)
            })
            return
        }

        val pendingResult = goAsync()

        if (isMarkWhatsNewSeen) {
            worker.execute {
                try {
                    WhatsNewStore.markSeen(appContext)
                } catch (t: Throwable) {
                    Log.w("AppleSing_Settings", "Failed to mark what's new as seen: ${t.message}")
                } finally {
                    try {
                        pendingResult.finish()
                    } catch (_: Throwable) {
                    }
                }
            }
            return
        }

        if (action == Intent.ACTION_MY_PACKAGE_REPLACED) {
            worker.execute {
                var finished = false
                fun finishOnce() {
                    if (finished) return
                    finished = true
                    try {
                        pendingResult.finish()
                    } catch (_: Throwable) {
                    }
                }
                try {
                    Log.i("AppleSing_Settings", "App updated (MY_PACKAGE_REPLACED): re-fetching models.json...")
                    SingSettings.loadLocal(appContext)
                    org.francasio.sing.util.ModelLoader.refreshModels(appContext) {
                        try {
                            val selectedId = SingSettings.selectedModelId
                            val updatedInfo = org.francasio.sing.util.ModelLoader.findCatalogModel(selectedId)
                            if (updatedInfo != null) {
                                org.francasio.sing.util.ModelLoader.saveSelectedModel(appContext, updatedInfo)
                                val reply = SingSettings.createSettingsUpdateIntent(appContext, "com.apple.android.music")
                                appContext.sendBroadcast(reply)
                            }
                        } catch (t: Throwable) {
                            Log.w("AppleSing_Settings", "Post-update model refresh failed: ${t.message}")
                        } finally {
                            finishOnce()
                        }
                    }
                } catch (t: Throwable) {
                    Log.w("AppleSing_Settings", "Could not start model refresh after update: ${t.message}")
                    finishOnce()
                }
            }
            return
        }

        if (action == SingSettings.ACTION_REQUEST_SETTINGS) {
            worker.execute {
                try {
                    // Exported broadcasts are notifications only. Heartbeats must come
                    // through the provider, where Binder identifies the actual caller.
                    SingSettings.loadLocal(appContext)
                    // Make sure the catalog is in memory before resolving the model:
                    // without it the lookup used to fabricate native engine info for ANY
                    // selection, and the module registered that as a dynamic model -
                    // which made Apple Music run Vi-NNet no matter what was selected.
                    try {
                        org.francasio.sing.util.ModelLoader.loadModels(appContext)
                    } catch (t: Throwable) {
                        Log.w("AppleSing_Settings", "Could not prepare model catalog: ${t.message}")
                    }
                    // null when the catalog really does not contain the id: then send the
                    // selection id only and let the module resolve it against its own
                    // catalog instead of shipping fabricated file/engine info.
                    val modelInfo = org.francasio.sing.util.ModelLoader.findCatalogModel(SingSettings.selectedModelId)

                    val baseUri = android.net.Uri.parse("content://org.francasio.sing.provider/")
                    try {
                        appContext.grantUriPermission(
                            "com.apple.android.music",
                            baseUri,
                            Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PREFIX_URI_PERMISSION
                        )
                    } catch (t: Throwable) {
                        Log.w("AppleSing_Settings", "Failed to grant URI permission to com.apple.android.music: ${t.message}")
                    }

                    // NOTE: no data URI / grant flags here on purpose - a dynamically
                    // registered IntentFilter(action) does not match intents that carry
                    // data, which silently stopped this reply from ever reaching the
                    // module. The explicit grantUriPermission above already gives Apple
                    // Music access to the provider.
                    val reply = SingSettings.createSettingsUpdateIntent(appContext, "com.apple.android.music")
                    appContext.sendBroadcast(reply)
                    Log.i("AppleSing_Settings", "Replied to REQUEST_SETTINGS: apk=${appContext.applicationInfo.sourceDir}, preserveSide=${SingSettings.preserveSide}, twoWaySlider=${SingSettings.twoWaySlider}, threads=${SingSettings.threadCount}, ecoMode=${SingSettings.ecoMode}, target=${SingSettings.hardwareTarget} (forceCpu=${SingSettings.forceCpu}), model=${SingSettings.selectedModelId} (${modelInfo?.fileName ?: "catalog entry not found - module resolves id itself"}), allowZeroFloor=${SingSettings.allowZeroFloor}, forceSongEligibility=${SingSettings.forceSongEligibility}")
                } catch (t: Throwable) {
                    Log.w("AppleSing_Settings", "Failed handling REQUEST_SETTINGS: ${t.message}")
                } finally {
                    try {
                        pendingResult.finish()
                    } catch (_: Throwable) {
                    }
                }
            }
        }
    }
}
