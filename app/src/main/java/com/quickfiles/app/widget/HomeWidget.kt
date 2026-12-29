package com.quickfiles.app.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.os.StatFs
import android.view.View
import android.widget.RemoteViews
import com.quickfiles.app.AppGraph
import com.quickfiles.app.MainActivity
import com.quickfiles.app.R
import com.quickfiles.app.data.SavedValue
import com.quickfiles.app.data.decodeLocation
import com.quickfiles.app.storage.INBOX_SOURCE
import com.quickfiles.app.storage.LOCAL_SOURCE
import com.quickfiles.app.storage.StorageLocation
import com.quickfiles.app.storage.VAULT_SOURCE
import com.quickfiles.app.ui.FolderShortcuts
import com.quickfiles.app.ui.formatBytes
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/** One folder row of the home screen widget. */
data class WidgetPlace(val label: String, val location: StorageLocation, val favorite: Boolean)

/** Free and total bytes of the phone storage. */
data class WidgetSpace(val free: Long, val total: Long) {
    val usedPercent: Int get() = if (total <= 0) 0 else ((total - free) * 100 / total).toInt().coerceIn(0, 100)
}

/**
 * Favorite and recent folders with the free space of the phone, on the home screen. It only reads what the app
 * already saved, and a row opens its folder the same way a pinned folder shortcut does.
 */
object HomeWidget {
    private val ROWS = intArrayOf(R.id.widget_row_1, R.id.widget_row_2, R.id.widget_row_3, R.id.widget_row_4)
    private const val HEADER_DP = 60
    private const val ROW_DP = 50

    /**
     * Favorites first, then recently visited folders, then two phone folders when there is neither.
     * Folders inside the locked vault are left out, so their names never show on the home screen.
     */
    fun places(favorites: List<SavedValue>, recents: List<SavedValue>, sourceName: (String) -> String): List<WidgetPlace> {
        fun read(values: List<SavedValue>, favorite: Boolean) = values.mapNotNull { value ->
            val location = runCatching { decodeLocation(value.value) }.getOrNull() ?: return@mapNotNull null
            if (location.sourceId == VAULT_SOURCE || location.sourceId == INBOX_SOURCE) return@mapNotNull null
            WidgetPlace(location.path.substringAfterLast('/').ifEmpty { sourceName(location.sourceId) }, location, favorite)
        }
        return (read(favorites, true) + read(recents, false)).distinctBy { it.location.key }.take(ROWS.size).ifEmpty {
            listOf(
                WidgetPlace(sourceName(LOCAL_SOURCE), StorageLocation(LOCAL_SOURCE), false),
                WidgetPlace("다운로드", StorageLocation(LOCAL_SOURCE, Environment.DIRECTORY_DOWNLOADS ?: "Download"), false),
            )
        }
    }

    /** How many rows fit; all of them when the launcher does not report a height. */
    fun rows(heightDp: Int): Int = if (heightDp <= 0) ROWS.size else ((heightDp - HEADER_DP) / ROW_DP).coerceIn(1, ROWS.size)

    fun views(context: Context, places: List<WidgetPlace>, space: WidgetSpace?, rows: Int): RemoteViews =
        RemoteViews(context.packageName, R.layout.widget_places).apply {
            setTextViewText(R.id.widget_space, space?.let { "여유 ${formatBytes(it.free)}" }.orEmpty())
            setProgressBar(R.id.widget_usage, 100, space?.usedPercent ?: 0, false)
            setOnClickPendingIntent(R.id.widget_header, open(context, Intent(context, MainActivity::class.java)
                .setAction(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)))
            ROWS.forEachIndexed { index, id ->
                val place = places.getOrNull(index)?.takeIf { index < rows }
                setViewVisibility(id, if (place == null) View.GONE else View.VISIBLE)
                if (place == null) return@forEachIndexed
                setTextViewText(id, place.label)
                setTextViewCompoundDrawablesRelative(id, if (place.favorite) R.drawable.ic_widget_star else R.drawable.ic_widget_folder, 0, 0, 0)
                setContentDescription(id, if (place.favorite) "즐겨찾기 ${place.label} 열기" else "${place.label} 열기")
                // The data only keeps the rows' pending intents apart; MainActivity reads the extra.
                setOnClickPendingIntent(id, open(context, FolderShortcuts.intent(context, place.location)
                    .setData(Uri.parse("gotgan-widget://folder/${FolderShortcuts.id(place.location)}"))))
            }
        }

    private fun open(context: Context, intent: Intent) =
        PendingIntent.getActivity(context, 0, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

    /** Redraws the widgets on the home screen, if there are any. */
    fun refresh(context: Context) {
        val manager = AppWidgetManager.getInstance(context) ?: return
        val ids = manager.getAppWidgetIds(ComponentName(context, HomeWidgetProvider::class.java))
        if (ids.isEmpty()) return
        context.sendBroadcast(Intent(context, HomeWidgetProvider::class.java).setAction(AppWidgetManager.ACTION_APPWIDGET_UPDATE)
            .putExtra(AppWidgetManager.EXTRA_APPWIDGET_IDS, ids))
    }

    internal suspend fun draw(context: Context, manager: AppWidgetManager, ids: IntArray) {
        val graph = AppGraph.get(context)
        val profiles = runCatching { graph.repository.connections.profiles.first() }.getOrDefault(emptyList())
        val places = places(graph.dao.savedValues("favorite:%"), graph.dao.savedValues("recent:%", 12)) { source ->
            if (source == LOCAL_SOURCE) "휴대폰 저장소"
            else graph.repository.volumes.volume(source)?.name ?: profiles.firstOrNull { it.id == source }?.name ?: "저장소"
        }
        val space = runCatching { StatFs(Environment.getExternalStorageDirectory().path).let { WidgetSpace(it.availableBytes, it.totalBytes) } }.getOrNull()
        val portrait = context.resources.configuration.orientation != Configuration.ORIENTATION_LANDSCAPE
        val heightKey = if (portrait) AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT else AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT
        ids.forEach { id -> manager.updateAppWidget(id, views(context, places, space, rows(manager.getAppWidgetOptions(id).getInt(heightKey)))) }
    }
}

class HomeWidgetProvider : AppWidgetProvider() {
    override fun onUpdate(context: Context, appWidgetManager: AppWidgetManager, appWidgetIds: IntArray) = draw(context, appWidgetManager, appWidgetIds)

    override fun onAppWidgetOptionsChanged(context: Context, appWidgetManager: AppWidgetManager, appWidgetId: Int, newOptions: Bundle) =
        draw(context, appWidgetManager, intArrayOf(appWidgetId))

    private fun draw(context: Context, manager: AppWidgetManager, ids: IntArray) {
        val pending = goAsync()
        AppGraph.get(context).scope.launch {
            // A widget that cannot be drawn keeps its last content; the next update tries again.
            try { HomeWidget.draw(context.applicationContext, manager, ids) }
            catch (e: Exception) { if (e is kotlinx.coroutines.CancellationException) throw e; android.util.Log.w("HomeWidget", "update failed", e) }
            finally { pending?.finish() }
        }
    }
}
