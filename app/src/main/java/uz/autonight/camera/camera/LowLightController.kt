package uz.autonight.camera.camera

import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Qorong'uda avtomatik boshqaruv mantig'i (TZ 5-bo'lim algoritmi).
 *
 * Bosqichlar:
 *  1. Avtomatik AE yoqiq, AE kompensatsiya asta-sekin ijobiy tomonga suriladi.
 *  2. Hali ham qorong'u bo'lsa — qo'lda ekspozitsiya: avval ISO (o'rta qiymatgacha),
 *     so'ng shutter (chegaragacha: rasm 1/15 s, video 1/FPS), keyin ISO maksimumgacha.
 *  3. Hammasi maksimumda va hali qorong'u — fonar (3 s gisterezis bilan).
 *  4. Keskinlik keskin tushsa — qayta fokus (qorong'uda fonar yordamida).
 * Barcha qiymatlar kichik qadamlar bilan o'zgaradi (sakrashsiz).
 */
class LowLightController(private val listener: Listener) {

    interface Listener {
        fun applyAeCompensation(index: Int)
        fun applyManualExposure(iso: Int, exposureNs: Long)
        fun applyAutoExposure()
        fun setTorch(on: Boolean)
        fun requestRefocus(withAssistLight: Boolean)
    }

    data class Caps(
        val isoMin: Int = 50,
        val isoMax: Int = 3200,
        val expMinNs: Long = 100_000L,
        val expMaxNs: Long = 200_000_000L,
        val aeCompMin: Int = 0,
        val aeCompMax: Int = 0,
        val hasFlash: Boolean = false,
        val manualSupported: Boolean = false
    )

    @Volatile var caps = Caps()
    @Volatile var autoTorchEnabled = true
    @Volatile var shutterCapNs = 66_666_666L      // 1/15 s
    @Volatile var paused = false                   // zoom paytida
    @Volatile var userLightOn = false              // foydalanuvchi vspishka/fonarni o'zi yoqqan
    @Volatile var manualAllowed = true

    private var luma = -1f
    private var aeComp = 0
    private var manual = false
    private var iso = 100
    private var exp = 10_000_000L
    private var autoIso = 100
    private var autoExp = 10_000_000L
    private var torchOn = false
    private var torchChangedAt = -HYSTERESIS_MS
    private var manualDarkSince = 0L
    private var torchDarkSince = 0L
    private var brightSince = 0L
    private var lastExpStep = 0L
    private var lastCompStep = 0L
    private var sharpBase = 0f
    private var blurSince = 0L
    private var lastRefocus = 0L

    val nightActive: Boolean get() = aeComp > 0 || manual || torchOn
    val torchActive: Boolean get() = torchOn
    val manualMode: Boolean get() = manual
    val smoothedLuma: Float get() = luma
    val currentIso: Int get() = if (manual) iso else autoIso
    val currentExposureNs: Long get() = if (manual) exp else autoExp

    @Synchronized
    fun reset() {
        luma = -1f
        aeComp = 0
        manual = false
        torchOn = false
        torchChangedAt = -HYSTERESIS_MS
        manualDarkSince = 0
        torchDarkSince = 0
        brightSince = 0
        sharpBase = 0f
        blurSince = 0
    }

    @Synchronized
    fun onCaptureResult(isoValue: Int?, expValue: Long?) {
        if (!manual) {
            if (isoValue != null) autoIso = isoValue
            if (expValue != null) autoExp = expValue
        }
    }

    /** Foydalanuvchi vspishkani (videoda doimiy yorug'lik) yoqdi/o'chirdi. */
    @Synchronized
    fun onUserLight(on: Boolean, now: Long) {
        userLightOn = on
        torchOn = false
        torchChangedAt = now
        if (on) {
            // Ekspozitsiya va fokus vspishka yorug'ligiga moslashsin
            manual = false
            aeComp = 0
            listener.applyAutoExposure()
            listener.applyAeCompensation(0)
        }
    }

    @Synchronized
    fun onFrame(s: FrameStats, now: Long) {
        luma = if (luma < 0f) s.luma else luma * 0.75f + s.luma * 0.25f
        if (!paused) exposureStep(now, s.clipped)
        torchStep(now)
        if (!paused) focusStep(s, now)
    }

    // ---------------- Ekspozitsiya ----------------

    private fun exposureStep(now: Long, clipped: Float) {
        val c = caps
        val tooDark = luma < TARGET_LOW
        val tooBright = luma > TARGET_HIGH || clipped > 0.10f
        val cap = min(shutterCapNs, c.expMaxNs)

        if (manual) {
            if (now - lastExpStep < 120) return
            lastExpStep = now
            val midIso = ISO_COMFORT.coerceIn(c.isoMin, c.isoMax)
            if (tooDark) {
                when {
                    iso < midIso -> iso = min(midIso, (iso * STEP).roundToInt() + 1)
                    exp < cap -> exp = min(cap, (exp * STEP).toLong() + 1)
                    iso < c.isoMax -> iso = min(c.isoMax, (iso * STEP).roundToInt() + 1)
                    else -> return
                }
                listener.applyManualExposure(iso, exp)
            } else if (tooBright) {
                // Juda yorug' bo'lsa tezroq, lekin baribir silliq qaytamiz
                val down = if (luma > 210f) 1.5f else STEP
                val expFloor = min(autoExp, cap)
                when {
                    iso > midIso -> iso = max(midIso, (iso / down).roundToInt())
                    exp > expFloor -> exp = max(expFloor, (exp / down).toLong())
                    iso > autoIso -> iso = max(autoIso, (iso / down).roundToInt())
                    else -> {
                        manual = false
                        listener.applyAutoExposure()
                        return
                    }
                }
                listener.applyManualExposure(iso, exp)
            }
            return
        }

        if (now - lastCompStep < 250) return
        lastCompStep = now
        if (tooDark) {
            if (aeComp < c.aeCompMax) {
                aeComp++
                listener.applyAeCompensation(aeComp)
                manualDarkSince = 0
            } else if (c.manualSupported && manualAllowed && luma < VERY_DARK) {
                if (manualDarkSince == 0L) manualDarkSince = now
                if (now - manualDarkSince > 500) {
                    manualDarkSince = 0
                    manual = true
                    iso = autoIso.coerceIn(c.isoMin, c.isoMax)
                    exp = autoExp.coerceIn(c.expMinNs, max(c.expMinNs, cap))
                    listener.applyManualExposure(iso, exp)
                }
            }
        } else {
            manualDarkSince = 0
            if (tooBright && aeComp > 0) {
                aeComp--
                listener.applyAeCompensation(aeComp)
            }
        }
    }

    // ---------------- Fonar ----------------

    private fun torchStep(now: Long) {
        val c = caps
        if (userLightOn || !c.hasFlash) return
        if (!autoTorchEnabled) {
            if (torchOn) setTorchInternal(false, now)
            return
        }
        if (!torchOn) {
            val cap = min(shutterCapNs, c.expMaxNs)
            val maxedOut = if (manual) {
                iso >= c.isoMax && exp >= cap
            } else {
                (!c.manualSupported || !manualAllowed) && aeComp >= c.aeCompMax
            }
            if (maxedOut && luma < TORCH_ON_LUMA) {
                if (torchDarkSince == 0L) torchDarkSince = now
                if (now - torchDarkSince > 700 && now - torchChangedAt > HYSTERESIS_MS) {
                    setTorchInternal(true, now)
                }
            } else {
                torchDarkSince = 0
            }
        } else {
            // Fonar yoniq: AE tanlagan ISO×vaqt kichik bo'lsa, atrof yorug' — o'chiramiz
            val exposureIndex = currentIso.toDouble() * (currentExposureNs / 1_000_000.0)
            if (exposureIndex < TORCH_OFF_EXPOSURE_INDEX && luma > TARGET_LOW) {
                if (brightSince == 0L) brightSince = now
                if (now - brightSince > HYSTERESIS_MS && now - torchChangedAt > HYSTERESIS_MS) {
                    setTorchInternal(false, now)
                }
            } else {
                brightSince = 0
            }
        }
    }

    private fun setTorchInternal(on: Boolean, now: Long) {
        torchOn = on
        torchChangedAt = now
        torchDarkSince = 0
        brightSince = 0
        if (on) {
            // AE fonar yorug'ligiga o'zi moslashadi
            manual = false
            aeComp = 0
            listener.applyAutoExposure()
            listener.applyAeCompensation(0)
        }
        listener.setTorch(on)
    }

    // ---------------- Fokus ----------------

    private fun focusStep(s: FrameStats, now: Long) {
        val sh = s.sharpness
        if (sharpBase <= 0f) {
            sharpBase = sh
            return
        }
        // Bazaviy keskinlik: yuqoriga tez, pastga sekin moslashadi
        sharpBase = if (sh > sharpBase) sharpBase * 0.6f + sh * 0.4f else sharpBase * 0.985f + sh * 0.015f
        if (sharpBase > MIN_SHARPNESS && sh < sharpBase * 0.45f) {
            if (blurSince == 0L) blurSince = now
            if (now - blurSince > 350 && now - lastRefocus > 1800) {
                lastRefocus = now
                blurSince = 0
                sharpBase = sh
                val assist = autoTorchEnabled && caps.hasFlash && !torchOn && !userLightOn && luma < ASSIST_LUMA
                listener.requestRefocus(assist)
            }
        } else {
            blurSince = 0
        }
    }

    companion object {
        const val TARGET_LOW = 85f
        const val TARGET_HIGH = 165f
        const val VERY_DARK = 72f
        const val TORCH_ON_LUMA = 60f
        const val ASSIST_LUMA = 45f
        const val TORCH_OFF_EXPOSURE_INDEX = 1500.0  // ISO × millisekund
        const val HYSTERESIS_MS = 3000L
        const val ISO_COMFORT = 1600
        const val STEP = 1.15f
        const val MIN_SHARPNESS = 15f
    }
}
