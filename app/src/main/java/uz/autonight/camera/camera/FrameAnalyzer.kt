package uz.autonight.camera.camera

import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy

/** Bitta kadr o'lchovlari. luma: 0..255, sharpness: Laplacian dispersiyasi. */
data class FrameStats(
    val luma: Float,
    val clipped: Float,
    val dark: Float,
    val sharpness: Float
)

/**
 * Har kadrdan o'rtacha yorqinlik, gistogramma uchlari (juda qorong'u / kuyib ketgan
 * piksellar ulushi) va markaziy hududning keskinligini (Laplacian dispersiyasi) o'lchaydi.
 * Faqat Y (yorqinlik) tekisligi ishlatiladi, shuning uchun juda tez.
 */
class FrameAnalyzer(private val onStats: (FrameStats) -> Unit) : ImageAnalysis.Analyzer {

    override fun analyze(image: ImageProxy) {
        try {
            val plane = image.planes[0]
            val buf = plane.buffer
            val rs = plane.rowStride
            val ps = plane.pixelStride
            val w = image.width
            val h = image.height

            fun px(x: Int, y: Int): Int = buf.get(y * rs + x * ps).toInt() and 0xFF

            // 1) O'rtacha yorqinlik va gistogramma uchlari
            var sum = 0L
            var n = 0
            var clipped = 0
            var dark = 0
            var y = 0
            while (y < h) {
                var x = 0
                while (x < w) {
                    val v = px(x, y)
                    sum += v
                    n++
                    if (v >= 250) clipped++
                    if (v <= 20) dark++
                    x += 8
                }
                y += 8
            }

            // 2) Markaziy hudud keskinligi (Laplacian dispersiyasi)
            val s = 2
            val x0 = maxOf(s, w / 4)
            val y0 = maxOf(s, h / 4)
            val x1 = minOf(w - s, w * 3 / 4)
            val y1 = minOf(h - s, h * 3 / 4)
            var lSum = 0.0
            var lSq = 0.0
            var lN = 0
            var yy = y0
            while (yy < y1) {
                var xx = x0
                while (xx < x1) {
                    val c = px(xx, yy)
                    val lap = (px(xx - s, yy) + px(xx + s, yy) + px(xx, yy - s) + px(xx, yy + s) - 4 * c).toDouble()
                    lSum += lap
                    lSq += lap * lap
                    lN++
                    xx += 4
                }
                yy += 4
            }
            val mean = if (lN > 0) lSum / lN else 0.0
            val variance = if (lN > 0) lSq / lN - mean * mean else 0.0

            if (n > 0) {
                onStats(
                    FrameStats(
                        luma = sum.toFloat() / n,
                        clipped = clipped.toFloat() / n,
                        dark = dark.toFloat() / n,
                        sharpness = variance.toFloat()
                    )
                )
            }
        } catch (_: Throwable) {
            // Bitta kadr xatosi ilovani to'xtatmasligi kerak
        } finally {
            image.close()
        }
    }
}
