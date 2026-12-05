package uz.autonight.camera.ui

import android.content.Intent
import android.view.OrientationEventListener
import android.view.Surface
import androidx.camera.view.PreviewView
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.delay
import uz.autonight.camera.CameraViewModel
import uz.autonight.camera.R
import uz.autonight.camera.UiState
import uz.autonight.camera.camera.CaptureMode
import uz.autonight.camera.camera.VideoQuality
import java.util.Locale
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.roundToInt

private val Accent = Color(0xFFFFD54F)
private val Panel = Color(0xCC000000)

@Composable
fun CameraScreen(vm: CameraViewModel) {
    val ui by vm.ui.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current

    val previewView = remember {
        PreviewView(context).apply {
            scaleType = PreviewView.ScaleType.FIT_CENTER
            implementationMode = PreviewView.ImplementationMode.COMPATIBLE
        }
    }

    DisposableEffect(owner) {
        vm.attach(owner, previewView)
        onDispose { vm.detach() }
    }

    // Telefon burilishiga qarab rasm/video yo'nalishi
    DisposableEffect(Unit) {
        val listener = object : OrientationEventListener(context) {
            override fun onOrientationChanged(orientation: Int) {
                if (orientation == ORIENTATION_UNKNOWN) return
                val rotation = when (orientation) {
                    in 45 until 135 -> Surface.ROTATION_270
                    in 135 until 225 -> Surface.ROTATION_180
                    in 225 until 315 -> Surface.ROTATION_90
                    else -> Surface.ROTATION_0
                }
                vm.setRotation(rotation)
            }
        }
        listener.enable()
        onDispose { listener.disable() }
    }

    LaunchedEffect(ui.message) {
        if (ui.message != null) {
            delay(3000)
            vm.clearMessage()
        }
    }
    LaunchedEffect(ui.showZoomDial, ui.zoom) {
        if (ui.showZoomDial) {
            delay(2500)
            vm.hideDial()
        }
    }

    Box(
        Modifier
            .fillMaxSize()
            .background(Color.Black)
    ) {
        AndroidView(factory = { previewView }, modifier = Modifier.fillMaxSize())

        // Imo-ishoralar: bosish — fokus, ikki barmoq — zoom
        Box(
            Modifier
                .fillMaxSize()
                .pointerInput(Unit) { cameraGestures(vm) }
        )

        ui.focusPoint?.let { (x, y) -> FocusRing(x, y) }

        TopBar(ui, vm)

        Column(
            Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(bottom = 16.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            ui.message?.let {
                Text(
                    it,
                    color = Color.White,
                    fontSize = 14.sp,
                    modifier = Modifier
                        .padding(horizontal = 24.dp, vertical = 8.dp)
                        .background(Panel, RoundedCornerShape(12.dp))
                        .padding(horizontal = 14.dp, vertical = 8.dp)
                )
            }
            if (ui.showZoomDial) {
                ZoomDial(ui, vm)
            } else {
                ZoomButtons(ui, vm)
            }
            Spacer(Modifier.height(12.dp))
            ModeSwitch(ui, vm)
            Spacer(Modifier.height(16.dp))
            BottomControls(ui, vm)
        }

        if (ui.showSettings) SettingsPanel(ui, vm)
    }
}

private suspend fun PointerInputScope.cameraGestures(vm: CameraViewModel) {
    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false)
        val start = down.position
        val t0 = down.uptimeMillis
        var multi = false
        var moved = false
        while (true) {
            val event = awaitPointerEvent()
            val pressed = event.changes.count { it.pressed }
            if (pressed >= 2) {
                if (!multi) {
                    multi = true
                    vm.gestureStart()
                }
                val z = event.calculateZoom()
                if (z != 1f) vm.gestureZoom(z)
                event.changes.forEach { it.consume() }
            } else if (pressed == 1 && !multi) {
                val p = event.changes.first { it.pressed }
                if ((p.position - start).getDistance() > viewConfiguration.touchSlop) moved = true
            }
            if (pressed == 0) {
                if (multi) {
                    vm.gestureEnd()
                } else if (!moved && event.changes.first().uptimeMillis - t0 < 400) {
                    vm.tapFocus(start.x, start.y)
                }
                break
            }
        }
    }
}

@Composable
private fun FocusRing(x: Float, y: Float) {
    val half = with(LocalDensity.current) { 36.dp.toPx() }
    Box(
        Modifier
            .offset { IntOffset((x - half).roundToInt(), (y - half).roundToInt()) }
            .size(72.dp)
            .border(2.dp, Accent, CircleShape)
    )
}

@Composable
private fun Chip(text: String, active: Boolean, activeColor: Color = Color(0xFF66BB6A)) {
    Text(
        text,
        color = if (active) Color.Black else Color(0xFFBDBDBD),
        fontSize = 12.sp,
        fontWeight = FontWeight.SemiBold,
        modifier = Modifier
            .padding(horizontal = 3.dp)
            .background(if (active) activeColor else Color(0x66000000), RoundedCornerShape(10.dp))
            .padding(horizontal = 10.dp, vertical = 5.dp)
    )
}

@Composable
private fun TopBar(ui: UiState, vm: CameraViewModel) {
    Row(
        Modifier
            .fillMaxWidth()
            .statusBarsPadding()
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        // Vspishka (qo'lda)
        Text(
            if (ui.flashOn) "⚡ ON" else "⚡ OFF",
            color = if (ui.flashOn) Accent else Color.White,
            fontSize = 14.sp,
            fontWeight = FontWeight.Bold,
            modifier = Modifier
                .clip(RoundedCornerShape(14.dp))
                .background(Color(0x66000000))
                .clickable { vm.toggleFlash() }
                .padding(horizontal = 12.dp, vertical = 8.dp)
        )
        Row(
            Modifier.weight(1f),
            horizontalArrangement = Arrangement.Center,
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (ui.recording) {
                val m = ui.recordSeconds / 60
                val s = ui.recordSeconds % 60
                Chip(String.format(Locale.US, "● %02d:%02d", m, s), true, Color(0xFFE53935))
            } else {
                Chip(stringResource(R.string.auto_night), ui.nightActive)
                if (ui.nightExtActive) Chip("🌙 " + stringResource(R.string.night_ext), true, Color(0xFF7986CB))
            }
            if (ui.autoTorchOn) Chip("🔦 " + stringResource(R.string.torch_on), true, Accent)
            if (ui.hot) Chip("🌡", true, Color(0xFFFF7043))
        }
        Text(
            "⚙",
            color = Color.White,
            fontSize = 22.sp,
            modifier = Modifier
                .clip(CircleShape)
                .clickable { vm.toggleSettings() }
                .padding(8.dp)
        )
    }
}

private val ZOOM_STOPS = listOf(0.6f, 1f, 3f, 10f)

private fun fmtZoom(z: Float): String =
    if (z < 1f || z % 1f > 0.05f) String.format(Locale.US, "%.1f", z) else z.roundToInt().toString()

@Composable
private fun ZoomButtons(ui: UiState, vm: CameraViewModel) {
    val stops = ZOOM_STOPS.filter { it >= ui.minZoom - 0.05f && it <= ui.maxZoom + 0.05f }
        .ifEmpty { listOf(1f) }
    val activeStop = stops.lastOrNull { it <= ui.zoom * 1.001f } ?: stops.first()
    Row(
        Modifier
            .background(Color(0x55000000), RoundedCornerShape(24.dp))
            .padding(4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        stops.forEach { stop ->
            val active = stop == activeStop
            val label = if (active) fmtZoom(ui.zoom) + "x" else fmtZoom(stop)
            Box(
                Modifier
                    .padding(horizontal = 3.dp)
                    .size(if (active) 44.dp else 36.dp)
                    .clip(CircleShape)
                    .background(Color(0x88000000))
                    .pointerInput(stop) {
                        detectTapGestures(
                            onTap = { vm.zoomTo(stop) },
                            onLongPress = { vm.showDial() }
                        )
                    },
                contentAlignment = Alignment.Center
            ) {
                Text(
                    label,
                    color = if (active) Accent else Color.White,
                    fontSize = if (active) 13.sp else 12.sp,
                    fontWeight = FontWeight.Bold
                )
            }
        }
    }
}

/** Ushlab turilganda chiqadigan yoysimon zoom g'ildiragi (logarifmik shkala). */
@Composable
private fun ZoomDial(ui: UiState, vm: CameraViewModel) {
    val ticks = remember(ui.minZoom, ui.maxZoom) {
        val list = mutableListOf<Float>()
        var v = 0.5f
        while (v <= 30f) {
            if (v >= ui.minZoom - 0.01f && v <= ui.maxZoom + 0.01f) list.add(v)
            v = when {
                v < 1f -> v + 0.1f
                v < 3f -> v + 0.25f
                v < 10f -> v + 1f
                else -> v + 5f
            }
        }
        list
    }
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(fmtZoom(ui.zoom) + "x", color = Accent, fontSize = 16.sp, fontWeight = FontWeight.Bold)
        Canvas(
            Modifier
                .fillMaxWidth()
                .height(64.dp)
                .background(Color(0x66000000))
                .pointerInput(Unit) {
                    val pxPerLog = 110.dp.toPx()
                    detectHorizontalDragGestures(
                        onDragStart = { vm.gestureStart() },
                        onDragEnd = { vm.gestureEnd() },
                        onDragCancel = { vm.gestureEnd() }
                    ) { change, dx ->
                        change.consume()
                        vm.gestureZoom(exp(-dx / pxPerLog))
                    }
                }
        ) {
            val pxPerLog = 110.dp.toPx()
            val cx = size.width / 2f
            val half = size.width / 2f
            val base = size.height * 0.25f
            val cur = ln(ui.zoom)
            for (t in ticks) {
                val x = cx + (ln(t) - cur) * pxPerLog
                if (x < 0f || x > size.width) continue
                val d = (x - cx) / half
                val y = base + d * d * size.height * 0.35f   // yoy shakli
                val major = ZOOM_STOPS.any { kotlin.math.abs(it - t) < 0.01f }
                drawLine(
                    color = if (major) Color.White else Color(0x99FFFFFF),
                    start = Offset(x, y),
                    end = Offset(x, y + if (major) 22f * density else 12f * density),
                    strokeWidth = if (major) 3f else 1.5f
                )
            }
            val tri = Path().apply {
                moveTo(cx - 8.dp.toPx(), 0f)
                lineTo(cx + 8.dp.toPx(), 0f)
                lineTo(cx, 10.dp.toPx())
                close()
            }
            drawPath(tri, Accent)
        }
    }
}

@Composable
private fun ModeSwitch(ui: UiState, vm: CameraViewModel) {
    Row(horizontalArrangement = Arrangement.spacedBy(28.dp)) {
        listOf(CaptureMode.PHOTO to R.string.mode_photo, CaptureMode.VIDEO to R.string.mode_video)
            .forEach { (mode, res) ->
                Text(
                    stringResource(res),
                    color = if (ui.mode == mode) Accent else Color.White,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .clickable(enabled = !ui.recording) { vm.setMode(mode) }
                        .padding(horizontal = 8.dp, vertical = 4.dp)
                )
            }
    }
}

@Composable
private fun BottomControls(ui: UiState, vm: CameraViewModel) {
    val context = LocalContext.current
    Row(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 32.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        // Oxirgi rasm miniaturasi → galereya
        Box(
            Modifier
                .size(56.dp)
                .clip(RoundedCornerShape(12.dp))
                .background(Color(0xFF222222))
                .border(1.5.dp, Color.White, RoundedCornerShape(12.dp))
                .clickable(enabled = ui.lastUri != null) {
                    val uri = ui.lastUri ?: return@clickable
                    val intent = Intent(Intent.ACTION_VIEW)
                        .setDataAndType(uri, ui.lastMime)
                        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                    runCatching { context.startActivity(intent) }
                }
        ) {
            ui.lastThumb?.let { bmp ->
                val img = remember(bmp) { bmp.asImageBitmap() }
                Image(img, contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
            }
        }

        // Katta suratga olish tugmasi
        Box(
            Modifier
                .size(80.dp)
                .border(4.dp, Color.White, CircleShape)
                .padding(7.dp)
                .clip(if (ui.recording) RoundedCornerShape(10.dp) else CircleShape)
                .background(
                    when {
                        ui.mode == CaptureMode.VIDEO -> Color(0xFFE53935)
                        ui.busy -> Color.Gray
                        else -> Color.White
                    }
                )
                .clickable { vm.shutter() }
        )

        // Old/orqa kamera
        Box(
            Modifier
                .size(56.dp)
                .clip(CircleShape)
                .background(Color(0x66FFFFFF))
                .clickable(enabled = !ui.recording) { vm.switchLens() },
            contentAlignment = Alignment.Center
        ) {
            Text("🔄", color = Color.White, fontSize = 24.sp)
        }
    }
}

@Composable
private fun SettingRow(title: String, checked: Boolean, enabled: Boolean = true, onChange: (Boolean) -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(title, color = if (enabled) Color.White else Color.Gray, fontSize = 15.sp, modifier = Modifier.weight(1f))
        Switch(checked = checked, onCheckedChange = onChange, enabled = enabled)
    }
}

@Composable
private fun <T> Segmented(title: String, options: List<Pair<T, String>>, selected: T, onSelect: (T) -> Unit) {
    Column(Modifier.padding(vertical = 6.dp)) {
        Text(title, color = Color.White, fontSize = 15.sp)
        Spacer(Modifier.height(6.dp))
        Row {
            options.forEach { (value, label) ->
                val on = value == selected
                Text(
                    label,
                    color = if (on) Color.Black else Color.White,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier
                        .padding(end = 8.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(if (on) Accent else Color(0xFF333333))
                        .clickable { onSelect(value) }
                        .padding(horizontal = 14.dp, vertical = 7.dp)
                )
            }
        }
    }
}

@Composable
private fun SettingsPanel(ui: UiState, vm: CameraViewModel) {
    Box(
        Modifier
            .fillMaxSize()
            .background(Color(0x99000000))
            .clickable { vm.toggleSettings() },
        contentAlignment = Alignment.Center
    ) {
        Column(
            Modifier
                .width(320.dp)
                .clip(RoundedCornerShape(20.dp))
                .background(Color(0xFF1C1C1E))
                .pointerInput(Unit) { detectTapGestures { } } // panel ichidagi bosish oynani yopmasin
                .padding(20.dp)
        ) {
            Text(stringResource(R.string.settings), color = Color.White, fontSize = 20.sp, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(10.dp))
            SettingRow(stringResource(R.string.set_auto_torch), ui.autoTorch) { vm.setAutoTorch(it) }
            SettingRow(stringResource(R.string.set_stab), ui.stabilization, enabled = !ui.recording) {
                vm.setStabilization(it)
            }
            SettingRow(
                if (ui.nightExtAvailable) stringResource(R.string.set_night_ext) else stringResource(R.string.set_night_ext_na),
                ui.nightExtension && ui.nightExtAvailable,
                enabled = ui.nightExtAvailable
            ) { vm.setNightExtension(it) }
            Segmented(
                stringResource(R.string.set_quality),
                listOf(VideoQuality.FHD to "FHD 1080p", VideoQuality.UHD to "4K"),
                ui.quality
            ) { vm.setQuality(it) }
            Segmented(stringResource(R.string.set_fps), listOf(60 to "60 FPS", 30 to "30 FPS"), ui.fps) { vm.setFps(it) }
            Segmented(
                stringResource(R.string.set_max_zoom),
                listOf(10f to "10x", 20f to "20x", 30f to "30x"),
                ui.maxZoomSetting
            ) { vm.setMaxZoom(it) }
            if (ui.exposureInfo.isNotEmpty()) {
                Spacer(Modifier.height(8.dp))
                Text(ui.exposureInfo, color = Color.Gray, fontSize = 12.sp)
            }
            Spacer(Modifier.height(12.dp))
            Text(
                stringResource(R.string.close),
                color = Accent,
                fontSize = 16.sp,
                fontWeight = FontWeight.Bold,
                modifier = Modifier
                    .align(Alignment.End)
                    .clip(RoundedCornerShape(8.dp))
                    .clickable { vm.toggleSettings() }
                    .padding(8.dp)
            )
        }
    }
}
