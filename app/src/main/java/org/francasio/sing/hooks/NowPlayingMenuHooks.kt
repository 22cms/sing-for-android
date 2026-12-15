package org.francasio.sing.hooks

import android.app.Dialog
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.res.AssetManager
import android.content.res.Resources
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.drawable.Drawable
import android.text.TextUtils
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.widget.TextView
import androidx.core.content.res.ResourcesCompat
import io.github.libxposed.api.XposedInterface
import org.francasio.sing.provider.SingSettings
import org.francasio.sing.util.ReflectionUtils
import java.lang.reflect.Executable
import java.lang.reflect.Method
import java.lang.reflect.Modifier

/**
 * Adds a "Sing Settings" row to the now-playing three-dot menu.
 *
 * How the host menu works:
 *  - The menu is `com.apple.android.music.common.actionsheet.ActionSheetDialogFragment`, a
 *    bottom sheet whose rows live in `<id/action_sheet_list>`, a RecyclerView.
 *  - The adapter reads its rows from a data source exposing `getItemCount()` and
 *    `getItemAtIndex(int)`. Each row is a host `CommonHeaderCollectionItem` (title + icon),
 *    built by `dataSource.a(context, action, headerItem)`.
 *
 * The module runs in its own class loader and cannot see the host's AndroidX classes, so it
 * does not wrap the adapter. Instead it hooks the sheet's own data source: the row count is
 * increased by one, the extra position returns a real host row model, and the rendered row
 * view gets a click listener that opens Sing. The row therefore scrolls with the rest of the
 * list like any other menu entry.
 */
class NowPlayingMenuHooks(
    private val resolveModuleApkPath: () -> String?,
    /** The player lyrics fragment captured by LyricsHooks; its presence means now playing. */
    private val nowPlayingUi: () -> Any?,
    /** Name of the lyrics source in use, for the "Lyrics from: ..." row. */
    private val currentLyricsSource: () -> String,
    /** Opens the "Lyrics Source" card above the player. */
    private val openLyricsSourceCard: (android.app.Activity) -> Unit,
    private val logInfo: (String) -> Unit,
    private val logError: (String, Throwable?) -> Unit
) {
    private companion object {
        const val TAG = "AppleMusicSing"
        const val HOST_PACKAGE = "com.apple.android.music"
        const val MODULE_PACKAGE = "org.francasio.sing"
        const val FALLBACK_TITLE = "Sing Settings"
        const val FALLBACK_LYRICS_SOURCE_TITLE = "Lyrics from: %1\$s"
        /** Host rows draw a 24dp icon and indent the title after it. */
        const val ICON_SIZE_DP = 24
        const val HOST_ROW_CLASS = "com.apple.android.music.model.CommonHeaderCollectionItem"
        val PLAYER_FRAGMENT_NAMES = listOf(
            "PlayerMainFragment",
            "PlayerLyricsViewFragment",
            "PlayerSongViewFragment"
        )
    }

    private var cachedModuleResources: Resources? = null

    private var hookMethodRef: ((Executable, (XposedInterface.Chain) -> Any?) -> Unit)? = null
    private val hookedDataSourceClasses = HashSet<String>()

    /** Data source of the sheet that shows the extra row; other sheets are left untouched. */
    @Volatile
    private var targetDataSource: Any? = null

    private class InjectedRow(val title: String, val model: Any, val action: () -> Unit)

    /** Extra rows returned after the host's own rows. */
    @Volatile
    private var injectedRows: List<InjectedRow> = emptyList()

    /** Row count of [targetDataSource] before the extra rows (-1 = none injected). */
    @Volatile
    private var hostRowCount: Int = -1

    fun install(cl: ClassLoader, hookMethod: (Executable, (XposedInterface.Chain) -> Any?) -> Unit) {
        hookMethodRef = hookMethod

        val sheetClass = ReflectionUtils.findClass(
            "com.apple.android.music.common.actionsheet.ActionSheetDialogFragment",
            cl
        )
        if (sheetClass == null) {
            logError("ActionSheetDialogFragment not found; Sing Settings menu row disabled", null)
            return
        }

        val onCreateView = ReflectionUtils.findMethod(
            sheetClass,
            "onCreateView",
            android.view.LayoutInflater::class.java,
            ViewGroup::class.java,
            android.os.Bundle::class.java
        )
        if (onCreateView == null) {
            logError("ActionSheetDialogFragment.onCreateView not found; menu row disabled", null)
            return
        }

        hookMethod(onCreateView) { chain ->
            val sheetView = chain.proceed() as? View
            val fragment = chain.thisObject
            try {
                if (sheetView != null && isNowPlayingSheet(fragment)) {
                    injectRows(sheetView, fragment)
                } else {
                    // Any other menu must not show the rows of an earlier sheet.
                    targetDataSource = null
                    injectedRows = emptyList()
                    hostRowCount = -1
                }
            } catch (t: Throwable) {
                logError("Failed to inject now-playing menu rows: ${t.message}", t)
            }
            sheetView
        }
        logInfo("Hooked ActionSheetDialogFragment.onCreateView for Sing Settings menu row")
    }

    /**
     * Only the sheet opened from the now-playing screen gets the row.
     *
     * The direct signal is the player lyrics fragment captured by LyricsHooks: if it is added,
     * still has a view and lives in the same activity as the sheet, the player screen is behind.
     * A fragment-tree walk is used as a fallback.
     */
    private fun isNowPlayingSheet(fragment: Any): Boolean {
        // Every menu is the same host sheet, so the screen behind it decides.
        if (!isPlayerScreenOpen(fragment)) return false

        val ui = try {
            nowPlayingUi()
        } catch (_: Throwable) {
            null
        }
        if (ui != null) {
            val uiAdded = try {
                ReflectionUtils.callMethod(ui, "isAdded") as? Boolean == true
            } catch (_: Throwable) {
                false
            }
            val uiView = try {
                ReflectionUtils.callMethod(ui, "getView")
            } catch (_: Throwable) {
                null
            }
            val uiActivity = try {
                ReflectionUtils.callMethod(ui, "getActivity")
            } catch (_: Throwable) {
                null
            }
            val sheetActivity = try {
                ReflectionUtils.callMethod(fragment, "getActivity")
            } catch (_: Throwable) {
                null
            }
            if (uiAdded && uiView != null && sheetActivity != null && uiActivity === sheetActivity) {
                logInfo("Sing Settings menu: now-playing UI confirmed")
                return true
            }
        }

        // Fallback: walk the parent chain and the fragment tree for a visible player fragment.
        val trace = StringBuilder()
        var node: Any? = fragment
        var depth = 0
        while (node != null && depth < 6) {
            if (depth > 0) {
                val name = node.javaClass.name
                if (PLAYER_FRAGMENT_NAMES.any { name.contains(it) }) {
                    logInfo("Sing Settings menu: player found in parent chain (${name.substringAfterLast('.')})")
                    return true
                }
            }
            node = try {
                ReflectionUtils.callMethod(node, "getParentFragment")
            } catch (_: Throwable) {
                null
            }
            depth++
        }

        val manager = try {
            ReflectionUtils.callMethod(fragment, "getFragmentManager")
        } catch (_: Throwable) {
            null
        }
        if (manager != null) {
            val found = scanFragmentManager(manager, 0, trace)
            logInfo("Sing Settings menu: fragment scan found=$found ($trace)")
            return found
        }
        return false
    }

    /**
     * True only while the now-playing screen is open.
     *
     * The player is a bottom sheet over the library: `player_sheet_container` keeps
     * its full height when it is collapsed, so the check uses where the sheet sits
     * on screen, plus the alpha the host fades the player in with.
     */
    private fun isPlayerScreenOpen(fragment: Any): Boolean {
        val activity = try {
            ReflectionUtils.callMethod(fragment, "getActivity") as? android.app.Activity
        } catch (_: Throwable) {
            null
        } ?: return false
        val decor = try {
            activity.window?.decorView
        } catch (_: Throwable) {
            null
        } as? View ?: return false
        val screenHeight = decor.height
        if (screenHeight <= 0) return false

        val sheetId = activity.resources
            .getIdentifier("player_sheet_container", "id", HOST_PACKAGE)
        if (sheetId == 0) return false
        val sheet = decor.findViewById<View>(sheetId) ?: return false
        if (!sheet.isShown) {
            logInfo("Sing Settings menu: player sheet hidden; rows skipped")
            return false
        }

        val location = IntArray(2)
        sheet.getLocationOnScreen(location)
        val topFraction = location[1].toFloat() / screenHeight
        val coordinatorId = activity.resources
            .getIdentifier("player_coordinator", "id", HOST_PACKAGE)
        val coordinator = if (coordinatorId != 0) {
            decor.findViewById<View>(coordinatorId)
        } else {
            null
        }
        val alpha = coordinator?.alpha ?: 1f
        val open = topFraction <= 0.35f && alpha > 0.5f
        logInfo("Sing Settings menu: player top=$topFraction alpha=$alpha open=$open")
        return open
    }

    private fun scanFragmentManager(manager: Any, depth: Int, seen: StringBuilder): Boolean {
        if (depth > 5) return false
        val fragments = try {
            ReflectionUtils.callMethod(manager, "getFragments") as? List<*>
        } catch (_: Throwable) {
            null
        } ?: return false

        for (candidate in fragments) {
            if (candidate == null) continue
            val name = candidate.javaClass.name
            val visible = try {
                ReflectionUtils.callMethod(candidate, "isVisible") as? Boolean == true
            } catch (_: Throwable) {
                false
            }
            if (depth <= 2) {
                seen.append("[").append(depth).append("]")
                    .append(name.substringAfterLast('.')).append("(").append(visible).append(") ")
            }
            if (visible && PLAYER_FRAGMENT_NAMES.any { name.contains(it) }) return true

            val childManager = try {
                ReflectionUtils.callMethod(candidate, "getChildFragmentManager")
            } catch (_: Throwable) {
                null
            }
            if (childManager != null && scanFragmentManager(childManager, depth + 1, seen)) return true
        }
        return false
    }

    private fun injectRows(sheetView: View, fragment: Any) {
        val context = sheetView.context
        val loader = fragment.javaClass.classLoader
        val rows = mutableListOf<InjectedRow>()

        // Sing Settings sits on top of the extra rows.
        val settingsTitle = moduleString(context, "title_sing_settings") ?: FALLBACK_TITLE
        val settingsIcon = moduleDrawable(context, "ic_sing", hostColor(context, "label_color"))
            ?.let { FixedSizeDrawable(it, dp(context, ICON_SIZE_DP)) }
        buildRowModel(loader, settingsTitle, settingsIcon)?.let { model ->
            rows.add(InjectedRow(settingsTitle, model) {
                dismissSheet(fragment)
                launchSingSettings(sheetView.context)
            })
        }

        // The "Lyrics from" row shows only while third-party sources are on in Settings, and
        // it is the last row of the menu.
        if (SingSettings.isThirdPartyLyricsEnabled(context)) {
            val sourceLabel = try {
                currentLyricsSource()
            } catch (_: Throwable) {
                null
            } ?: "Apple Music"
            val lyricsTitle =
                (moduleString(context, "lyrics_source_row") ?: FALLBACK_LYRICS_SOURCE_TITLE)
                    .format(sourceLabel)
            // Same icon as SingIcons.lyricsPlusBadge (R.drawable.ic_lyrics_plus_badge).
            val lyricsIcon =
                moduleDrawable(context, "ic_lyrics_plus_badge", hostColor(context, "label_color"))
                ?.let { FixedSizeDrawable(it, dp(context, ICON_SIZE_DP)) }
            buildRowModel(loader, lyricsTitle, lyricsIcon)?.let { model ->
                rows.add(InjectedRow(lyricsTitle, model) { openLyricsSourceSheet(fragment) })
            }
        }

        if (rows.isEmpty()) {
            logInfo("Now-playing menu: host row model not available; rows disabled")
            return
        }

        val listId = sheetView.resources.getIdentifier("action_sheet_list", "id", HOST_PACKAGE)
        val list = if (listId != 0) sheetView.findViewById<View>(listId) else null

        // The sheet's own view model exposes getDataSource(), a Kotlin getter whose name does
        // not change between builds. The object scan is the fallback for a sheet that keeps
        // the data source somewhere else.
        val dataSource = findDataSourceViaViewModel(fragment)
            ?: findDataSource(fragment)
            ?: list?.let { findDataSource(it) }
        if (dataSource == null) {
            logInfo("Now-playing menu: action sheet data source not found; rows disabled")
            return
        }

        targetDataSource = dataSource
        injectedRows = rows
        hostRowCount = -1

        hookDataSource(dataSource)
        installRowClicks(sheetView, list, rows)
        logInfo("Now-playing menu: ${rows.size} extra rows registered on ${dataSource.javaClass.name}")
    }

    /** Closes the sheet, then opens the lyrics source card above the player. */
    private fun openLyricsSourceSheet(fragment: Any) {
        dismissSheet(fragment)
        val activity = try {
            ReflectionUtils.callMethod(fragment, "getActivity") as? android.app.Activity
        } catch (_: Throwable) {
            null
        }
        if (activity == null) {
            logInfo("Lyrics source card: player activity not found")
            return
        }
        try {
            openLyricsSourceCard(activity)
        } catch (t: Throwable) {
            logError("Failed to open the lyrics source card: ${t.message}", t)
        }
    }

    /** Builds a real host row model so the list renders and measures it like any other entry. */
    private fun buildRowModel(loader: ClassLoader?, title: String, icon: Drawable?): Any? {
        return try {
            val cls = Class.forName(HOST_ROW_CLASS, false, loader ?: javaClass.classLoader)
            val ctor = cls.getDeclaredConstructor(String::class.java, Drawable::class.java)
            ctor.isAccessible = true
            ctor.newInstance(title, icon)
        } catch (t: Throwable) {
            logError("Failed to build host menu row model: ${t.message}", t)
            null
        }
    }

    /**
     * The sheet's row data source, through the view model of the fragment. Only the getter name
     * is used, never the class or field name of the view model.
     */
    private fun findDataSourceViaViewModel(fragment: Any): Any? {
        var cls: Class<*>? = fragment.javaClass
        while (cls != null && cls != Any::class.java) {
            for (field in cls.declaredFields) {
                if (Modifier.isStatic(field.modifiers) || field.type.isPrimitive) continue
                val value = try {
                    field.isAccessible = true
                    field.get(fragment)
                } catch (_: Throwable) {
                    null
                } ?: continue
                val hasGetter = try {
                    ReflectionUtils.findMethod(value.javaClass, "getDataSource") != null
                } catch (_: Throwable) {
                    false
                }
                if (!hasGetter) continue
                val dataSource = try {
                    ReflectionUtils.callMethod(value, "getDataSource")
                } catch (_: Throwable) {
                    null
                } ?: continue
                if (isDataSource(dataSource)) return dataSource
            }
            cls = cls.superclass
        }
        return null
    }

    /** Finds the sheet's row data source: any object exposing a count and an item getter. */
    private fun findDataSource(root: Any): Any? {
        return scanForDataSource(root, 0)
    }

    private fun scanForDataSource(obj: Any, depth: Int): Any? {
        if (depth > 2) return null
        var cls: Class<*>? = obj.javaClass
        while (cls != null && cls != Any::class.java) {
            for (field in cls.declaredFields) {
                if (Modifier.isStatic(field.modifiers) || field.type.isPrimitive) continue
                val value = try {
                    field.isAccessible = true
                    field.get(obj)
                } catch (_: Throwable) {
                    null
                } ?: continue
                if (isDataSource(value)) return value
                val name = value.javaClass.name
                if (name.startsWith("java.") || name.startsWith("android.") ||
                    name.startsWith("androidx.") || name.startsWith("kotlin.") ||
                    value is Collection<*> || value is Map<*, *>
                ) {
                    continue
                }
                scanForDataSource(value, depth + 1)?.let { return it }
            }
            cls = cls.superclass
        }
        return null
    }

    private class DataSourceAccessors(val count: Method, val item: Method)

    private fun isDataSource(value: Any): Boolean = dataSourceAccessors(value) != null

    /**
     * Count and item getters of a data source, by their Kotlin names. The item getter must take
     * an int and return an object, so a list-like helper cannot be mistaken for the rows.
     */
    private fun dataSourceAccessors(value: Any): DataSourceAccessors? {
        val cls = value.javaClass
        var count: Method? = null
        for (name in listOf("getItemCount", "getCount")) {
            val method = try {
                ReflectionUtils.findMethod(cls, name)
            } catch (_: Throwable) {
                null
            } ?: continue
            if (method.returnType != Int::class.javaPrimitiveType || method.parameterTypes.isNotEmpty()) {
                continue
            }
            count = method
            break
        }
        if (count == null) return null

        var item: Method? = null
        for (name in listOf("getItemAtIndex", "getItem")) {
            val method = try {
                ReflectionUtils.findMethod(cls, name, Integer.TYPE)
            } catch (_: Throwable) {
                null
            } ?: continue
            if (method.returnType == Void.TYPE || method.returnType.isPrimitive) continue
            item = method
            break
        }
        return item?.let { DataSourceAccessors(count!!, it) }
    }

    private fun hookDataSource(dataSource: Any) {
        val hookMethod = hookMethodRef ?: return
        val cls = dataSource.javaClass
        if (!hookedDataSourceClasses.add(cls.name)) return

        val accessors = dataSourceAccessors(dataSource)
        if (accessors == null) {
            logInfo("Sing Settings: data source methods not found on ${cls.name}")
            return
        }
        val countMethod = accessors.count
        val itemMethod = accessors.item

        hookMethod(countMethod) { chain ->
            val raw = chain.proceed() as? Int ?: 0
            if (chain.thisObject === targetDataSource) {
                hostRowCount = raw
                raw + injectedRows.size
            } else {
                raw
            }
        }

        hookMethod(itemMethod) { chain ->
            val position = (try {
                chain.getArg(0)
            } catch (_: Throwable) {
                null
            }) as? Int ?: -1
            val rows = injectedRows
            if (chain.thisObject === targetDataSource && rows.isNotEmpty() && hostRowCount >= 0 &&
                position >= hostRowCount && position < hostRowCount + rows.size
            ) {
                rows[position - hostRowCount].model
            } else {
                chain.proceed()
            }
        }
        logInfo("Sing Settings: hooked action sheet data source ${cls.name}")
    }

    /**
     * The host binds its own click handler on every row view, so each extra row gets a click
     * listener of its own after each layout pass. Rows are found by their title text.
     */
    private fun installRowClicks(sheetView: View, list: View?, rows: List<InjectedRow>) {
        val container = list as? ViewGroup ?: sheetView as? ViewGroup ?: return
        val listener = ViewTreeObserver.OnGlobalLayoutListener {
            for (row in rows) {
                val rowView = findRowView(container, row.title) ?: continue
                rowView.setOnClickListener {
                    logInfo("Menu row tapped in now-playing menu: ${row.title}")
                    try {
                        row.action()
                    } catch (t: Throwable) {
                        logError("Menu row action failed: ${t.message}", t)
                    }
                }
                rowView.isClickable = true
                rowView.isFocusable = true
                keepTitleOnOneLine(rowView, row.title)
            }
        }
        sheetView.viewTreeObserver.addOnGlobalLayoutListener(listener)
    }

    private fun findRowView(group: ViewGroup, title: String): View? {
        for (i in 0 until group.childCount) {
            val child = group.getChildAt(i)
            if (containsText(child, title, 0)) return child
        }
        return null
    }

    /**
     * A long title such as "Lyrics from: LyricsPlus (QQ)" would wrap to a second line and make
     * the row taller than the host rows, so it is cut off with "..." instead.
     */
    private fun keepTitleOnOneLine(rowView: View, title: String) {
        val textView = findTitleTextView(rowView, title) ?: return
        textView.maxLines = 1
        textView.ellipsize = TextUtils.TruncateAt.END
    }

    private fun findTitleTextView(view: View, text: String): TextView? {
        if (view is TextView && view.text?.toString() == text) return view
        val group = view as? ViewGroup ?: return null
        for (i in 0 until group.childCount) {
            findTitleTextView(group.getChildAt(i), text)?.let { return it }
        }
        return null
    }

    private fun containsText(view: View, text: String, depth: Int): Boolean {
        if (view is TextView && view.text?.toString() == text) return true
        val group = view as? ViewGroup ?: return false
        if (depth >= 4) return false
        for (i in 0 until group.childCount) {
            if (containsText(group.getChildAt(i), text, depth + 1)) return true
        }
        return false
    }

    /** Closes the bottom sheet through its framework Dialog. */
    private fun dismissSheet(fragment: Any) {
        var cls: Class<*>? = fragment.javaClass
        while (cls != null) {
            for (field in cls.declaredFields) {
                if (Modifier.isStatic(field.modifiers) || field.type.isPrimitive) continue
                val value = try {
                    field.isAccessible = true
                    field.get(fragment)
                } catch (_: Throwable) {
                    null
                }
                if (value is Dialog) {
                    try {
                        value.dismiss()
                        return
                    } catch (t: Throwable) {
                        logError("Failed to dismiss action sheet dialog: ${t.message}", t)
                    }
                }
            }
            cls = cls.superclass
        }
        try {
            ReflectionUtils.callMethod(fragment, "dismissAllowingStateLoss")
        } catch (t: Throwable) {
            logError("Failed to dismiss action sheet: ${t.message}", t)
        }
    }

    private fun dp(context: Context, value: Int): Int =
        (value * context.resources.displayMetrics.density).toInt()

    private fun hostColor(context: Context, name: String): Int? {
        return try {
            val id = context.resources.getIdentifier(name, "color", HOST_PACKAGE)
            if (id == 0) null else context.getColor(id)
        } catch (_: Throwable) {
            null
        }
    }

    /** Reads a translated string straight from the module APK so it follows the module locale. */
    private fun moduleString(context: Context, name: String): String? {
        val res = moduleResources(context) ?: return null
        return try {
            val id = res.getIdentifier(name, "string", MODULE_PACKAGE)
            if (id == 0) null else res.getString(id)
        } catch (_: Throwable) {
            null
        }
    }

    private fun moduleDrawable(context: Context, name: String, tint: Int?): Drawable? {
        val res = moduleResources(context) ?: return null
        return try {
            val id = res.getIdentifier(name, "drawable", MODULE_PACKAGE)
            if (id == 0) return null
            ResourcesCompat.getDrawable(res, id, context.theme)?.mutate()?.apply {
                if (tint != null) setTint(tint)
            }
        } catch (t: Throwable) {
            logError("Failed to load module drawable $name: ${t.message}", t)
            null
        }
    }

    private fun moduleResources(context: Context): Resources? {
        cachedModuleResources?.let { return it }
        val path = resolveModuleApkPath()
        if (path.isNullOrEmpty()) return null
        return try {
            val assets = AssetManager::class.java.getDeclaredConstructor().newInstance() as AssetManager
            val addAssetPath = assets.javaClass.getMethod("addAssetPath", String::class.java)
            val cookie = addAssetPath.invoke(assets, path) as? Int ?: 0
            if (cookie == 0) throw IllegalStateException("addAssetPath failed for $path")
            Resources(assets, context.resources.displayMetrics, context.resources.configuration).also {
                cachedModuleResources = it
            }
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to load module resources for menu row", t)
            null
        }
    }

    private fun launchSingSettings(context: Context) {
        try {
            context.startActivity(Intent().apply {
                component = ComponentName(MODULE_PACKAGE, "org.francasio.sing.ui.MainActivity")
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP
                putExtra("from_apple_music", true)
            })
            logInfo("Launched Sing settings from now-playing menu")
        } catch (t: Throwable) {
            logError("Failed to launch Sing settings from menu: ${t.message}", t)
        }
    }
}

/**
 * Forces the icon to the host row icon size. The sheet sizes its icon view from the drawable's
 * intrinsic size, so a 36dp module icon would make the row taller and push the title right.
 */
private class FixedSizeDrawable(
    private val base: Drawable,
    private val sizePx: Int
) : Drawable() {
    override fun draw(canvas: Canvas) {
        base.setBounds(bounds)
        base.draw(canvas)
    }

    override fun setAlpha(alpha: Int) {
        base.alpha = alpha
    }

    override fun setColorFilter(colorFilter: ColorFilter?) {
        base.colorFilter = colorFilter
    }

    @Deprecated("Deprecated in Drawable")
    override fun getOpacity(): Int = base.opacity

    override fun getIntrinsicWidth(): Int = sizePx

    override fun getIntrinsicHeight(): Int = sizePx
}
