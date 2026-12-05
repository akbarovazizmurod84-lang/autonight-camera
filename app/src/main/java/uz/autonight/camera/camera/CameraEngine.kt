package uz.autonight.camera.camera

import android.content.Context
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.util.Range
import android.util.Size
import androidx.annotation.OptIn
import androidx.camera.camera2.interop.Camera2CameraControl
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.Camera2Interop
import androidx.camera.camera2.interop.CaptureRequestOptions
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.AspectRatio
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.FocusMeteringResult
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageCapture
import androidx.camera.core.MeteringPoint
import androidx.camera.core.Preview
import androidx.camera.core.UseCase
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.extensions.ExtensionMode
import androidx.camera.extensions.ExtensionsManager
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.video.FallbackStrategy
import androidx.camera.video.Quality
import androidx.camera.video.QualitySelector
import androidx.camera.video.Recorder
import androidx.camera.video.VideoCapture
import androidx.concurrent.futures.await
import androidx.lifecycle.LifecycleOwner
import com.google.common.util.concurrent.ListenableFuture
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.max

enum class CaptureMode { PHOTO, VIDEO }
enum class VideoQuality { FHD, UHD }

/**
 * CameraX + Camera2 interop qatlami. Use-case'larni bog'laydi va
 * qo'lda ekspozitsiya, FPS, shovqin kamaytirish, OIS/EIS, AE/AWB qotirish
 * kabi Camera2 parametrlarini boshqaradi.
 */
@OptIn(ExperimentalCamera2Interop::class)
class CameraEngine(private val context: Context) {

    data class Config(
        val mode: CaptureMode,
        val backLens: Boolean,
        val quality: VideoQuality,
        val fps: Int,
        val stabilization: Boolean,
        val useNightExtension: Boolean,
        val flashOn: Boolean
    )

    data class Info(
        val nightExtensionActive: Boolean,
        val nightExtensionAvailable: Boolean,
        val eisSupported: Boolean,
        val oisSupported: Boolean,
        val analysisActive: Boolean,
        val fps: Int
    )

    private var provider: ProcessCameraProvider? = null
    private var extensions: ExtensionsManager? = null
    private val analysisExecutor = Executors.newSingleThreadExecutor()

    var camera: Camera? = null
        private set
    var imageCapture: ImageCapture? = null
        private set
    var videoCapture: VideoCapture<Recorder>? = null
        private set

    // Camera2 so'rov holati
    @Volatile var manualIso: Int? = null
    @Volatile var manualExpNs: Long? = null
    @Volatile var aeAwbLocked = false
    private var fpsRange: Range<Int>? = null
    private var frameDurationNs = 33_333_333L
    private var oisSupported = false
    private var eisSupported = false
    private var eisOn = false
    private var nrMode: Int? = null
    private var nightActive = false

    suspend fun init() {
        val p = ProcessCameraProvider.getInstance(context).await()
        provider = p
        extensions = try {
            withTimeoutOrNull(900) { ExtensionsManager.getInstanceAsync(context, p).await() }
        } catch (_: Throwable) {
            null
        }
    }

    fun bind(
        owner: LifecycleOwner,
        surfaceProvider: Preview.SurfaceProvider,
        cfg: Config,
        analyzer: ImageAnalysis.Analyzer,
        captureCallback: CameraCaptureSession.CaptureCallback
    ): Info {
        val p = provider ?: throw IllegalStateException("Kamera tayyor emas")
        p.unbindAll()
        camera = null
        imageCapture = null
        videoCapture = null
        manualIso = null
        manualExpNs = null
        aeAwbLocked = false

        val base = if (cfg.backLens) CameraSelector.DEFAULT_BACK_CAMERA else CameraSelector.DEFAULT_FRONT_CAMERA
        val ext = extensions
        val nightAvailable = cfg.mode == CaptureMode.PHOTO && ext != null &&
            runCatching { ext.isExtensionAvailable(base, ExtensionMode.NIGHT) }.getOrDefault(false)
        val useNight = nightAvailable && cfg.useNightExtension
        val selector = if (useNight && ext != null) {
            ext.getExtensionEnabledCameraSelector(base, ExtensionMode.NIGHT)
        } else base
        nightActive = useNight

        val aspect = if (cfg.mode == CaptureMode.VIDEO) AspectRatio.RATIO_16_9 else AspectRatio.RATIO_4_3
        val aspectStrategy = AspectRatioStrategy(aspect, AspectRatioStrategy.FALLBACK_RULE_AUTO)

        val previewBuilder = Preview.Builder()
            .setResolutionSelector(ResolutionSelector.Builder().setAspectRatioStrategy(aspectStrategy).build())
        if (!useNight) {
            Camera2Interop.Extender(previewBuilder).setSessionCaptureCallback(captureCallback)
        }
        val preview = previewBuilder.build()
        preview.setSurfaceProvider(surfaceProvider)

        val analysis = ImageAnalysis.Builder()
            .setResolutionSelector(
                ResolutionSelector.Builder()
                    .setAspectRatioStrategy(aspectStrategy)
                    .setResolutionStrategy(
                        ResolutionStrategy(Size(640, 480), ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER)
                    )
                    .build()
            )
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            .build()
        analysis.setAnalyzer(analysisExecutor, analyzer)

        val analysisAllowed = !useNight || (ext != null &&
            runCatching { ext.isImageAnalysisSupported(base, ExtensionMode.NIGHT) }.getOrDefault(false))

        val main: UseCase = if (cfg.mode == CaptureMode.PHOTO) {
            ImageCapture.Builder()
                .setCaptureMode(ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY)
                .setResolutionSelector(
                    ResolutionSelector.Builder()
                        .setAspectRatioStrategy(aspectStrategy)
                        .setResolutionStrategy(ResolutionStrategy.HIGHEST_AVAILABLE_STRATEGY)
                        .build()
                )
                .setFlashMode(if (cfg.flashOn) ImageCapture.FLASH_MODE_ON else ImageCapture.FLASH_MODE_OFF)
                .build()
                .also { imageCapture = it }
        } else {
            val q = if (cfg.quality == VideoQuality.UHD) Quality.UHD else Quality.FHD
            val recorder = Recorder.Builder()
                .setQualitySelector(QualitySelector.from(q, FallbackStrategy.lowerQualityOrHigherThan(Quality.FHD)))
                .build()
            VideoCapture.Builder(recorder)
                .setTargetFrameRate(Range(cfg.fps, cfg.fps))
                .build()
                .also { videoCapture = it }
        }

        var analysisActive = analysisAllowed
        val cam = try {
            if (analysisAllowed) p.bindToLifecycle(owner, selector, preview, main, analysis)
            else p.bindToLifecycle(owner, selector, preview, main)
        } catch (e: Exception) {
            // Ba'zi rejimlarda (masalan 4K 60) uchta oqim birga ishlamasligi mumkin
            analysisActive = false
            p.unbindAll()
            p.bindToLifecycle(owner, selector, preview, main)
        }
        camera = cam

        // ---- Qurilma imkoniyatlari ----
        val c2 = Camera2CameraInfo.from(cam.cameraInfo)
        val ois = c2.getCameraCharacteristic(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION)
        oisSupported = ois?.contains(CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON) == true
        val eis = c2.getCameraCharacteristic(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES)
        eisSupported = eis?.contains(CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_ON) == true
        eisOn = cfg.mode == CaptureMode.VIDEO && cfg.stabilization && eisSupported

        val ranges = c2.getCameraCharacteristic(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
            ?.toList() ?: emptyList()
        fpsRange = if (cfg.mode == CaptureMode.VIDEO) {
            ranges.firstOrNull { it.lower == cfg.fps && it.upper == cfg.fps }
                ?: ranges.filter { it.upper == cfg.fps }.maxByOrNull { it.lower }
        } else {
            // Rasm uchun: yuqori 30, pastki chegara ~15 (shutter 1/15 s gacha)
            ranges.filter { it.upper == 30 }.minByOrNull { abs(it.lower - 15) }
        }
        frameDurationNs = 1_000_000_000L / (fpsRange?.upper ?: 30)

        val nrModes = c2.getCameraCharacteristic(CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES)
        val wantHq = cfg.mode == CaptureMode.PHOTO || cfg.fps <= 30
        nrMode = when {
            nrModes == null -> null
            wantHq && nrModes.contains(CameraMetadata.NOISE_REDUCTION_MODE_HIGH_QUALITY) ->
                CameraMetadata.NOISE_REDUCTION_MODE_HIGH_QUALITY
            nrModes.contains(CameraMetadata.NOISE_REDUCTION_MODE_FAST) -> CameraMetadata.NOISE_REDUCTION_MODE_FAST
            else -> null
        }

        applyOptions()

        return Info(
            nightExtensionActive = useNight,
            nightExtensionAvailable = nightAvailable,
            eisSupported = eisSupported,
            oisSupported = oisSupported,
            analysisActive = analysisActive,
            fps = cfg.fps
        )
    }

    fun sensorCaps(): LowLightController.Caps {
        val cam = camera ?: return LowLightController.Caps()
        val c2 = Camera2CameraInfo.from(cam.cameraInfo)
        val iso = c2.getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
        val exp = c2.getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
        val capsArr = c2.getCameraCharacteristic(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)
        val manual = !nightActive &&
            capsArr?.contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR) == true
        val es = cam.cameraInfo.exposureState
        return LowLightController.Caps(
            isoMin = iso?.lower ?: 50,
            isoMax = iso?.upper ?: 3200,
            expMinNs = exp?.lower ?: 100_000L,
            expMaxNs = exp?.upper ?: 200_000_000L,
            aeCompMin = if (es.isExposureCompensationSupported) es.exposureCompensationRange.lower else 0,
            aeCompMax = if (es.isExposureCompensationSupported) es.exposureCompensationRange.upper else 0,
            hasFlash = cam.cameraInfo.hasFlashUnit(),
            manualSupported = manual
        )
    }

    /** Barcha Camera2 parametrlarini bitta so'rovda qayta yuboradi. */
    @Synchronized
    fun applyOptions() {
        val cam = camera ?: return
        if (nightActive) return  // Night extension o'z parametrlarini boshqaradi
        val b = CaptureRequestOptions.Builder()
        fpsRange?.let { b.setCaptureRequestOption(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, it) }
        nrMode?.let { b.setCaptureRequestOption(CaptureRequest.NOISE_REDUCTION_MODE, it) }
        if (oisSupported) {
            // OIS doim yoqiq: sifatni buzmaydi va kadrni qirqmaydi
            b.setCaptureRequestOption(
                CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE,
                CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON
            )
        }
        if (eisSupported) {
            b.setCaptureRequestOption(
                CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
                if (eisOn) CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_ON
                else CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF
            )
        }
        val iso = manualIso
        val exp = manualExpNs
        if (iso != null && exp != null) {
            b.setCaptureRequestOption(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF)
            b.setCaptureRequestOption(CaptureRequest.SENSOR_SENSITIVITY, iso)
            b.setCaptureRequestOption(CaptureRequest.SENSOR_EXPOSURE_TIME, exp)
            b.setCaptureRequestOption(CaptureRequest.SENSOR_FRAME_DURATION, max(exp, frameDurationNs))
        } else if (aeAwbLocked) {
            b.setCaptureRequestOption(CaptureRequest.CONTROL_AE_LOCK, true)
        }
        if (aeAwbLocked) {
            b.setCaptureRequestOption(CaptureRequest.CONTROL_AWB_LOCK, true)
        }
        Camera2CameraControl.from(cam.cameraControl).setCaptureRequestOptions(b.build())
    }

    fun setTorch(on: Boolean) {
        camera?.cameraControl?.enableTorch(on)
    }

    fun setAeCompensation(index: Int) {
        camera?.cameraControl?.setExposureCompensationIndex(index)
    }

    fun setZoom(ratio: Float) {
        camera?.cameraControl?.setZoomRatio(ratio)
    }

    fun setFlash(on: Boolean) {
        imageCapture?.flashMode = if (on) ImageCapture.FLASH_MODE_ON else ImageCapture.FLASH_MODE_OFF
    }

    fun setTargetRotation(rotation: Int) {
        imageCapture?.targetRotation = rotation
        videoCapture?.targetRotation = rotation
    }

    fun focusAt(point: MeteringPoint, withAe: Boolean): ListenableFuture<FocusMeteringResult>? {
        val flags = if (withAe) FocusMeteringAction.FLAG_AF or FocusMeteringAction.FLAG_AE
        else FocusMeteringAction.FLAG_AF
        val action = FocusMeteringAction.Builder(point, flags)
            .setAutoCancelDuration(3, TimeUnit.SECONDS)
            .build()
        return camera?.cameraControl?.startFocusAndMetering(action)
    }

    fun zoomRange(): Pair<Float, Float> {
        val z = camera?.cameraInfo?.zoomState?.value
        return (z?.minZoomRatio ?: 1f) to (z?.maxZoomRatio ?: 1f)
    }

    fun shutdown() {
        analysisExecutor.shutdown()
    }
}
