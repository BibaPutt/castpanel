package app.castpanel.ui.screens

import android.Manifest
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material3.*
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import app.castpanel.ui.CastPanelState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private val LedBg = Color(0xFF0B0B0D)
private val LedCard = Color(0xFF161618)
private val LedOrange = Color(0xFFF7931A)
private val LedText = Color(0xFFF5F5F7)

@Composable
@OptIn(ExperimentalMaterial3Api::class)
fun LedPanelScreen(state: CastPanelState, onBack: () -> Unit = {}) {
    val context = LocalContext.current
    val ledStatus by state.ledStatus.collectAsState()
    val ledError by state.ledError.collectAsState()
    var listening by remember { mutableStateOf(false) }
    var micError by remember { mutableStateOf<String?>(null) }
    var level by remember { mutableStateOf(0f) }
    var permissionGranted by remember {
        mutableStateOf(ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED)
    }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        permissionGranted = granted
        if (!granted) micError = "Microphone permission denied. Use Manual or Ambient Flow."
    }

    val scope = rememberCoroutineScope()
    var recordingJob by remember { mutableStateOf<kotlinx.coroutines.Job?>(null) }

    fun stopMic() {
        recordingJob?.cancel()
        recordingJob = null
        listening = false
    }

    LaunchedEffect(Unit) {
        state.refreshLed()
        while (true) { state.refreshLed(); delay(3000) }
    }

    // Stop mic on leave
    DisposableEffect(Unit) { onDispose { stopMic() } }

    Column(
        modifier = Modifier.fillMaxSize().background(LedBg).verticalScroll(rememberScrollState()).padding(20.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = { stopMic(); onBack() }) {
                Icon(Icons.Filled.ArrowBack, contentDescription = "Back", tint = LedText)
            }
            Text("LED PANEL", style = MaterialTheme.typography.headlineSmall.copy(fontWeight = FontWeight.Black, fontFamily = FontFamily.Monospace), color = LedOrange)
            Spacer(Modifier.weight(1f))
            Text(
                text = if (ledStatus?.driverOK == true) "Pi connected" else "Pi offline",
                color = if (ledStatus?.driverOK == true) Color(0xFF4CAF50) else Color(0xFFE53935),
                style = MaterialTheme.typography.bodySmall,
            )
        }
        Spacer(Modifier.height(12.dp))

        // Preview card
        Box(
            modifier = Modifier.fillMaxWidth().height(140.dp).clip(RoundedCornerShape(20.dp)).background(LedCard).border(1.dp, LedOrange.copy(alpha = 0.3f), RoundedCornerShape(20.dp)),
            contentAlignment = Alignment.Center,
        ) {
            val st = ledStatus
            val chans = st?.channels ?: listOf("red", "green", "blue")
            val enabled = st?.enabled == true
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                listOf("red" to Color(0xFFFF3B30), "green" to Color(0xFF34C759), "blue" to Color(0xFF007AFF)).forEach { (name, color) ->
                    val active = enabled && chans.contains(name)
                    Box(Modifier.size(40.dp).clip(RoundedCornerShape(20.dp)).background(if (active) color else color.copy(alpha = 0.15f)))
                }
            }
            Text(
                text = if (enabled) "${st?.mode} · ${st?.brightness}%" else "OFF",
                color = LedText,
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.align(Alignment.BottomCenter).padding(8.dp),
            )
        }

        Spacer(Modifier.height(16.dp))

        // Power switch
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text("Power", color = LedText, modifier = Modifier.weight(1f))
            Switch(
                checked = ledStatus?.enabled == true,
                onCheckedChange = { on ->
                    if (!on) stopMic()
                    state.setLedEnabled(on)
                },
                colors = SwitchDefaults.colors(checkedThumbColor = LedOrange, checkedTrackColor = LedOrange.copy(alpha = 0.4f)),
            )
        }

        Spacer(Modifier.height(12.dp))

        // Channels dropdown
        var expanded by remember { mutableStateOf(false) }
        val channelOptions = listOf(
            "Red only" to listOf("red"),
            "Green only" to listOf("green"),
            "Blue only" to listOf("blue"),
            "Red + Green (Yellow)" to listOf("red", "green"),
            "Red + Blue (Magenta)" to listOf("red", "blue"),
            "Green + Blue (Cyan)" to listOf("green", "blue"),
            "All three (White)" to listOf("red", "green", "blue"),
        )
        val channels = ledStatus?.channels ?: emptyList<String>()
        val currentLabel = channelOptions.firstOrNull { it.second == channels }?.first
            ?: if (channels.isEmpty()) "None" else channels.joinToString(" + ") {
                it.replaceFirstChar(Char::uppercase)
            }
        ExposedDropdownMenuBox(expanded = expanded, onExpandedChange = { expanded = it }) {
            OutlinedTextField(
                value = currentLabel,
                onValueChange = {},
                readOnly = true,
                label = { Text("LED channels") },
                trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = expanded) },
                modifier = Modifier.menuAnchor().fillMaxWidth(),
                colors = OutlinedTextFieldDefaults.colors(focusedBorderColor = LedOrange, unfocusedBorderColor = LedCard),
            )
            ExposedDropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                channelOptions.forEach { (label, chans) ->
                    DropdownMenuItem(text = { Text(label) }, onClick = {
                        expanded = false
                        state.setLedChannels(chans)
                    })
                }
            }
        }

        Spacer(Modifier.height(12.dp))

        // Color wheel
        Text("Color wheel", color = LedText, style = MaterialTheme.typography.labelLarge)
        Spacer(Modifier.height(6.dp))
        ColorWheel { r, g, b ->
            state.setLedChannels(listOf("red", "green", "blue"))
            state.setLedColor(r, g, b)
        }
        Spacer(Modifier.height(12.dp))

        // Mode selector
        Text("Mode", color = LedText, style = MaterialTheme.typography.labelLarge)
        Spacer(Modifier.height(6.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf("manual", "ambient", "sound").forEach { m ->
                val selected = ledStatus?.mode == m
                Button(
                    onClick = {
                        if (m != "sound") stopMic()
                        state.setLedMode(m)
                    },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = if (selected) LedOrange else LedCard,
                        contentColor = if (selected) Color.Black else LedText,
                    ),
                ) { Text(m.replaceFirstChar { it.uppercase() }) }
            }
        }

        Spacer(Modifier.height(16.dp))

        // GPIO pins
        Text("GPIO pins (BCM)", color = LedText, style = MaterialTheme.typography.labelLarge)
        Spacer(Modifier.height(6.dp))
        var pinR by remember { mutableStateOf((ledStatus?.pins?.get("red") ?: 17).toString()) }
        var pinG by remember { mutableStateOf((ledStatus?.pins?.get("green") ?: 27).toString()) }
        var pinB by remember { mutableStateOf((ledStatus?.pins?.get("blue") ?: 22).toString()) }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(value = pinR, onValueChange = { pinR = it }, label = { Text("Red") }, modifier = Modifier.weight(1f))
            OutlinedTextField(value = pinG, onValueChange = { pinG = it }, label = { Text("Green") }, modifier = Modifier.weight(1f))
            OutlinedTextField(value = pinB, onValueChange = { pinB = it }, label = { Text("Blue") }, modifier = Modifier.weight(1f))
        }
        Spacer(Modifier.height(6.dp))
        Button(onClick = {
            state.setLedPins(mapOf("red" to (pinR.toIntOrNull() ?: 17), "green" to (pinG.toIntOrNull() ?: 27), "blue" to (pinB.toIntOrNull() ?: 22)))
        }, colors = ButtonDefaults.buttonColors(containerColor = LedOrange, contentColor = Color.Black)) {
            Text("Save pins")
        }
        Spacer(Modifier.height(12.dp))

        // status / error
        Spacer(Modifier.height(16.dp))
        if (ledStatus?.lastError != null) {
            Text("Error: ${ledStatus?.lastError}", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
        }
        if (ledError != null) {
            Text(ledError!!, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
        }
        if (ledStatus?.driverOK == false) {
            Text("Driver not OK. Outputs forced off.", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
        }
    }
}


@Composable
private fun ColorWheel(onColor: (Int, Int, Int) -> Unit) {
    val size = 220.dp
    var marker by remember { mutableStateOf(Offset(size.value/2, size.value/2)) }
    Box(Modifier.size(size).clip(RoundedCornerShape(110.dp)).pointerInput(Unit) {
        detectTapGestures { offset ->
            marker = offset
            val cx = size.toPx()/2; val cy = size.toPx()/2
            val dx = offset.x - cx; val dy = offset.y - cy
            val r = kotlin.math.sqrt(dx*dx+dy*dy).coerceAtMost(cx)
            val angle = kotlin.math.atan2(dy, dx)
            val hue = ((Math.toDegrees(angle.toDouble()) + 360) % 360).toFloat()
            val sat = (r / cx).coerceIn(0f, 1f)
            val (rr, gg, bb) = hsvToRgb(hue, sat, 1f)
            onColor((rr*255).toInt(), (gg*255).toInt(), (bb*255).toInt())
        }
    }) {
        Canvas(Modifier.fillMaxSize()) {
            val cx = size.toPx()/2; val cy = size.toPx()/2
            val r = cx
            // draw hue ring
            for (deg in 0 until 360) {
                val a = Math.toRadians(deg.toDouble())
                val x = cx + (r*0.85f)*kotlin.math.cos(a).toFloat()
                val y = cy + (r*0.85f)*kotlin.math.sin(a).toFloat()
                drawCircle(color = Color.hsv(deg.toFloat(), 1f, 1f), radius = 6f, center = Offset(x,y))
            }
            drawCircle(color = Color.White.copy(alpha=0.15f), radius = r*0.4f, center = Offset(cx,cy))
        }
    }
}

private fun hsvToRgb(h: Float, s: Float, v: Float): Triple<Float, Float, Float> {
    val c = v * s
    val x = c * (1 - kotlin.math.abs((h / 60f) % 2 - 1))
    val m = v - c
    val (r1, g1, b1) = when {
        h < 60 -> Triple(c, x, 0f)
        h < 120 -> Triple(x, c, 0f)
        h < 180 -> Triple(0f, c, x)
        h < 240 -> Triple(0f, x, c)
        h < 300 -> Triple(x, 0f, c)
        else -> Triple(c, 0f, x)
    }
    return Triple(r1 + m, g1 + m, b1 + m)
}
