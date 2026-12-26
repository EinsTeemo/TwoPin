package app.twopin.duo

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.os.Bundle
import android.text.format.DateFormat
import android.text.format.DateUtils
import android.util.Log
import android.view.View
import android.widget.RemoteViews
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.maplibre.android.MapLibre
import org.maplibre.android.camera.CameraPosition
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.maps.Style
import org.maplibre.android.snapshotter.MapSnapshotter
import java.util.Date
import kotlin.coroutines.resume
import kotlin.math.cos
import kotlin.math.pow

/**
 * Home screen widget with the other phone's last position. It is refreshed after every position this
 * phone sends, when the app shows something new, by its button, and every 30 minutes by Android.
 */
class PartnerWidget : AppWidgetProvider() {
    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) = refresh(context)

    override fun onAppWidgetOptionsChanged(context: Context, manager: AppWidgetManager, id: Int, options: Bundle) =
        refresh(context)

    override fun onDeleted(context: Context, ids: IntArray) = ids.forEach { maps.remove(it) }

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_REFRESH) return super.onReceive(context, intent)
        val busy = RemoteViews(context.packageName, R.layout.partner_widget)
        busy.setTextViewText(R.id.seen, "Refreshing…")
        AppWidgetManager.getInstance(context).partiallyUpdateAppWidget(ids(context), busy)
        refresh(context)
    }

    private fun refresh(context: Context) {
        val pending = goAsync()
        MainScope().launch {
            try {
                withTimeoutOrNull(40_000) { update(context.applicationContext) }
            } finally {
                pending.finish()
            }
        }
    }

    private class CachedMap(val lat: Double, val lon: Double, val accuracy: Double, val w: Int, val h: Int, val image: Bitmap)

    companion object {
        private const val TAG = "TwoPin"
        private const val ACTION_REFRESH = "app.twopin.duo.REFRESH_WIDGET"
        private const val BAR_DP = 52
        private const val ZOOM = 13.0
        private val mutex = Mutex()

        /** Map pictures by widget, so an unchanged position costs no new map. */
        private val maps = HashMap<Int, CachedMap>()

        private fun ids(context: Context) = AppWidgetManager.getInstance(context)
            .getAppWidgetIds(ComponentName(context, PartnerWidget::class.java))

        suspend fun update(context: Context) = withContext(Dispatchers.Main) {
            mutex.withLock {
                val ids = ids(context)
                if (ids.isEmpty()) return@withLock
                Store.init(context)
                val pairing = Store.state.value.pairing
                // The last position survives a restart, encrypted with the pairing key.
                val cache = context.getSharedPreferences("widget", Context.MODE_PRIVATE)
                var last: Position? = null
                var note: String? = null
                if (pairing == null) {
                    note = "Open TwoPin to pair"
                } else {
                    try {
                        last = Api.fetchPartner(pairing)
                        if (last == null) note = "Not sharing right now"
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Log.w(TAG, "Widget refresh failed: ${e.javaClass.simpleName}")
                        note = "Not updated"
                        last = cache.getString("last", null)?.let {
                            runCatching { Sealed.open(it, pairing.key, pairing.partnerRole) }.getOrNull()
                        }
                    }
                }
                val sealed = if (pairing != null) last?.let { Sealed.seal(it, pairing.key, pairing.partnerRole) } else null
                cache.edit().putString("last", sealed).apply()
                if (last == null) maps.clear()
                for (id in ids) {
                    AppWidgetManager.getInstance(context).updateAppWidget(id, views(context, id, last, note))
                }
            }
        }

        private suspend fun views(context: Context, id: Int, p: Position?, note: String?): RemoteViews {
            val v = RemoteViews(context.packageName, R.layout.partner_widget)
            v.setOnClickPendingIntent(
                android.R.id.background,
                PendingIntent.getActivity(
                    context, 0, Intent(context, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE,
                ),
            )
            v.setOnClickPendingIntent(
                R.id.refresh,
                PendingIntent.getBroadcast(
                    context, 0, Intent(context, PartnerWidget::class.java).setAction(ACTION_REFRESH),
                    PendingIntent.FLAG_IMMUTABLE,
                ),
            )
            if (p == null) {
                v.setTextViewText(R.id.message, note)
                v.setTextViewText(R.id.name, "Other phone")
                v.setViewVisibility(R.id.seen, View.GONE)
                v.setViewVisibility(R.id.map, View.GONE)
                return v
            }
            val overdue = System.currentTimeMillis() / 1000 - p.time > p.everyMinutes * 120 + 60
            v.setTextViewText(R.id.name, p.name)
            v.setViewVisibility(R.id.seen, View.VISIBLE)
            v.setTextViewText(R.id.seen, "${note?.let { "$it ·" } ?: "Seen"} ${seen(context, p.time * 1000)}")
            v.setTextColor(R.id.seen, context.getColor(if (overdue) R.color.widget_overdue else R.color.widget_muted))
            val map = map(context, id, p)
            if (map == null) {
                v.setTextViewText(R.id.message, "Map not available")
                v.setViewVisibility(R.id.map, View.GONE)
            } else {
                v.setImageViewBitmap(R.id.map, map)
                v.setViewVisibility(R.id.map, View.VISIBLE)
            }
            return v
        }

        private fun seen(context: Context, time: Long): String {
            val clock = DateFormat.getTimeFormat(context).format(Date(time))
            return if (DateUtils.isToday(time)) clock else "${DateFormat.format("EEE", time)} $clock"
        }

        private suspend fun map(context: Context, id: Int, p: Position): Bitmap? {
            val options = AppWidgetManager.getInstance(context).getAppWidgetOptions(id)
            // In portrait the widget is as narrow as MIN_WIDTH and as tall as MAX_HEIGHT.
            val w = options.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, 0).takeIf { it > 0 } ?: 200
            val full = options.getInt(AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT, 0).takeIf { it > 0 } ?: 180
            val h = (full - BAR_DP).coerceAtLeast(60)
            maps[id]?.let {
                if (it.lat == p.lat && it.lon == p.lon && it.accuracy == p.accuracy && it.w == w && it.h == h) return it.image
            }
            val density = context.resources.displayMetrics.density.coerceAtMost(2.5f) // keeps the picture small
            val picture = withTimeoutOrNull(20_000) { snapshot(context, p, w, h, density) } ?: return null
            val image = picture.copy(Bitmap.Config.ARGB_8888, true)
            val canvas = Canvas(image)
            val x = image.width / 2f
            val y = image.height / 2f
            val paint = Paint(Paint.ANTI_ALIAS_FLAG)
            val metersPerDp = 78_271.517 * cos(Math.toRadians(p.lat)) / 2.0.pow(ZOOM)
            paint.color = 0x2E0B7A75
            canvas.drawCircle(x, y, (p.accuracy / metersPerDp).toFloat() * density, paint)
            paint.color = 0xFFFFFFFF.toInt()
            canvas.drawCircle(x, y, 11 * density, paint)
            paint.color = 0xFF0B7A75.toInt()
            canvas.drawCircle(x, y, 8 * density, paint)
            maps[id] = CachedMap(p.lat, p.lon, p.accuracy, w, h, image)
            return image
        }

        private suspend fun snapshot(context: Context, p: Position, w: Int, h: Int, density: Float): Bitmap? {
            MapLibre.getInstance(context)
            val options = MapSnapshotter.Options(w, h)
                .withPixelRatio(density)
                .withLogo(false)
                .withStyleBuilder(Style.Builder().fromUri(MAP_STYLE))
                .withCameraPosition(CameraPosition.Builder().target(LatLng(p.lat, p.lon)).zoom(ZOOM).build())
            return suspendCancellableCoroutine { cont ->
                val snapshotter = MapSnapshotter(context, options)
                cont.invokeOnCancellation { snapshotter.cancel() }
                snapshotter.start(
                    { if (cont.isActive) cont.resume(it.bitmap) },
                    {
                        Log.w(TAG, "Widget map failed")
                        if (cont.isActive) cont.resume(null)
                    },
                )
            }
        }
    }
}
