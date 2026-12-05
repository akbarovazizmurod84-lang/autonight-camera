package uz.autonight.camera

import android.Manifest
import android.annotation.SuppressLint
import android.app.Application
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.net.Uri
import android.os.Environment
import android.os.PowerManager
import android.os.StatFs
import android.os.SystemClock
import android.util.Size
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.core.SurfaceOrientedMeteringPointFactory
import androidx.camera.video.Recording
import androidx.camera.video.VideoRecordEvent
import androidx.camera.view.PreviewView
import androidx.concurrent.futures.await
import androidx.core.content.ContextCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import uz.autonight.camera.camera.CameraEngine
import uz.autonight.camera.camera.CaptureMode
import uz.autonight.camera.camera.FrameAnalyzer
import uz.autonight.camera.camera.ImageEnhancer
import uz.autonight.camera.camera.LowLightController
import uz.autonight.camera.camera.MediaSaver
import uz.autonight.camera.camera.VideoQuality
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

data class UiState(
    val mode: CaptureMode = CaptureMode.PHOTO,
    val backLens: Boolean = true,
    val quality: VideoQuality = VideoQuality.FHD,
    val fps: Int = 60,
    val autoTorch: Boolean = true,
    val stabilization: Boolean = true,
    val nightExtension: Boolean = true,
    val nightExtActive: Boolean = false,
    val nightExtAvailable: Boolean = false,
    val flashOn: Boolean = false,
    val autoTorchOn: Boolean = false,
    val nightActive: Boolean = false,
    val hot: Boolean = false,
    val recording: Boolean = false,
    val recordSeconds: Int = 0,
    val zoom: Float = 1f,
    val minZoom: Float = 1f,
    val maxZoom: Float = 1f,
    val maxZoomSetting: Float = 30f,
    val showZoomDial: Boolean = false,
    val lastThumb: Bitmap? = null,
    val lastUri: Uri? = null,
    val lastMime: String = "image/jpeg",
    val busy: Boolean = false,
    val message: String? = null,
    val showSettings: Boolean = false,
    val focusPoint: Pair<Float, Float>? = null,
    val focusTick: Int = 0,
    val exposureInfo: String = ""
)

class CameraViewModel(app: Application) : AndroidViewModel(app), LowLightController.Listener {

    private val ctx: Application get() = getApplication()
    private val engine = CameraEngine(app)
    private val controller = LowLightController(this)

    private val _ui = MutableStateFlow(UiState())
    val ui: StateFlow<UiState> = _ui.asStateFlow()

    private var owner: LifecycleOwner? = null
    private var previewView: PreviewView? = null
    private var initialized = false
    private var recording: Recording? = null
    private var lastUiPush = 0L
    private var thermalHot = false

    // ---------------- Kadr tahlili ----------------

    private val analyzer = FrameAnalyzer { stats ->
        val now = SystemClock.uptimeMillis()
        controller.onFrame(stats, now)
        if (now - lastUiPush > 250) {
            lastUiPush = now
            val info = "ISO ${controller.currentIso} · 1/${max(1L, 1_000_000_000L / max(1L, controller.currentExposureNs))}s"
            _ui.update {
                it.copy(
                    nightActive = controller.nightActive,
                    autoTorchOn = controller.torchActive,
                    exposureInfo = info
                )
            }
        }
    }

    private val captureCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(
            session: CameraCaptureSession,
            request: CaptureRequest,
            result: TotalCaptureResult
        ) {
            controller.onCaptureResult(
                result.get(CaptureResult.SENSOR_SENSITIVITY),
                result.get(CaptureResult.SENSOR_EXPOSURE_TIME)
            )
        }
    }

    // ---------------- Harorat nazorati ----------------

    private val powerManager = app.getSystemService(PowerManager::class.java)
    private val thermalListener = PowerManager.OnThermalStatusChangedListener { onThermal(it) }

    init {
        powerManager?.addThermalStatusListener(ContextCompat.getMainExecutor(app), thermalListener)
    }

    private fun onThermal(status: Int) {
        val hot = status >= PowerManager.THERMAL_STATUS_SEVERE
        if (hot == thermalHot) return
        thermalHot = hot
        if (hot) {
            controller.autoTorchEnabled = false
            if (_ui.value.flashOn) {
                _ui.update { it.copy(flashOn = false) }
                engine.setFlash(false)
                controller.onUserLight(false, SystemClock.uptimeMillis())
            }
            engine.setTorch(false)
            _ui.update { it.copy(hot = true, message = ctx.getString(R.string.msg_hot)) }
        } else {
            controller.autoTorchEnabled = _ui.value.autoTorch
            _ui.update { it.copy(hot = false) }
        }
    }

    // ---------------- Bog'lash ----------------

    fun attach(owner: LifecycleOwner, view: PreviewView) {
        this.owner = owner
        previewView = view
        viewModelScope.launch {
            if (!initialized) {
                try {
                    engine.init()
                    initialized = true
                } catch (e: Exception) {
                    _ui.update { it.copy(message = ctx.getString(R.string.msg_camera_error, e.message ?: "")) }
                    return@launch
                }
            }
            rebind()
        }
    }

    fun detach() {
        recording?.stop()
        recording = null
        owner = null
        previewView = null
    }

    private fun rebind() {
        val o = owner ?: return
        val v = previewView ?: return
        val s = _ui.value
        controller.reset()
        zoomJob?.cancel()
        currentZoom = 1f
        targetZoom = 1f
        val cfg = CameraEngine.Config(
            mode = s.mode,
            backLens = s.backLens,
            quality = s.quality,
            fps = s.fps,
            stabilization = s.stabilization,
            useNightExtension = s.nightExtension,
            flashOn = s.flashOn && s.mode == CaptureMode.PHOTO
        )
        val info = try {
            engine.bind(o, v.surfaceProvider, cfg, analyzer, captureCallback)
        } catch (e: Exception) {
            if (s.mode == CaptureMode.VIDEO && s.fps != 30) {
                _ui.update { it.copy(fps = 30, message = ctx.getString(R.string.msg_fps_fallback)) }
                rebind()
            } else {
                _ui.update { it.copy(message = ctx.getString(R.string.msg_camera_error, e.message ?: "")) }
            }
            return
        }

        controller.caps = engine.sensorCaps()
        controller.shutterCapNs = if (s.mode == CaptureMode.VIDEO) 1_000_000_000L / info.fps else 66_666_666L
        controller.manualAllowed = !info.nightExtensionActive
        controller.autoTorchEnabled = s.autoTorch && !thermalHot
        controller.userLightOn = false
        if (s.flashOn && s.mode == CaptureMode.VIDEO) {
            engine.setTorch(true)
            controller.onUserLight(true, SystemClock.uptimeMillis())
        }

        val (mn, mx) = engine.zoomRange()
        val stabMsg = if (s.mode == CaptureMode.VIDEO && s.stabilization && !info.eisSupported)
            ctx.getString(R.string.msg_ois_only) else null
        _ui.update {
            it.copy(
                minZoom = mn,
                maxZoom = min(mx, it.maxZoomSetting),
                zoom = 1f,
                nightExtActive = info.nightExtensionActive,
                nightExtAvailable = info.nightExtensionAvailable || it.nightExtAvailable,
                message = stabMsg ?: it.message
            )
        }
    }

    fun setRotation(rotation: Int) = engine.setTargetRotation(rotation)

    // ---------------- Sozlamalar ----------------

    fun setMode(mode: CaptureMode) {
        if (_ui.value.recording || _ui.value.mode == mode) return
        if (_ui.value.flashOn) engine.setTorch(false)
        _ui.update { it.copy(mode = mode, flashOn = false) }
        rebind()
    }

    fun switchLens() {
        if (_ui.value.recording) return
        _ui.update { it.copy(backLens = !it.backLens, flashOn = false) }
        rebind()
    }

    fun toggleSettings() = _ui.update { it.copy(showSettings = !it.showSettings) }

    fun setAutoTorch(on: Boolean) {
        _ui.update { it.copy(autoTorch = on) }
        controller.autoTorchEnabled = on && !thermalHot
    }

    fun setStabilization(on: Boolean) {
        _ui.update { it.copy(stabilization = on) }
        if (!_ui.value.recording) rebind()
    }

    fun setNightExtension(on: Boolean) {
        _ui.update { it.copy(nightExtension = on) }
        if (_ui.value.mode == CaptureMode.PHOTO) rebind()
    }

    fun setQuality(q: VideoQuality) {
        if (_ui.value.recording) return
        _ui.update { it.copy(quality = q) }
        if (_ui.value.mode == CaptureMode.VIDEO) rebind()
    }

    fun setFps(fps: Int) {
        if (_ui.value.recording) return
        _ui.update { it.copy(fps = fps) }
        if (_ui.value.mode == CaptureMode.VIDEO) rebind()
    }

    fun setMaxZoom(z: Float) {
        val (_, mx) = engine.zoomRange()
        _ui.update { it.copy(maxZoomSetting = z, maxZoom = min(mx, z)) }
        if (currentZoom > min(mx, z)) zoomTo(min(mx, z))
    }

    fun clearMessage() = _ui.update { it.copy(message = null) }

    // ---------------- Vspishka ----------------

    fun toggleFlash() {
        val s = _ui.value
        if (!s.flashOn && thermalHot) {
            _ui.update { it.copy(message = ctx.getString(R.string.msg_hot)) }
            return
        }
        val on = !s.flashOn
        _ui.update { it.copy(flashOn = on) }
        if (s.mode == CaptureMode.PHOTO) {
            engine.setFlash(on)
        } else {
            engine.setTorch(on)
            controller.onUserLight(on, SystemClock.uptimeMillis())
        }
    }

    // ---------------- Suratga olish ----------------

    fun shutter() {
        if (_ui.value.mode == CaptureMode.PHOTO) takePhoto() else toggleRecording()
    }

    private fun takePhoto() {
        val ic = engine.imageCapture ?: return
        if (_ui.value.busy) return
        _ui.update { it.copy(busy = true) }
        ic.takePicture(ContextCompat.getMainExecutor(ctx), object : ImageCapture.OnImageCapturedCallback() {
            override fun onCaptureSuccess(image: ImageProxy) {
                val rot = image.imageInfo.rotationDegrees
                val bmp = try {
                    image.toBitmap()
                } catch (e: Exception) {
                    null
                } finally {
                    image.close()
                }
                if (bmp == null) {
                    _ui.update { it.copy(busy = false, message = ctx.getString(R.string.msg_capture_error)) }
                    return
                }
                viewModelScope.launch(Dispatchers.Default) {
                    val rotated = ImageEnhancer.rotate(bmp, rot)
                    // Shovqin kamaytirish kamerada (NR HIGH_QUALITY), so'ng yoritishni ko'tarish
                    val out = try {
                        ImageEnhancer.enhance(rotated)
                    } catch (e: Throwable) {
                        rotated
                    }
                    val uri = MediaSaver.saveJpeg(ctx, out)
                    val tw = 160
                    val thumb = Bitmap.createScaledBitmap(out, tw, max(1, tw * out.height / out.width), true)
                    if (out !== rotated) rotated.recycle()
                    out.recycle()
                    _ui.update {
                        it.copy(
                            busy = false,
                            lastThumb = thumb,
                            lastUri = uri ?: it.lastUri,
                            lastMime = "image/jpeg",
                            message = if (uri == null) ctx.getString(R.string.msg_save_error) else null
                        )
                    }
                }
            }

            override fun onError(exception: ImageCaptureException) {
                _ui.update { it.copy(busy = false, message = ctx.getString(R.string.msg_capture_error)) }
            }
        })
    }

    private fun freeBytes(): Long = try {
        StatFs(Environment.getDataDirectory().path).availableBytes
    } catch (e: Exception) {
        Long.MAX_VALUE
    }

    @SuppressLint("MissingPermission")
    private fun toggleRecording() {
        val active = recording
        if (active != null) {
            active.stop()
            recording = null
            return
        }
        val vc = engine.videoCapture ?: return
        if (freeBytes() < 500L * 1024 * 1024) {
            _ui.update { it.copy(message = ctx.getString(R.string.msg_no_space)) }
            return
        }
        var pending = vc.output.prepareRecording(ctx, MediaSaver.videoOptions(ctx))
        if (ContextCompat.checkSelfPermission(ctx, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        ) {
            pending = pending.withAudioEnabled()
        }
        var lastSpaceCheck = 0
        recording = pending.start(ContextCompat.getMainExecutor(ctx)) { ev ->
            when (ev) {
                is VideoRecordEvent.Start -> _ui.update { it.copy(recording = true, recordSeconds = 0) }
                is VideoRecordEvent.Status -> {
                    val sec = (ev.recordingStats.recordedDurationNanos / 1_000_000_000L).toInt()
                    if (sec != _ui.value.recordSeconds) _ui.update { it.copy(recordSeconds = sec) }
                    if (sec - lastSpaceCheck >= 5) {
                        lastSpaceCheck = sec
                        if (freeBytes() < 200L * 1024 * 1024) {
                            recording?.stop()
                            recording = null
                            _ui.update { it.copy(message = ctx.getString(R.string.msg_no_space)) }
                        }
                    }
                }
                is VideoRecordEvent.Finalize -> {
                    recording = null
                    val uri = ev.outputResults.outputUri
                    _ui.update { it.copy(recording = false) }
                    if (uri != Uri.EMPTY) {
                        viewModelScope.launch(Dispatchers.IO) {
                            val thumb = try {
                                ctx.contentResolver.loadThumbnail(uri, Size(160, 160), null)
                            } catch (e: Exception) {
                                null
                            }
                            _ui.update {
                                it.copy(lastThumb = thumb ?: it.lastThumb, lastUri = uri, lastMime = "video/mp4")
                            }
                        }
                    } else if (ev.hasError()) {
                        _ui.update { it.copy(message = ctx.getString(R.string.msg_record_error)) }
                    }
                }
                else -> Unit
            }
        }
    }

    // ---------------- Fokus ----------------

    fun tapFocus(x: Float, y: Float) {
        val v = previewView ?: return
        val point = v.meteringPointFactory.createPoint(x, y)
        engine.focusAt(point, !controller.manualMode)
        _ui.update { it.copy(focusPoint = x to y, focusTick = it.focusTick + 1) }
        val tick = _ui.value.focusTick
        viewModelScope.launch {
            delay(1000)
            if (_ui.value.focusTick == tick) _ui.update { it.copy(focusPoint = null) }
        }
    }

    private suspend fun focusCenter(assistLight: Boolean) {
        val point = SurfaceOrientedMeteringPointFactory(1f, 1f).createPoint(0.5f, 0.5f)
        if (assistLight) {
            engine.setTorch(true)
            delay(200)
        }
        val f = engine.focusAt(point, false)
        if (f != null) {
            withTimeoutOrNull(1500) {
                try {
                    f.await()
                } catch (_: Exception) {
                }
            }
        }
        if (assistLight) {
            val s = _ui.value
            val keepOn = controller.torchActive || (s.flashOn && s.mode == CaptureMode.VIDEO)
            if (!keepOn) engine.setTorch(false)
        }
    }

    // ---------------- Zoom ----------------

    private var currentZoom = 1f
    private var targetZoom = 1f
    private var zoomJob: Job? = null
    private var unlockJob: Job? = null
    private var fingerActive = false
    private var followingFinger = false

    private fun clampZoom(z: Float): Float {
        val s = _ui.value
        return z.coerceIn(s.minZoom, max(s.minZoom, s.maxZoom))
    }

    private fun setZoomNow(z: Float) {
        currentZoom = z
        engine.setZoom(z)
        _ui.update { it.copy(zoom = z) }
    }

    /** Zoom paytida AE va oq balans qotiriladi — yorqinlik sakramaydi. */
    private fun beginZoom() {
        unlockJob?.cancel()
        if (!controller.paused) {
            controller.paused = true
            engine.aeAwbLocked = true
            engine.applyOptions()
        }
    }

    private fun endZoomSoon() {
        unlockJob?.cancel()
        unlockJob = viewModelScope.launch {
            delay(350)
            controller.paused = false
            engine.aeAwbLocked = false
            engine.applyOptions()
            focusCenter(false)
        }
    }

    /** Tugma bosilganda: 0,4 s ichida ease-in-out egri chiziq bo'yicha, logarifmik shkalada. */
    fun zoomTo(target: Float) {
        val t = clampZoom(target)
        targetZoom = t
        zoomJob?.cancel()
        beginZoom()
        zoomJob = viewModelScope.launch {
            val a = ln(currentZoom)
            val b = ln(t)
            val t0 = SystemClock.uptimeMillis()
            while (true) {
                val p = ((SystemClock.uptimeMillis() - t0) / ZOOM_ANIM_MS).coerceIn(0f, 1f)
                val e = if (p < 0.5f) 4f * p * p * p else 1f - (-2f * p + 2f).pow(3) / 2f
                setZoomNow(exp(a + (b - a) * e))
                if (p >= 1f) break
                delay(16)
            }
            endZoomSoon()
        }
    }

    fun gestureStart() {
        targetZoom = currentZoom
        fingerActive = true
    }

    /** Barmoq bilan zoom: past chastotali filtr bilan tekislanadi. */
    fun gestureZoom(factor: Float) {
        targetZoom = clampZoom(targetZoom * factor)
        fingerActive = true
        if (followingFinger && zoomJob?.isActive == true) return
        zoomJob?.cancel()
        beginZoom()
        followingFinger = true
        zoomJob = viewModelScope.launch {
            try {
                while (true) {
                    val c = ln(currentZoom)
                    val g = ln(targetZoom)
                    val n = c + (g - c) * 0.25f
                    if (abs(g - n) < 0.002f) {
                        if (currentZoom != targetZoom) setZoomNow(targetZoom)
                        if (!fingerActive) break
                    } else {
                        setZoomNow(exp(n))
                    }
                    delay(16)
                }
            } finally {
                followingFinger = false
            }
            endZoomSoon()
        }
    }

    fun gestureEnd() {
        fingerActive = false
    }

    fun showDial() = _ui.update { it.copy(showZoomDial = true) }
    fun hideDial() = _ui.update { it.copy(showZoomDial = false) }

    // ---------------- LowLightController.Listener ----------------

    override fun applyAeCompensation(index: Int) = engine.setAeCompensation(index)

    override fun applyManualExposure(iso: Int, exposureNs: Long) {
        engine.manualIso = iso
        engine.manualExpNs = exposureNs
        engine.applyOptions()
    }

    override fun applyAutoExposure() {
        engine.manualIso = null
        engine.manualExpNs = null
        engine.applyOptions()
    }

    override fun setTorch(on: Boolean) = engine.setTorch(on)

    override fun requestRefocus(withAssistLight: Boolean) {
        viewModelScope.launch { focusCenter(withAssistLight) }
    }

    override fun onCleared() {
        powerManager?.removeThermalStatusListener(thermalListener)
        recording?.stop()
        engine.shutdown()
        super.onCleared()
    }

    companion object {
        private const val ZOOM_ANIM_MS = 400f
    }
}
