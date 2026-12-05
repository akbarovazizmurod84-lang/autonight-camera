package uz.autonight.camera.camera

import android.graphics.Bitmap
import android.graphics.Matrix
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

/**
 * Rasm olingandan keyin yoritishni ko'tarish: CLAHE (Contrast Limited Adaptive
 * Histogram Equalization). Faqat yorqinlik kanaliga qo'llanadi, ranglar
 * nisbati saqlanadi. Tashqi kutubxona (OpenCV) talab qilmaydi.
 */
object ImageEnhancer {

    private fun luma(c: Int): Int {
        val r = (c shr 16) and 0xFF
        val g = (c shr 8) and 0xFF
        val b = c and 0xFF
        return (r * 77 + g * 150 + b * 29) shr 8
    }

    fun meanLuma(src: Bitmap): Float {
        val sw = 128
        val sh = max(1, sw * src.height / max(1, src.width))
        val small = Bitmap.createScaledBitmap(src, sw, sh, true)
        val px = IntArray(sw * sh)
        small.getPixels(px, 0, sw, 0, 0, sw, sh)
        if (small !== src) small.recycle()
        var sum = 0L
        for (c in px) sum += luma(c)
        return sum.toFloat() / px.size
    }

    /** Qorong'u rasmni yoritadi. Yorug' rasm o'zgarmay qaytadi. */
    fun enhance(src: Bitmap): Bitmap {
        val mean = meanLuma(src)
        if (mean >= 115f) return src
        val strength = ((115f - mean) / 75f).coerceIn(0.3f, 1f)
        return clahe(src, strength)
    }

    fun clahe(src: Bitmap, strength: Float, tiles: Int = 8, clipLimit: Float = 3f): Bitmap {
        val w = src.width
        val h = src.height
        val px = IntArray(w * h)
        src.getPixels(px, 0, w, 0, 0, w, h)

        val tw = (w + tiles - 1) / tiles
        val th = (h + tiles - 1) / tiles
        val luts = Array(tiles * tiles) { IntArray(256) }
        val hist = IntArray(256)

        // 1) Har bir plitka uchun cheklangan gistogramma va LUT
        for (ty in 0 until tiles) {
            for (tx in 0 until tiles) {
                hist.fill(0)
                val x0 = tx * tw
                val y0 = ty * th
                val x1 = min(w, x0 + tw)
                val y1 = min(h, y0 + th)
                var count = 0
                var y = y0
                while (y < y1) {
                    val row = y * w
                    var x = x0
                    while (x < x1) {
                        hist[luma(px[row + x])]++
                        count++
                        x += 2
                    }
                    y += 2
                }
                val lut = luts[ty * tiles + tx]
                if (count == 0) {
                    for (i in 0..255) lut[i] = i
                    continue
                }
                val limit = max(1, (clipLimit * count / 256f).toInt())
                var excess = 0
                for (i in 0..255) {
                    if (hist[i] > limit) {
                        excess += hist[i] - limit
                        hist[i] = limit
                    }
                }
                val add = excess / 256
                val rem = excess % 256
                for (i in 0..255) hist[i] += add
                for (i in 0 until rem) hist[i]++
                var cum = 0L
                for (i in 0..255) {
                    cum += hist[i]
                    lut[i] = (cum * 255L / count).toInt().coerceIn(0, 255)
                }
            }
        }

        // 2) Ustun bo'yicha interpolyatsiya koeffitsientlari (tezlik uchun oldindan)
        val txA = IntArray(w)
        val txB = IntArray(w)
        val fxs = FloatArray(w)
        for (x in 0 until w) {
            val gx = x.toFloat() / tw - 0.5f
            val f = floor(gx).toInt()
            txA[x] = f.coerceIn(0, tiles - 1)
            txB[x] = (f + 1).coerceIn(0, tiles - 1)
            fxs[x] = (gx - f).coerceIn(0f, 1f)
        }

        // 3) Bilinear interpolyatsiya bilan qo'llash
        for (y in 0 until h) {
            val gy = y.toFloat() / th - 0.5f
            val fyi = floor(gy).toInt()
            val tyA = fyi.coerceIn(0, tiles - 1)
            val tyB = (fyi + 1).coerceIn(0, tiles - 1)
            val fy = (gy - fyi).coerceIn(0f, 1f)
            val row = y * w
            for (x in 0 until w) {
                val i = row + x
                val c = px[i]
                val r = (c shr 16) and 0xFF
                val g = (c shr 8) and 0xFF
                val b = c and 0xFF
                val l = (r * 77 + g * 150 + b * 29) shr 8
                val fx = fxs[x]
                val v00 = luts[tyA * tiles + txA[x]][l]
                val v01 = luts[tyA * tiles + txB[x]][l]
                val v10 = luts[tyB * tiles + txA[x]][l]
                val v11 = luts[tyB * tiles + txB[x]][l]
                val nl = (1 - fy) * ((1 - fx) * v00 + fx * v01) + fy * ((1 - fx) * v10 + fx * v11)
                val target = l + strength * (nl - l)
                val gain = ((target + 1f) / (l + 1f)).coerceIn(0.5f, 4f)
                val nr = min(255, (r * gain).toInt())
                val ng = min(255, (g * gain).toInt())
                val nb = min(255, (b * gain).toInt())
                px[i] = (0xFF shl 24) or (nr shl 16) or (ng shl 8) or nb
            }
        }

        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        out.setPixels(px, 0, w, 0, 0, w, h)
        return out
    }

    fun rotate(src: Bitmap, degrees: Int): Bitmap {
        if (degrees % 360 == 0) return src
        val m = Matrix().apply { postRotate(degrees.toFloat()) }
        val out = Bitmap.createBitmap(src, 0, 0, src.width, src.height, m, true)
        if (out !== src) src.recycle()
        return out
    }
}
