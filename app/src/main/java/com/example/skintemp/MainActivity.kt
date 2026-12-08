package com.example.skintemp

import android.Manifest
import android.content.SharedPreferences
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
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

data class SensorInfo(val name: String, val type: Int, val vendor: String, val wakeup: Boolean)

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

fun fmt1(v: Float): String = String.format(Locale.getDefault(), "%.1f", v)

fun fmtRaw(values: FloatArray): String =
    values.take(3).joinToString(" | ") { v ->
        if (v == v.toLong().toFloat()) v.toLong().toString()
        else String.format(Locale.getDefault(), "%.2f", v)
    }

class MainActivity : ComponentActivity(), SensorEventListener {

    private lateinit var sm: SensorManager
    private lateinit var prefs: SharedPreferences

    private var skin: Sensor? = null
    private var ambient: Sensor? = null
    private var allSensors: List<Sensor> = emptyList()

    private val skinVals = mutableStateOf<FloatArray?>(null)
    private val ambientVals = mutableStateOf<FloatArray?>(null)
    private val permGranted = mutableStateOf(false)
    private val scale = mutableStateOf(Scale.AUTO)

    private val permLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            permGranted.value = granted
            registerSensors()
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        sm = getSystemService(SENSOR_SERVICE) as SensorManager
        prefs = getSharedPreferences("skintemp", MODE_PRIVATE)
        scale.value = Scale.values().getOrElse(prefs.getInt("scale", 0)) { Scale.AUTO }

        allSensors = sm.getSensorList(Sensor.TYPE_ALL)

        val skinCandidates = allSensors.filter {
            it.type == MOBVOI_TEMP_TYPE ||
                it.stringType.orEmpty().contains("mobvoi_temperature", ignoreCase = true) ||
                it.name.contains("Mobvoi Temperature", ignoreCase = true)
        }
        skin = skinCandidates.firstOrNull { !it.isWakeUpSensor } ?: skinCandidates.firstOrNull()

        val ambCandidates = allSensors.filter { it.type == Sensor.TYPE_AMBIENT_TEMPERATURE }
        ambient = ambCandidates.firstOrNull { !it.isWakeUpSensor }
            ?: ambCandidates.firstOrNull()
            ?: sm.getDefaultSensor(Sensor.TYPE_AMBIENT_TEMPERATURE)

        val infos = allSensors.map {
            SensorInfo(it.name, it.type, it.vendor.orEmpty(), it.isWakeUpSensor)
        }

        permGranted.value = checkSelfPermission(Manifest.permission.BODY_SENSORS) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED
        if (!permGranted.value) permLauncher.launch(Manifest.permission.BODY_SENSORS)

        setContent {
            MaterialTheme {
                TempScreen(
                    skinFound = skin != null,
                    ambientFound = ambient != null,
                    skinRaw = skinVals.value,
                    ambientRaw = ambientVals.value,
                    scale = scale.value,
                    permGranted = permGranted.value,
                    sensors = infos,
                    onCycleScale = {
                        scale.value = scale.value.next()
                        prefs.edit().putInt("scale", scale.value.ordinal).apply()
                    }
                )
            }
        }
    }

    override fun onResume() {
        super.onResume()
        registerSensors()
    }

    override fun onPause() {
        super.onPause()
        sm.unregisterListener(this)
    }

    private fun registerSensors() {
        sm.unregisterListener(this)
        skin?.let { sm.registerListener(this, it, SensorManager.SENSOR_DELAY_NORMAL) }
        ambient?.let { sm.registerListener(this, it, SensorManager.SENSOR_DELAY_NORMAL) }
    }

        override fun onSensorChanged(event: SensorEvent) {
        val s = event.sensor
        when {
            same(s, skin) -> skinVals.value = event.values.clone()
            same(s, ambient) -> ambientVals.value = event.values.clone()
        }
    }

    private fun same(a: Sensor, b: Sensor?): Boolean =
        b != null && a.type == b.type && a.name == b.name &&
            a.isWakeUpSensor == b.isWakeUpSensor

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
}

@Composable
fun TempScreen(
    skinFound: Boolean,
    ambientFound: Boolean,
    skinRaw: FloatArray?,
    ambientRaw: FloatArray?,
    scale: Scale,
    permGranted: Boolean,
    sensors: List<SensorInfo>,
    onCycleScale: () -> Unit,
) {
    var showList by remember { mutableStateOf(false) }
    val listState = rememberScalingLazyListState()

    Scaffold(
        timeText = { TimeText() },
        vignette = { Vignette(vignettePosition = VignettePosition.TopAndBottom) },
    ) {
        ScalingLazyColumn(
            state = listState,
            modifier = Modifier.fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            item { Text("Skóra", color = MaterialTheme.colors.primary, fontSize = 14.sp) }
            item {
                when {
                    !skinFound -> Text(
                        "Nie znaleziono czujnika mobvoi_temperature",
                        textAlign = TextAlign.Center, fontSize = 12.sp,
                        modifier = Modifier.padding(horizontal = 16.dp)
                    )
                    skinRaw == null -> Text(
                        "Czekam na odczyt…\nNoś zegarek na nadgarstku",
                        textAlign = TextAlign.Center, fontSize = 12.sp,
                        modifier = Modifier.padding(horizontal = 16.dp)
                    )
                    else -> Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(fmt1(toCelsius(skinRaw[0], scale)) + " °C", fontSize = 30.sp)
                        Text(
                            "surowa: " + fmtRaw(skinRaw),
                            fontSize = 11.sp,
                            color = MaterialTheme.colors.onSurfaceVariant
                        )
                    }
                }
            }

            item { Text("Otoczenie", color = MaterialTheme.colors.primary, fontSize = 14.sp) }
            item {
                when {
                    !ambientFound -> Text("Brak czujnika", fontSize = 12.sp)
                    ambientRaw == null -> Text("Czekam na odczyt…", fontSize = 12.sp)
                    else -> Text(fmt1(ambientRaw[0]) + " °C", fontSize = 30.sp)
                }
            }

            if (!permGranted) {
                item {
                    Text(
                        "Brak zgody BODY_SENSORS – nadaj ją w Ustawieniach → Aplikacje",
                        textAlign = TextAlign.Center, fontSize = 11.sp,
                        color = MaterialTheme.colors.error,
                        modifier = Modifier.padding(horizontal = 16.dp)
                    )
                }
            }

            item {
                Chip(
                    onClick = onCycleScale,
                    label = { Text("Skala skóry: " + scale.label) },
                    colors = ChipDefaults.secondaryChipColors(),
                    modifier = Modifier.fillMaxWidth(0.9f),
                )
            }
            item {
                Chip(
                    onClick = { showList = !showList },
                    label = { Text(if (showList) "Ukryj czujniki" else "Lista czujników") },
                    colors = ChipDefaults.secondaryChipColors(),
                    modifier = Modifier.fillMaxWidth(0.9f),
                )
            }

            if (showList) {
                sensors.forEach { s ->
                    item {
                        Text(
                            s.name + (if (s.wakeup) " [wakeup]" else "") +
                                "\ntyp " + s.type + " · " + s.vendor,
                            fontSize = 10.sp,
                            textAlign = TextAlign.Center,
                            modifier = Modifier.padding(horizontal = 18.dp)
                        )
                    }
                }
            }
        }
    }
}
