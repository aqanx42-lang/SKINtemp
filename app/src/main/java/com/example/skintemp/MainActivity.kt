package com.example.skintemp

import android.Manifest
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.wear.compose.foundation.lazy.ScalingLazyColumn
import androidx.wear.compose.foundation.lazy.rememberScalingLazyListState
import androidx.wear.compose.material.Chip
import androidx.wear.compose.material.ChipDefaults
import androidx.wear.compose.material.MaterialTheme
import androidx.wear.compose.material.Scaffold
import androidx.wear.compose.material.Text
import androidx.wear.compose.material.TimeText
import androidx.wear.compose.material.Vignette
import androidx.wear.compose.material.VignettePosition
import java.util.Locale
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.sqrt

const val MOBVOI_TEMP_TYPE = 33171602

enum class Scale(val label: String, val div: Float?) {
    AUTO("Auto", null),
    D1("÷1", 1f),
    D10("÷10", 10f),
    D100("÷100", 100f),
    D1000("÷1000", 1000f);

    fun next(): Scale {
        val all = values()
        return all[(ordinal + 1) % all.size]
    }
}

data class DashItem(val label: String, val value: String, val sub: String = "")
data class SensorRow(val title: String, val info: String, val values: String)

fun toCelsius(raw: Float, scale: Scale): Float {
    val d = scale.div ?: run {
        val a = abs(raw)
        when {
            a < 100f -> 1f
            a < 1000f -> 10f
            a < 10000f -> 100f
            else -> 1000f
        }
    }
    return raw / d
}

fun f(v: Float, digits: Int): String =
    String.format(Locale.getDefault(), "%." + digits + "f", v)

fun fmtVal(v: Float): String = if (abs(v) >= 1000f) f(v, 0) else f(v, 2)

fun fmtRaw(values: FloatArray): String =
    values.take(3).joinToString(" | ") { v ->
        if (v == v.toLong().toFloat()) v.toLong().toString() else f(v, 2)
    }

fun dirName(deg: Float): String {
    val names = arrayOf("N", "NE", "E", "SE", "S", "SW", "W", "NW")
    return names[((deg + 22.5f) / 45f).toInt() % 8]
}

class MainActivity : ComponentActivity(), SensorEventListener {

    private lateinit var sm: SensorManager
    private lateinit var lm: LocationManager
    private lateinit var prefs: SharedPreferences
    private val handler = Handler(Looper.getMainLooper())

    private var listed: List<Sensor> = emptyList()
    private var byType: Map<Int, Sensor> = emptyMap()
    private val latest = HashMap<String, FloatArray>()

    @Volatile private var soundDb: Float? = null
    @Volatile private var audioRunning = false
    @Volatile private var lastLoc: Location? = null

    private val tick = mutableStateOf(0)
    private val scale = mutableStateOf(Scale.AUTO)

    private val ticker = object : Runnable {
        override fun run() {
            tick.value = tick.value + 1
            handler.postDelayed(this, 500)
        }
    }

    private val locListener = object : LocationListener {
        override fun onLocationChanged(location: Location) {
            lastLoc = location
        }
    }

    private val permLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            startAll()
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        sm = getSystemService(SENSOR_SERVICE) as SensorManager
        lm = getSystemService(LOCATION_SERVICE) as LocationManager
        prefs = getSharedPreferences("skintemp", MODE_PRIVATE)
        scale.value = Scale.values().getOrElse(prefs.getInt("scale", 0)) { Scale.AUTO }

        val all = sm.getSensorList(Sensor.TYPE_ALL)
        listed = all
            .filter { !it.isWakeUpSensor && it.reportingMode != Sensor.REPORTING_MODE_ONE_SHOT }
            .sortedBy { it.type }
        val m = HashMap<Int, Sensor>()
        for (s in listed) {
            if (!m.containsKey(s.type)) m[s.type] = s
        }
        byType = m

        val wanted = arrayOf(
            Manifest.permission.BODY_SENSORS,
            Manifest.permission.ACTIVITY_RECOGNITION,
            Manifest.permission.RECORD_AUDIO,
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION,
        )
        val missing = wanted.filter { !granted(it) }
        if (missing.isNotEmpty()) permLauncher.launch(missing.toTypedArray())

        setContent {
            MaterialTheme {
                val t = tick.value
                val dash = buildDashboard()
                val rows = buildRows()
                AllSensorsScreen(t, dash, rows, scale.value) {
                    scale.value = scale.value.next()
                    prefs.edit().putInt("scale", scale.value.ordinal).apply()
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        startAll()
        handler.removeCallbacks(ticker)
        handler.post(ticker)
    }

    override fun onPause() {
        super.onPause()
        handler.removeCallbacks(ticker)
        sm.unregisterListener(this)
        stopAudio()
        stopGps()
    }

    private fun granted(p: String): Boolean =
        checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED

    private fun startAll() {
        registerAll()
        startAudio()
        startGps()
    }

    private fun key(s: Sensor): String = s.type.toString() + "|" + s.name

    private fun has(type: Int): Boolean = byType.containsKey(type)

    private fun vals(type: Int): FloatArray? {
        val s = byType[type] ?: return null
        return latest[key(s)]
    }

    private fun registerAll() {
        sm.unregisterListener(this)
        for (s in listed) {
            try {
                sm.registerListener(this, s, SensorManager.SENSOR_DELAY_NORMAL)
            } catch (e: Exception) {
            }
        }
    }

    override fun onSensorChanged(event: SensorEvent) {
        latest[key(event.sensor)] = event.values.clone()
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    // ---------- GPS ----------
    private fun startGps() {
        if (!granted(Manifest.permission.ACCESS_FINE_LOCATION)) return
        try {
            lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000L, 0f, locListener)
        } catch (e: Exception) {
        }
    }

    private fun stopGps() {
        try {
            lm.removeUpdates(locListener)
        } catch (e: Exception) {
        }
    }

    // ---------- Dźwięk (mikrofon) ----------
    private fun startAudio() {
        if (audioRunning) return
        if (!granted(Manifest.permission.RECORD_AUDIO)) return
        audioRunning = true
        Thread {
            var rec: AudioRecord? = null
            try {
                val rate = 16000
                val min = AudioRecord.getMinBufferSize(
                    rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
                )
                if (min <= 0) return@Thread
                val r = AudioRecord(
                    MediaRecorder.AudioSource.MIC, rate,
                    AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, min * 2
                )
                rec = r
                if (r.state != AudioRecord.STATE_INITIALIZED) return@Thread
                r.startRecording()
                val buf = ShortArray(rate / 4)
                while (audioRunning) {
                    val n = r.read(buf, 0, buf.size)
                    if (n > 0) {
                        var sum = 0.0
                        for (i in 0 until n) {
                            val v = buf[i].toDouble()
                            sum += v * v
                        }
                        val rms = sqrt(sum / n)
                        soundDb = (20.0 * log10(max(rms, 1.0))).toFloat()
                    }
                }
            } catch (e: Exception) {
            } finally {
                try {
                    rec?.stop()
                } catch (e: Exception) {
                }
                rec?.release()
                audioRunning = false
            }
        }.start()
    }

    private fun stopAudio() {
        audioRunning = false
    }

    // ---------- Kompas ----------
    private fun heading(): Float? {
        val r = FloatArray(9)
        val rv = vals(Sensor.TYPE_ROTATION_VECTOR)
        if (rv != null) {
            SensorManager.getRotationMatrixFromVector(r, rv)
        } else {
            val a = vals(Sensor.TYPE_ACCELEROMETER) ?: return null
            val m = vals(Sensor.TYPE_MAGNETIC_FIELD) ?: return null
            if (!SensorManager.getRotationMatrix(r, null, a, m)) return null
        }
        val o = FloatArray(3)
        SensorManager.getOrientation(r, o)
        var deg = Math.toDegrees(o[0].toDouble()).toFloat()
        if (deg < 0f) deg += 360f
        return deg
    }

    // ---------- Pulpit ----------
    private fun buildDashboard(): List<DashItem> {
        val out = ArrayList<DashItem>()

        val names = ArrayList<String>()
        if (!granted(Manifest.permission.BODY_SENSORS)) names.add("czujniki ciała")
        if (!granted(Manifest.permission.RECORD_AUDIO)) names.add("mikrofon")
        if (!granted(Manifest.permission.ACCESS_FINE_LOCATION)) names.add("lokalizacja")
        if (!granted(Manifest.permission.ACTIVITY_RECOGNITION)) names.add("aktywność")
        if (names.isNotEmpty()) {
            out.add(DashItem("Brak zgód", names.joinToString(", "), "Ustawienia → Aplikacje"))
        }

        // Tętno
        val hr = vals(Sensor.TYPE_HEART_RATE)
        out.add(
            DashItem(
                "Tętno",
                when {
                    !has(Sensor.TYPE_HEART_RATE) -> "brak czujnika"
                    hr == null -> "czekam…"
                    hr[0] <= 0f -> "mierzę…"
                    else -> f(hr[0], 0) + " bpm"
                }
            )
        )

        // Skóra
        val skin = vals(MOBVOI_TEMP_TYPE)
        if (has(MOBVOI_TEMP_TYPE)) {
            out.add(
                if (skin == null) DashItem("Temperatura skóry", "czekam…")
                else DashItem(
                    "Temperatura skóry",
                    f(toCelsius(skin[0], scale.value), 1) + " °C",
                    "surowa: " + fmtRaw(skin)
                )
            )
        }

        // Otoczenie
        val amb = vals(Sensor.TYPE_AMBIENT_TEMPERATURE)
        if (has(Sensor.TYPE_AMBIENT_TEMPERATURE)) {
            out.add(
                DashItem(
                    "Temperatura otoczenia",
                    if (amb == null) "czekam…" else f(amb[0], 1) + " °C"
                )
            )
        }

        // Ciśnienie i wysokość
        val p = vals(Sensor.TYPE_PRESSURE)
        if (!has(Sensor.TYPE_PRESSURE)) {
            out.add(DashItem("Ciśnienie", "brak czujnika"))
        } else if (p == null) {
            out.add(DashItem("Ciśnienie", "czekam…"))
        } else {
            out.add(DashItem("Ciśnienie", f(p[0], 1) + " hPa"))
            val alt = SensorManager.getAltitude(SensorManager.PRESSURE_STANDARD_ATMOSPHERE, p[0])
            out.add(DashItem("Wysokość (ciśnienie)", f(alt, 0) + " m", "przybliżona"))
        }

        // Światło
        val lux = vals(Sensor.TYPE_LIGHT)
        out.add(
            DashItem(
                "Światło",
                when {
                    !has(Sensor.TYPE_LIGHT) -> "brak czujnika"
                    lux == null -> "czekam…"
                    lux[0] < 10f -> f(lux[0], 1) + " lx"
                    else -> f(lux[0], 0) + " lx"
                }
            )
        )

        // Kompas
        val h = heading()
        out.add(
            DashItem(
                "Kompas",
                if (h == null) "brak czujnika" else f(h, 0) + "° " + dirName(h),
                "trzymaj zegarek poziomo"
            )
        )

        // Poziomica
        val a = vals(Sensor.TYPE_ACCELEROMETER)
        if (a != null) {
            val tx = Math.toDegrees(atan2(a[0].toDouble(), a[2].toDouble())).toFloat()
            val ty = Math.toDegrees(atan2(a[1].toDouble(), a[2].toDouble())).toFloat()
            out.add(DashItem("Poziomica", "X " + f(tx, 1) + "°  Y " + f(ty, 1) + "°"))
        } else {
            out.add(DashItem("Poziomica", "brak czujnika"))
        }

        // Dźwięk
        val db = soundDb
        out.add(
            DashItem(
                "Dźwięk",
                if (db == null) "czekam…" else f(db, 0) + " dB",
                "przybliżony, niekalibrowany"
            )
        )

        // GPS
        val loc = lastLoc
        out.add(
            DashItem(
                "Prędkość (GPS)",
                if (loc == null) "szukam GPS…"
                else f(if (loc.hasSpeed()) loc.speed * 3.6f else 0f, 1) + " km/h",
                if (loc == null) "najlepiej na zewnątrz" else ""
            )
        )
        if (loc != null && loc.hasAltitude()) {
            out.add(DashItem("Wysokość (GPS)", f(loc.altitude.toFloat(), 0) + " m"))
        }

        // Kroki
        val steps = vals(Sensor.TYPE_STEP_COUNTER)
        if (has(Sensor.TYPE_STEP_COUNTER)) {
            out.add(
                DashItem(
                    "Kroki",
                    if (steps == null) "czekam…" else f(steps[0], 0),
                    "od restartu zegarka"
                )
            )
        }

        // Wilgotność
        val hum = vals(Sensor.TYPE_RELATIVE_HUMIDITY)
        if (has(Sensor.TYPE_RELATIVE_HUMIDITY)) {
            out.add(DashItem("Wilgotność", if (hum == null) "czekam…" else f(hum[0], 0) + " %"))
        }

        // Pole magnetyczne
        val mag = vals(Sensor.TYPE_MAGNETIC_FIELD)
        if (mag != null) {
            val total = sqrt(mag[0] * mag[0] + mag[1] * mag[1] + mag[2] * mag[2])
            out.add(DashItem("Pole magnetyczne", f(total, 0) + " µT"))
        }

        return out
    }

    private fun buildRows(): List<SensorRow> = listed.map { s ->
        val v = latest[key(s)]
        SensorRow(
            s.name,
            "typ " + s.type + " · " + s.vendor.orEmpty(),
            if (v == null) "—" else v.take(4).joinToString("   ") { fv -> fmtVal(fv) }
        )
    }
}

@Suppress("UNUSED_PARAMETER")
@Composable
fun AllSensorsScreen(
    tick: Int,
    dash: List<DashItem>,
    rows: List<SensorRow>,
    scale: Scale,
    onCycleScale: () -> Unit,
) {
    val listState = rememberScalingLazyListState()

    Scaffold(
        timeText = { TimeText() },
        vignette = { Vignette(vignettePosition = VignettePosition.TopAndBottom) },
    ) {
        ScalingLazyColumn(
            state = listState,
            modifier = Modifier.fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            dash.forEach { d -> item { DashCard(d) } }

            item {
                Chip(
                    onClick = onCycleScale,
                    label = { Text("Skala skóry: " + scale.label) },
                    colors = ChipDefaults.secondaryChipColors(),
                    modifier = Modifier.fillMaxWidth(0.9f),
                )
            }

            item {
                Text(
                    "Wszystkie czujniki (" + rows.size + ")",
                    color = MaterialTheme.colors.primary,
                    fontSize = 13.sp,
                    textAlign = TextAlign.Center,
                )
            }

            rows.forEach { r -> item { RowCard(r) } }
        }
    }
}

@Composable
fun DashCard(d: DashItem) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier.padding(horizontal = 12.dp),
    ) {
        Text(d.label, color = MaterialTheme.colors.primary, fontSize = 12.sp)
        Text(d.value, fontSize = 24.sp, textAlign = TextAlign.Center)
        if (d.sub.isNotEmpty()) {
            Text(
                d.sub,
                fontSize = 10.sp,
                color = MaterialTheme.colors.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
        }
    }
}

@Composable
fun RowCard(r: SensorRow) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier.padding(horizontal = 18.dp),
    ) {
        Text(r.title, fontSize = 10.sp, textAlign = TextAlign.Center)
        Text(
            r.info,
            fontSize = 9.sp,
            color = MaterialTheme.colors.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
        Text(r.values, fontSize = 12.sp, color = MaterialTheme.colors.primary)
    }
}
