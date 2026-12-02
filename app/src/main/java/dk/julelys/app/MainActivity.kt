package dk.julelys.app

import android.Manifest
import android.app.Application
import android.app.TimePickerDialog
import android.bluetooth.BluetoothAdapter
import android.content.Context
import android.content.Intent
import android.location.LocationManager
import android.provider.Settings
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.core.location.LocationManagerCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sin

private val Pine = Color(0xFF0B1A14)
private val CardBg = Color(0xFF12261D)
private val Line = Color(0xFF21402F)
private val Ink = Color(0xFFF3EFE4)
private val Dim = Color(0xFF9FB3A7)
private val Warm = Color(0xFFFFC56B)
private val Wire = Color(0xFF2D4A3B)
private val OnWarm = Color(0xFF2A1A00)
private val Err = Color(0xFFFFB4B4)

private val MODES = listOf(
    "Stay on" to 0x40,
    "Fast twinkling" to 0x20,
    "Fade away" to 0x10,
    "Twinkling in phase" to 0x08,
    "Fade away in phase" to 0x04,
    "Phasing" to 0x02,
    "Wave" to 0x01,
)

class LightsViewModel(app: Application) : AndroidViewModel(app) {
    val lights = Lights(app, viewModelScope)
    val fx = LiveEffects(lights, viewModelScope)
    override fun onCleared() {
        fx.stop()
        lights.disconnect()
    }
}

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            MaterialTheme(
                colorScheme = darkColorScheme(
                    primary = Warm,
                    onPrimary = OnWarm,
                    background = Pine,
                    onBackground = Ink,
                    surface = CardBg,
                    onSurface = Ink,
                    surfaceVariant = Color(0xFF1B3528),
                    onSurfaceVariant = Dim,
                    secondaryContainer = Color(0xFF3A2A0D),
                    onSecondaryContainer = Warm,
                    outline = Line,
                )
            ) {
                Surface(Modifier.fillMaxSize(), color = Pine) { App() }
            }
        }
    }
}

@Composable
fun App(vm: LightsViewModel = viewModel()) {
    val ctx = LocalContext.current
    val lights = vm.lights
    val perms = remember {
        if (Build.VERSION.SDK_INT >= 31) {
            arrayOf(
                Manifest.permission.BLUETOOTH_SCAN,
                Manifest.permission.BLUETOOTH_CONNECT,
                Manifest.permission.ACCESS_FINE_LOCATION,
                Manifest.permission.ACCESS_COARSE_LOCATION,
            )
        } else {
            arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
        }
    }
    // Location is asked for but not required on Android 12+; Bluetooth itself is.
    val required = remember {
        if (Build.VERSION.SDK_INT >= 31) {
            arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        } else {
            arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }
    }
    fun hasPerms() = required.all { ContextCompat.checkSelfPermission(ctx, it) == PackageManager.PERMISSION_GRANTED }

    var granted by remember { mutableStateOf(hasPerms()) }
    var btOn by remember { mutableStateOf(lights.bluetoothOn) }
    var scanAfterPerms by remember { mutableStateOf(false) }
    val permLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        granted = hasPerms()
        btOn = lights.bluetoothOn
        if (scanAfterPerms && granted) lights.startScan()
        scanAfterPerms = false
    }
    val findLights = {
        val missing = perms.any { ContextCompat.checkSelfPermission(ctx, it) != PackageManager.PERMISSION_GRANTED }
        if (missing) {
            scanAfterPerms = true
            permLauncher.launch(perms)
        } else {
            lights.startScan()
        }
    }
    val btLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        btOn = lights.bluetoothOn
    }

    val s by lights.state.collectAsState()
    val found by lights.found.collectAsState()
    val scanning by lights.scanning.collectAsState()

    LaunchedEffect(granted, btOn) {
        if (granted && btOn) lights.autoConnect()
    }

    Column(
        Modifier
            .fillMaxSize()
            .safeDrawingPadding()
            .verticalScroll(rememberScrollState())
    ) {
        LightString(
            on = s.conn == Conn.Connected && s.on,
            brightness = s.brightness,
            mode = s.mode,
            modifier = Modifier.fillMaxWidth().height(150.dp),
        )
        Column(
            Modifier.padding(horizontal = 16.dp).padding(bottom = 32.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Column {
                Text("Christmas lights", fontSize = 28.sp, fontWeight = FontWeight.Bold, color = Ink)
                val status = when (s.conn) {
                    Conn.Connected -> "Connected to ${s.name ?: "lights"}"
                    Conn.Connecting -> "Connecting to ${s.name ?: "lights"}…"
                    Conn.Disconnected -> "Not connected"
                }
                Text(status, color = Dim, fontSize = 14.sp)
            }

            s.message?.let { m ->
                Panel {
                    Text(m, color = Err, fontSize = 14.sp)
                    TextButton(onClick = { lights.clearMessage() }) { Text("OK") }
                }
            }

            when {
                !granted -> Panel {
                    Text("The app needs Bluetooth permission to find your lights.", color = Ink)
                    Button(onClick = { permLauncher.launch(perms) }) { Text("Allow Bluetooth") }
                }
                !btOn -> Panel {
                    Text("Bluetooth is turned off.", color = Ink)
                    Button(onClick = {
                        btLauncher.launch(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE))
                    }) { Text("Turn on Bluetooth") }
                }
                s.conn != Conn.Connected -> ConnectPanel(s, found, scanning, lights, findLights)
                else -> Controls(s, lights, vm.fx)
            }
        }
    }
}

@Composable
fun Panel(content: @Composable ColumnScope.() -> Unit) {
    val shape = RoundedCornerShape(18.dp)
    Column(
        Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(CardBg)
            .border(1.dp, Line, shape)
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
        content = content,
    )
}

@Composable
fun ConnectPanel(s: LightState, found: List<Found>, scanning: Boolean, lights: Lights, onFind: () -> Unit) {
    val ctx = LocalContext.current
    var showAll by remember { mutableStateOf(false) }
    val lm = ctx.getSystemService(Context.LOCATION_SERVICE) as LocationManager
    val locationOn = LocationManagerCompat.isLocationEnabled(lm)
    val likely = found.filter { it.likely }
    val others = found.filterNot { it.likely }

    Panel {
        Text(
            "Close the Lights App first. If it's connected to the lights, they stay hidden from other apps.",
            color = Dim, fontSize = 13.sp,
        )
        if (!locationOn) {
            Text(
                "Your phone's Location is off. Many phones only find Bluetooth lights with Location on.",
                color = Err, fontSize = 13.sp,
            )
            OutlinedButton(onClick = {
                ctx.startActivity(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS))
            }) { Text("Turn on Location") }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = onFind, enabled = !scanning) {
                Text(if (scanning) "Searching…" else "Find lights")
            }
            val address = s.address
            if (address != null && s.conn == Conn.Disconnected) {
                OutlinedButton(onClick = { lights.connect(address, s.name) }) { Text("Reconnect") }
            }
        }
        if (s.conn == Conn.Connecting || scanning) {
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        }
        likely.forEach { f -> DeviceRow(f, highlight = true) { lights.connect(f.address, f.name) } }

        if (found.isNotEmpty()) {
            Text(
                if (likely.isEmpty()) "No lights recognised yet, but ${found.size} Bluetooth devices are nearby."
                else "${found.size} Bluetooth devices nearby.",
                color = Dim, fontSize = 13.sp,
            )
        }
        if (others.isNotEmpty()) {
            TextButton(onClick = { showAll = !showAll }, contentPadding = PaddingValues(0.dp)) {
                Text(if (showAll) "Hide other devices" else "Show all nearby devices (${others.size})")
            }
            if (showAll) {
                Text(
                    "Your lights may show without a name. Try the one with the strongest signal while standing next to the lights.",
                    color = Dim, fontSize = 13.sp,
                )
                others.forEach { f -> DeviceRow(f, highlight = false) { lights.connect(f.address, f.name) } }
            }
        }
        if (!scanning && likely.isEmpty() && s.conn == Conn.Disconnected) {
            Text(
                "Not showing up? Force-stop the Lights App (Settings, Apps, Lights App, Force stop), " +
                    "unplug the lights for 10 seconds, then plug them in and tap Find lights while standing close.",
                color = Dim, fontSize = 13.sp,
            )
        }
    }
}

@Composable
fun DeviceRow(f: Found, highlight: Boolean, onClick: () -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(if (highlight) Color(0xFF3A2A0D) else Color(0xFF1B3528))
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(f.name, Modifier.weight(1f), fontWeight = FontWeight.SemiBold, color = if (highlight) Warm else Ink)
        Text(signal(f.rssi), color = Dim, fontSize = 13.sp)
    }
}

private fun signal(rssi: Int) = when {
    rssi > -65 -> "Strong signal"
    rssi > -85 -> "Good signal"
    else -> "Weak signal"
}

@Composable
fun Controls(s: LightState, lights: Lights, fx: LiveEffects) {
    // Power
    Panel {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Power", fontWeight = FontWeight.Bold, fontSize = 17.sp, color = Ink)
                Text(
                    when {
                        !s.on -> "Off"
                        s.timersOn -> "On, following the timer"
                        else -> "On"
                    },
                    color = Dim, fontSize = 14.sp,
                )
            }
            Box(
                Modifier
                    .size(96.dp)
                    .clip(CircleShape)
                    .background(if (s.on) Warm else Color(0xFF1B3528))
                    .border(2.dp, if (s.on) Warm else Line, CircleShape)
                    .clickable {
                        if (s.on) fx.stop()
                        lights.setPower(!s.on)
                    },
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    if (s.on) "ON" else "OFF",
                    fontWeight = FontWeight.Bold, fontSize = 18.sp,
                    color = if (s.on) OnWarm else Ink,
                )
            }
        }
    }

    // Brightness
    Panel {
        var v by remember(s.brightness) { mutableFloatStateOf(s.brightness.toFloat()) }
        Row {
            Text("Brightness", Modifier.weight(1f), fontWeight = FontWeight.Bold, fontSize = 17.sp, color = Ink)
            Text("${((v - 10f) / 89f * 100f).roundToInt()}%", color = Dim)
        }
        Slider(
            value = v,
            onValueChange = { v = it },
            valueRange = Proto.MIN_BRIGHTNESS.toFloat()..Proto.MAX_BRIGHTNESS.toFloat(),
            onValueChangeFinished = {
                fx.stop()
                lights.setBrightness(v.roundToInt())
            },
        )
    }

    // Effects
    Panel {
        Text("Effect", fontWeight = FontWeight.Bold, fontSize = 17.sp, color = Ink)
        MODES.chunked(2).forEach { row ->
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                row.forEach { (name, bit) ->
                    val selected = s.mode != Proto.ALL && (s.mode and bit) != 0
                    FilterChip(
                        selected = selected,
                        onClick = {
                            fx.stop()
                            val next = if (s.mode == Proto.ALL) bit else (s.mode xor bit)
                            lights.setMode(if (next == 0) Proto.ALL else next)
                        },
                        label = { Text(name) },
                        modifier = Modifier.weight(1f),
                    )
                }
                if (row.size == 1) Spacer(Modifier.weight(1f))
            }
        }
        FilterChip(
            selected = s.mode == Proto.ALL,
            onClick = {
                fx.stop()
                lights.setMode(Proto.ALL)
            },
            label = { Text("All effects, rotating") },
            modifier = Modifier.fillMaxWidth(),
        )
        Text("Tap several to have the lights cycle between them.", color = Dim, fontSize = 13.sp)
    }

    LivePanel(fx, lights)

    // Timers
    Panel {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Daily timer", Modifier.weight(1f), fontWeight = FontWeight.Bold, fontSize = 17.sp, color = Ink)
            Switch(checked = s.timersOn, onCheckedChange = { lights.setTimersOn(it) })
        }
        Text(
            "When on, the lights only shine inside these times. Your phone's clock is sent to the lights every time it connects.",
            color = Dim, fontSize = 13.sp,
        )
        var edit by remember(s.timers) { mutableStateOf(s.timers) }
        edit.forEachIndexed { i, t ->
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("${i + 1}", color = Dim, modifier = Modifier.width(14.dp))
                TimeButton(t.sh, t.sm) { h, m -> edit = edit.toMutableList().also { it[i] = it[i].copy(sh = h, sm = m) } }
                Text("to", color = Dim)
                TimeButton(t.eh, t.em) { h, m -> edit = edit.toMutableList().also { it[i] = it[i].copy(eh = h, em = m) } }
                if (t.isSet) {
                    TextButton(
                        onClick = { edit = edit.toMutableList().also { it[i] = Timer() } },
                        contentPadding = PaddingValues(horizontal = 6.dp),
                    ) { Text("Clear") }
                }
            }
        }
        Button(onClick = { lights.setTimers(edit) }, enabled = edit != s.timers) { Text("Save timers") }
    }

    // Other
    var confirm by remember { mutableStateOf(false) }
    Panel {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = { lights.refresh() }, modifier = Modifier.weight(1f)) { Text("Re-read") }
            OutlinedButton(onClick = { confirm = true }, modifier = Modifier.weight(1f)) { Text("Defaults") }
        }
        TextButton(onClick = {
            fx.stop()
            lights.disconnect()
        }) { Text("Disconnect") }
    }
    if (confirm) {
        AlertDialog(
            onDismissRequest = { confirm = false },
            title = { Text("Restore defaults?") },
            text = { Text("Full brightness, all effects rotating, and one timer from 18:00 to 23:59.") },
            confirmButton = {
                TextButton(onClick = {
                    confirm = false
                    lights.restoreDefaults()
                }) { Text("Restore") }
            },
            dismissButton = { TextButton(onClick = { confirm = false }) { Text("Cancel") } },
        )
    }
}

@Composable
fun LivePanel(fx: LiveEffects, lights: Lights) {
    val ctx = LocalContext.current
    val active by fx.active.collectAsState()
    val meter by fx.meter.collectAsState()
    val view = LocalView.current
    DisposableEffect(active) {
        view.keepScreenOn = active != null
        onDispose { view.keepScreenOn = false }
    }
    val micLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        if (ok) fx.start(Fx.Music) else lights.notify("Music sync needs access to the microphone.")
    }

    Panel {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Live effects", Modifier.weight(1f), fontWeight = FontWeight.Bold, fontSize = 17.sp, color = Ink)
            if (active != null) TextButton(onClick = { fx.stop() }) { Text("Stop") }
        }
        Text(
            "Extra effects the Lights App doesn't have. Your phone drives them, so they run while this app is open, and the screen stays on.",
            color = Dim, fontSize = 13.sp,
        )
        Fx.entries.chunked(2).forEach { row ->
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                row.forEach { e ->
                    FilterChip(
                        selected = active == e,
                        onClick = {
                            when {
                                active == e -> fx.stop()
                                e != Fx.Music -> fx.start(e)
                                ContextCompat.checkSelfPermission(ctx, Manifest.permission.RECORD_AUDIO) ==
                                    PackageManager.PERMISSION_GRANTED -> fx.start(Fx.Music)
                                else -> micLauncher.launch(Manifest.permission.RECORD_AUDIO)
                            }
                        },
                        label = { Text(e.label) },
                        modifier = Modifier.weight(1f),
                    )
                }
                if (row.size == 1) Spacer(Modifier.weight(1f))
            }
        }
        val current = active
        if (current != null) {
            Box(
                Modifier
                    .fillMaxWidth()
                    .height(10.dp)
                    .clip(RoundedCornerShape(5.dp))
                    .background(Color(0xFF1B3528))
            ) {
                Box(
                    Modifier
                        .fillMaxWidth(meter.coerceIn(0.02f, 1f))
                        .fillMaxHeight()
                        .background(Warm)
                )
            }
            if (current == Fx.Music) {
                var v by remember { mutableFloatStateOf(fx.sensitivity) }
                Text("Sensitivity", color = Ink, fontSize = 14.sp)
                Slider(value = v, onValueChange = { v = it; fx.sensitivity = it }, valueRange = 0.4f..2.5f)
                Text("Put the phone near the speaker. Turn sensitivity up for quiet music.", color = Dim, fontSize = 13.sp)
            } else {
                var v by remember { mutableFloatStateOf(fx.speed) }
                Text("Speed", color = Ink, fontSize = 14.sp)
                Slider(value = v, onValueChange = { v = it; fx.speed = it }, valueRange = 0.3f..3f)
            }
        }
    }
}

@Composable
fun TimeButton(hour: Int, minute: Int, onPick: (Int, Int) -> Unit) {
    val ctx = LocalContext.current
    OutlinedButton(
        onClick = { TimePickerDialog(ctx, { _, h, m -> onPick(h, m) }, hour, minute, true).show() },
        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
    ) {
        Text(String.format("%02d:%02d", hour, minute))
    }
}

/** The light string at the top: previews the chosen effect and brightness. */
@Composable
fun LightString(on: Boolean, brightness: Int, mode: Int, modifier: Modifier) {
    val transition = rememberInfiniteTransition(label = "lights")
    val t by transition.animateFloat(
        initialValue = 0f,
        targetValue = 1000f,
        animationSpec = infiniteRepeatable(tween(durationMillis = 1_000_000, easing = LinearEasing)),
        label = "time",
    )
    val modes = MODES.map { it.second }.filter { (mode and it) != 0 }.ifEmpty { listOf(0x40) }
    Canvas(modifier) {
        val n = 18
        val w = size.width
        val top = 36.dp.toPx()
        val sag = 70.dp.toPx()
        val pi = PI.toFloat()
        val current = modes[(t / 4f).toInt() % modes.size]
        val br = 0.25f + 0.75f * (brightness / 99f)

        val path = Path()
        for (k in 0..40) {
            val f = k / 40f
            val x = w * f
            val y = top + sin(pi * f) * sag
            if (k == 0) path.moveTo(x, y) else path.lineTo(x, y)
        }
        drawPath(path, Wire, style = Stroke(width = 2.dp.toPx()))

        for (i in 0 until n) {
            val f = (i + 0.5f) / n
            val x = w * f
            val y = top + sin(pi * f) * sag
            val lv = if (!on) 0.06f else level(current, i, t) * br
            val c = Offset(x, y + 13.dp.toPx())
            val r = 18.dp.toPx()
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(Warm.copy(alpha = (lv * 0.9f).coerceIn(0f, 1f)), Color.Transparent),
                    center = c,
                    radius = r,
                ),
                radius = r,
                center = c,
            )
            drawRect(Wire, topLeft = Offset(x - 3.5f * density, y - 2f * density), size = Size(7f * density, 7f * density))
            drawOval(
                Color(0xFFFFD894).copy(alpha = max(0.12f, lv).coerceAtMost(1f)),
                topLeft = Offset(x - 5f * density, y + 5f * density),
                size = Size(10f * density, 16f * density),
            )
        }
    }
}

private fun level(mode: Int, i: Int, t: Float): Float {
    val odd = i % 2
    val pi = PI.toFloat()
    return when (mode) {
        0x20 -> if (((t * 4f).toInt() + odd) % 2 == 1) 1f else 0.08f
        0x10 -> 0.15f + 0.85f * abs(sin(t * 1.2f + odd * pi / 2f))
        0x08 -> if ((t * 1.5f).toInt() % 2 == 1) 1f else 0.08f
        0x04 -> 0.15f + 0.85f * abs(sin(t * 1.2f))
        0x02 -> if (odd == 1) 0.5f + 0.5f * sin(t * 2f) else 0.5f - 0.5f * sin(t * 2f)
        0x01 -> 0.2f + 0.8f * max(0f, sin(t * 3f - i * 0.5f))
        else -> 1f
    }
}
