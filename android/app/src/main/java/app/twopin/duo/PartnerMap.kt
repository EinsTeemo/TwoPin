package app.twopin.duo

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import org.maplibre.android.MapLibre
import org.maplibre.android.camera.CameraUpdateFactory
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.maps.MapLibreMap
import org.maplibre.android.maps.MapView
import org.maplibre.android.maps.Style
import org.maplibre.android.style.layers.CircleLayer
import org.maplibre.android.style.layers.PropertyFactory
import org.maplibre.android.style.sources.GeoJsonSource
import org.maplibre.geojson.Point

const val MAP_STYLE = "https://tiles.openfreemap.org/styles/liberty"

/** OpenStreetMap map (tiles from openfreemap.org, no account or API key). Centers again whenever [centered] changes. */
@Composable
fun PartnerMap(partner: Position?, centered: Int, modifier: Modifier) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var map by remember { mutableStateOf<MapLibreMap?>(null) }
    var style by remember { mutableStateOf<Style?>(null) }
    val view = remember {
        MapLibre.getInstance(context)
        MapView(context).apply {
            onCreate(null)
            getMapAsync { m ->
                map = m
                m.setStyle(MAP_STYLE) { style = it }
            }
        }
    }

    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> view.onStart()
                Lifecycle.Event.ON_RESUME -> view.onResume()
                Lifecycle.Event.ON_PAUSE -> view.onPause()
                Lifecycle.Event.ON_STOP -> view.onStop()
                else -> {}
            }
        }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            if (lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) view.onPause()
            if (lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) view.onStop()
            view.onDestroy()
        }
    }

    LaunchedEffect(partner?.lat, partner?.lon, style, centered) {
        val s = style ?: return@LaunchedEffect
        if (partner == null) {
            s.removeLayer("partner")
            s.removeSource("partner")
            return@LaunchedEffect
        }
        val point = Point.fromLngLat(partner.lon, partner.lat)
        val source = s.getSourceAs<GeoJsonSource>("partner")
        if (source == null) {
            s.addSource(GeoJsonSource("partner", point))
            s.addLayer(
                CircleLayer("partner", "partner").withProperties(
                    PropertyFactory.circleRadius(10f),
                    PropertyFactory.circleColor("#0B7A75"),
                    PropertyFactory.circleStrokeColor("#FFFFFF"),
                    PropertyFactory.circleStrokeWidth(3f),
                ),
            )
        } else {
            source.setGeoJson(point)
        }
        map?.animateCamera(CameraUpdateFactory.newLatLngZoom(LatLng(partner.lat, partner.lon), 14.5))
    }

    AndroidView(factory = { view }, modifier = modifier)
}
