/*
 * LauncherActivity.kt
 * A light home screen for the head unit: clock, search, compass, speed, altitude, address,
 * two widget slots (map and this app's player) and a dock of apps. Nothing else.
 *
 * It can be opened like any app ("URL Radio Inicio") or chosen as the home app of the device.
 *
 * This file is part of URL Radio
 * Licensed under the MIT-License
 * http://opensource.org/licenses/MIT
 */

package com.jamal2367.urlradio.launcher

import android.Manifest
import android.annotation.SuppressLint
import android.appwidget.AppWidgetHost
import android.appwidget.AppWidgetHostView
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProviderInfo
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.location.Geocoder
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate as rotateDial
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.core.graphics.drawable.toBitmap
import com.jamal2367.urlradio.MainActivity
import com.jamal2367.urlradio.log.AppLog
import com.jamal2367.urlradio.widget.RadioWidget
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt


/* One launchable app */
private class AppEntry(val label: String, val component: ComponentName, val icon: ImageBitmap?)


class LauncherActivity : ComponentActivity(), SensorEventListener, LocationListener {

    private val prefs by lazy { getSharedPreferences("launcher", Context.MODE_PRIVATE) }
    private lateinit var host: AppWidgetHost
    private lateinit var widgetManager: AppWidgetManager

    // what the screen shows
    private var heading by mutableFloatStateOf(0f)
    private var speedKmh by mutableFloatStateOf(0f)
    private var altitudeM by mutableFloatStateOf(Float.NaN)
    private var address by mutableStateOf("")
    private val widgetIds = mutableStateMapOf<String, Int>()      // slot -> widget id
    private var pickSlot by mutableStateOf<String?>(null)          // slot waiting for a widget choice

    // a widget that is being bound or configured
    private var pendingId = -1
    private var pendingSlot = ""
    private var lastAddressAt: Location? = null

    private val locationPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted -> if (granted) startLocation() }


    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        widgetManager = AppWidgetManager.getInstance(this)
        host = AppWidgetHost(this, HOST_ID)
        for (slot in listOf(SLOT_MAP, SLOT_PLAYER)) {
            val id = prefs.getInt("widget_$slot", -1)
            if (id != -1 && widgetManager.getAppWidgetInfo(id) != null) widgetIds[slot] = id
        }
        // the player slot starts with this app's own widget
        if (!widgetIds.containsKey(SLOT_PLAYER)) bindWidget(SLOT_PLAYER, ComponentName(this, RadioWidget::class.java))

        setContent {
            MaterialTheme {
                HomeScreen()
            }
        }
    }

    override fun onStart() {
        super.onStart()
        try { host.startListening() } catch (e: Exception) { AppLog.e("Launcher", "startListening", e) }
    }

    override fun onStop() {
        try { host.stopListening() } catch (_: Exception) { }
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        val sensors = getSystemService(SENSOR_SERVICE) as SensorManager
        sensors.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)?.let { sensors.registerListener(this, it, SensorManager.SENSOR_DELAY_UI) }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED) startLocation()
        else locationPermission.launch(Manifest.permission.ACCESS_FINE_LOCATION)
    }

    override fun onPause() {
        (getSystemService(SENSOR_SERVICE) as SensorManager).unregisterListener(this)
        runCatching { (getSystemService(LOCATION_SERVICE) as LocationManager).removeUpdates(this) }
        super.onPause()
    }


    /* ---- compass ---- */

    private val rotation = FloatArray(9)
    private val orientation = FloatArray(3)

    override fun onSensorChanged(event: SensorEvent) {
        SensorManager.getRotationMatrixFromVector(rotation, event.values)
        SensorManager.getOrientation(rotation, orientation)
        val degrees = Math.toDegrees(orientation[0].toDouble()).toFloat()
        // small changes are ignored: the needle does not tremble
        if (abs(degrees - heading) > 1.5f) heading = degrees
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit


    /* ---- speed, altitude, address ---- */

    @SuppressLint("MissingPermission")
    private fun startLocation() {
        try {
            val lm = getSystemService(LOCATION_SERVICE) as LocationManager
            if (lm.isProviderEnabled(LocationManager.GPS_PROVIDER)) lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000L, 0f, this)
        } catch (e: Exception) {
            AppLog.e("Launcher", "location", e)
        }
    }

    override fun onLocationChanged(location: Location) {
        speedKmh = if (location.hasSpeed()) location.speed * 3.6f else 0f
        if (location.hasAltitude()) altitudeM = location.altitude.toFloat()
        // the street is looked up only after a real move, and never on the main thread
        val last = lastAddressAt
        if (last == null || last.distanceTo(location) > 150f) {
            lastAddressAt = location
            Thread {
                val line = runCatching {
                    if (!Geocoder.isPresent()) null
                    else @Suppress("DEPRECATION") Geocoder(this, Locale("es")).getFromLocation(location.latitude, location.longitude, 1)
                        ?.firstOrNull()?.let { it.thoroughfare ?: it.getAddressLine(0) }
                }.getOrNull()
                if (line != null) runOnUiThread { address = line }
            }.start()
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) = Unit
    override fun onProviderEnabled(provider: String) = startLocation()
    override fun onProviderDisabled(provider: String) = Unit


    /* ---- widgets ---- */

    private fun bindWidget(slot: String, provider: ComponentName) {
        val id = host.allocateAppWidgetId()
        pendingId = id
        pendingSlot = slot
        if (widgetManager.bindAppWidgetIdIfAllowed(id, provider)) {
            afterBind(id, slot)
        } else {
            // Android asks once for permission to show that widget
            val intent = Intent(AppWidgetManager.ACTION_APPWIDGET_BIND)
                .putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, id)
                .putExtra(AppWidgetManager.EXTRA_APPWIDGET_PROVIDER, provider)
            @Suppress("DEPRECATION") startActivityForResult(intent, REQ_BIND)
        }
    }

    private fun afterBind(id: Int, slot: String) {
        val info = widgetManager.getAppWidgetInfo(id)
        if (info?.configure != null) {
            try {
                host.startAppWidgetConfigureActivityForResult(this, id, 0, REQ_CONFIG, null)
                return
            } catch (e: Exception) {
                AppLog.e("Launcher", "configure", e)
            }
        }
        saveWidget(slot, id)
    }

    private fun saveWidget(slot: String, id: Int) {
        widgetIds[slot]?.let { old -> if (old != id) host.deleteAppWidgetId(old) }
        prefs.edit().putInt("widget_$slot", id).apply()
        widgetIds[slot] = id
        pendingId = -1
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION") super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_BIND && requestCode != REQ_CONFIG) return
        val id = data?.getIntExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, pendingId) ?: pendingId
        if (resultCode != RESULT_OK) {
            if (id != -1) host.deleteAppWidgetId(id)
            pendingId = -1
            return
        }
        if (requestCode == REQ_BIND) afterBind(id, pendingSlot) else saveWidget(pendingSlot, id)
    }

    private fun launch(component: ComponentName) {
        try {
            startActivity(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setComponent(component).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED))
        } catch (e: Exception) {
            AppLog.e("Launcher", "could not open $component", e)
        }
    }


    /* ---- the screen ---- */

    @OptIn(ExperimentalFoundationApi::class)
    @Composable
    private fun HomeScreen() {
        var showDrawer by remember { mutableStateOf(false) }
        var apps by remember { mutableStateOf<List<AppEntry>>(emptyList()) }
        val dock = remember { mutableStateListOf<String>().apply { addAll(loadDock()) } }

        LaunchedEffect(Unit) { apps = withContext(Dispatchers.IO) { loadApps() } }
        BackHandler(enabled = showDrawer) { showDrawer = false }

        Box(Modifier.fillMaxSize().background(Color(0xFF0B0F1A))) {
            Column(Modifier.fillMaxSize().padding(10.dp)) {

                // top bar: settings, all apps, clock, search
                Row(Modifier.fillMaxWidth().height(56.dp), verticalAlignment = Alignment.CenterVertically) {
                    TopButton("⚙") { startActivity(Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                    Spacer(Modifier.width(10.dp))
                    TopButton("▦") { showDrawer = true }
                    Spacer(Modifier.width(16.dp))
                    ClockText()
                    Spacer(Modifier.width(16.dp))
                    Box(
                        Modifier.weight(1f).height(44.dp).clip(RoundedCornerShape(22.dp)).background(Color(0xFF1C2333))
                            .clickable { runCatching { startActivity(Intent(Intent.ACTION_WEB_SEARCH).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } }
                            .padding(horizontal = 18.dp),
                        contentAlignment = Alignment.CenterStart,
                    ) { Text("Buscar con Google", color = Color(0xFFB0B6C5), fontSize = 16.sp) }
                }

                Spacer(Modifier.height(8.dp))

                // body: data, map, player
                Row(Modifier.weight(1f).fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    DataPanel(Modifier.weight(0.8f).fillMaxHeight())
                    WidgetSlot(SLOT_MAP, "Elegir mapa", Modifier.weight(1.5f).fillMaxHeight())
                    WidgetSlot(SLOT_PLAYER, "Elegir reproductor", Modifier.weight(1.1f).fillMaxHeight())
                }

                Spacer(Modifier.height(8.dp))

                // dock
                Row(Modifier.fillMaxWidth().height(76.dp), horizontalArrangement = Arrangement.spacedBy(18.dp), verticalAlignment = Alignment.CenterVertically) {
                    for (key in dock.toList()) {
                        val app = apps.firstOrNull { it.component.flattenToString() == key } ?: continue
                        Box(
                            Modifier.size(68.dp).clip(RoundedCornerShape(16.dp))
                                .combinedClickable(
                                    onClick = { launch(app.component) },
                                    onLongClick = { dock.remove(key); saveDock(dock) },
                                ),
                            contentAlignment = Alignment.Center,
                        ) { app.icon?.let { Image(it, app.label, Modifier.size(60.dp)) } }
                    }
                    Box(
                        Modifier.size(56.dp).clip(CircleShape).background(Color(0xFF1C2333)).clickable { showDrawer = true },
                        contentAlignment = Alignment.Center,
                    ) { Text("+", color = Color.White, fontSize = 28.sp) }
                }
            }

            if (showDrawer) {
                Drawer(apps, onClose = { showDrawer = false }, onOpen = { showDrawer = false; launch(it.component) },
                    onAddToDock = { app ->
                        val key = app.component.flattenToString()
                        if (key !in dock) { dock.add(key); saveDock(dock) }
                        showDrawer = false
                    })
            }
            pickSlot?.let { slot -> WidgetPicker(slot) }
        }
    }

    @Composable
    private fun TopButton(symbol: String, onClick: () -> Unit) {
        Box(Modifier.size(48.dp).clip(CircleShape).background(Color(0xFF1C2333)).clickable(onClick = onClick), contentAlignment = Alignment.Center) {
            Text(symbol, color = Color.White, fontSize = 24.sp)
        }
    }

    @Composable
    private fun ClockText() {
        var now by remember { mutableStateOf(Date()) }
        LaunchedEffect(Unit) { while (true) { now = Date(); delay(10_000) } }
        Text(SimpleDateFormat("HH:mm", Locale.getDefault()).format(now), color = Color.White, fontSize = 40.sp, fontWeight = FontWeight.Bold)
    }

    @Composable
    private fun DataPanel(modifier: Modifier) {
        Column(modifier.clip(RoundedCornerShape(24.dp)).background(Color(0xFF131A2A)).padding(12.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Canvas(Modifier.size(96.dp)) {
                val r = size.minDimension / 2f
                drawCircle(Color(0xFF3A4562), radius = r - 2f, style = Stroke(width = 4f))
                // the dial turns against the heading, so the red N always points north
                val rot = -heading
                rotateDial(rot, center) {
                    drawLine(Color(0xFFE53935), center, Offset(center.x, center.y - r + 8f), strokeWidth = 8f)
                    drawLine(Color(0xFFB0B6C5), center, Offset(center.x, center.y + r - 8f), strokeWidth = 5f)
                }
            }
            Text("${((heading + 360f) % 360f).roundToInt()}°", color = Color(0xFFB0B6C5), fontSize = 16.sp)
            Spacer(Modifier.height(10.dp))
            Text(speedKmh.roundToInt().toString(), color = Color.White, fontSize = 64.sp, fontWeight = FontWeight.Bold)
            Text("km/h", color = Color(0xFFB0B6C5), fontSize = 14.sp)
            Spacer(Modifier.height(6.dp))
            Text(if (altitudeM.isNaN()) "▲ —" else "▲ ${altitudeM.roundToInt()} m", color = Color.White, fontSize = 20.sp)
            Spacer(Modifier.weight(1f))
            Text(address, color = Color(0xFFB0B6C5), fontSize = 14.sp, maxLines = 3, overflow = TextOverflow.Ellipsis)
        }
    }

    /* A place for a widget: shown if one is chosen, otherwise a button; long press changes it */
    @OptIn(ExperimentalFoundationApi::class)
    @Composable
    private fun WidgetSlot(slot: String, emptyLabel: String, modifier: Modifier) {
        val id = widgetIds[slot]
        val info = id?.let { widgetManager.getAppWidgetInfo(it) }
        Box(modifier.clip(RoundedCornerShape(24.dp)).background(Color(0xFF131A2A)), contentAlignment = Alignment.Center) {
            if (id != null && info != null) {
                AndroidView(
                    modifier = Modifier.fillMaxSize(),
                    factory = { ctx -> host.createView(ctx.applicationContext, id, info) as AppWidgetHostView },
                    update = { view -> view.updateAppWidgetSize(null, 150, 150, 2000, 2000) },
                )
                // a thin strip at the top edge changes the widget without disturbing the taps inside it
                Box(Modifier.align(Alignment.TopCenter).fillMaxWidth().height(14.dp).combinedClickable(onClick = {}, onLongClick = { pickSlot = slot }))
            } else {
                Button(onClick = { pickSlot = slot }) { Text(emptyLabel) }
            }
        }
    }

    @Composable
    private fun WidgetPicker(slot: String) {
        val providers = remember { widgetManager.installedProviders.sortedBy { it.loadLabel(packageManager).lowercase() } }
        AlertDialog(
            onDismissRequest = { pickSlot = null },
            title = { Text("Elegir widget") },
            text = {
                LazyColumn(Modifier.height(320.dp)) {
                    items(providers) { p: AppWidgetProviderInfo ->
                        Text(
                            "${p.loadLabel(packageManager)}  ·  ${p.provider.packageName.substringAfterLast('.')}",
                            Modifier.fillMaxWidth().clickable { pickSlot = null; bindWidget(slot, p.provider) }.padding(vertical = 12.dp),
                            fontSize = 17.sp,
                        )
                    }
                }
            },
            confirmButton = { TextButton(onClick = { pickSlot = null }) { Text("Cancelar") } },
        )
    }

    @OptIn(ExperimentalFoundationApi::class)
    @Composable
    private fun Drawer(apps: List<AppEntry>, onClose: () -> Unit, onOpen: (AppEntry) -> Unit, onAddToDock: (AppEntry) -> Unit) {
        Column(Modifier.fillMaxSize().background(Color(0xF00B0F1A)).padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Aplicaciones  ·  mantén pulsado para ponerla en la barra", color = Color(0xFFB0B6C5), fontSize = 16.sp, modifier = Modifier.weight(1f))
                TextButton(onClick = onClose) { Text("Cerrar", fontSize = 18.sp) }
            }
            LazyVerticalGrid(GridCells.Adaptive(110.dp), Modifier.fillMaxSize()) {
                items(apps) { app ->
                    Column(
                        Modifier.padding(6.dp).clip(RoundedCornerShape(14.dp))
                            .combinedClickable(onClick = { onOpen(app) }, onLongClick = { onAddToDock(app) })
                            .padding(8.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        app.icon?.let { Image(it, app.label, Modifier.size(56.dp)) }
                        Text(app.label, color = Color.White, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        }
    }


    /* ---- apps and dock ---- */

    private fun loadApps(): List<AppEntry> {
        val query = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        return packageManager.queryIntentActivities(query, 0)
            .map { ri ->
                val comp = ComponentName(ri.activityInfo.packageName, ri.activityInfo.name)
                val icon = runCatching { ri.loadIcon(packageManager).toBitmap(96, 96).asImageBitmap() }.getOrNull()
                AppEntry(ri.loadLabel(packageManager).toString(), comp, icon)
            }
            .sortedBy { it.label.lowercase() }
    }

    private fun loadDock(): List<String> {
        val saved = prefs.getString("dock", null)
        if (saved != null) return saved.split("|").filter { it.isNotEmpty() }
        // first time: this app, the vendor FM tuner and the system settings
        return listOf(
            ComponentName(this, MainActivity::class.java).flattenToString(),
            "com.acloud.stub.extradio/com.acloud.stub.extradio.QtActivity",
        )
    }

    private fun saveDock(dock: List<String>) {
        prefs.edit().putString("dock", dock.joinToString("|")).apply()
    }


    companion object {
        private const val HOST_ID = 4711
        private const val REQ_BIND = 7001
        private const val REQ_CONFIG = 7002
        private const val SLOT_MAP = "map"
        private const val SLOT_PLAYER = "player"
    }
}
