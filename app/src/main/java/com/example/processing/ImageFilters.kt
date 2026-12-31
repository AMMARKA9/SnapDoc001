package com.example.processing

import com.example.model.EnhanceStrength
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Pure-Kotlin document filters working in place on ARGB pixel arrays.
 * Rows are split across all CPU cores.
 */
object ImageFilters {

    private val cores = Runtime.getRuntime().availableProcessors().coerceIn(1, 8)
    private val pool = Executors.newFixedThreadPool(cores) { task ->
        Thread(task, "snapdoc-filter").apply { isDaemon = true }
    }

    private inline fun parallelRows(height: Int, crossinline block: (Int, Int) -> Unit) {
        val chunk = max(1, (height + cores - 1) / cores)
        val tasks = (0 until height step chunk).map { start ->
            Callable { block(start, min(height, start + chunk)) }
        }
        pool.invokeAll(tasks).forEach { it.get() }
    }

    private fun red(c: Int) = (c shr 16) and 0xFF
    private fun green(c: Int) = (c shr 8) and 0xFF
    private fun blue(c: Int) = c and 0xFF
    private fun luma(c: Int) = (red(c) * 77 + green(c) * 150 + blue(c) * 29) shr 8
    private fun argb(r: Int, g: Int, b: Int) = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
    private fun clamp(v: Float) = if (v <= 0f) 0 else if (v >= 255f) 255 else (v + 0.5f).toInt()

    /** Smooth estimate of the paper colour (R, G, B) on a coarse grid. */
    private class Background(val gw: Int, val gh: Int, val channels: Array<FloatArray>)

    private fun estimateBackground(px: IntArray, w: Int, h: Int): Background {
        val cell = max(12, max(w, h) / 90)
        val gw = max(1, (w + cell - 1) / cell)
        val gh = max(1, (h + cell - 1) / cell)
        val raw = Array(3) { FloatArray(gw * gh) }
        parallelRows(gh) { from, to ->
            val hist = Array(3) { IntArray(256) }
            for (gy in from until to) for (gx in 0 until gw) {
                hist.forEach { it.fill(0) }
                var count = 0
                var y = gy * cell
                while (y < min(h, (gy + 1) * cell)) {
                    var x = gx * cell
                    while (x < min(w, (gx + 1) * cell)) {
                        val c = px[y * w + x]
                        hist[0][red(c)]++; hist[1][green(c)]++; hist[2][blue(c)]++
                        count++
                        x += 2
                    }
                    y += 2
                }
                // 85th percentile: bright enough to skip ink, robust against glare dots
                for (ch in 0 until 3) {
                    var need = max(1, (count * 0.15f).toInt())
                    var v = 255
                    while (v > 0) {
                        need -= hist[ch][v]
                        if (need <= 0) break
                        v--
                    }
                    raw[ch][gy * gw + gx] = v.toFloat()
                }
            }
        }
        fillNonPaperCells(raw, gw, gh)
        // Closing (grow then shrink) covers headings and stamps without shifting shadow gradients
        val smooth = Array(3) { ch -> box(erode(dilate(raw[ch], gw, gh, 2), gw, gh, 2), gw, gh, 1) }
        return Background(gw, gh, smooth)
    }

    /**
     * A cell far darker than the typical paper is a photo or solid block, not a shadow.
     * Its value is replaced from the surrounding paper so the block keeps its real tone.
     */
    private fun fillNonPaperCells(raw: Array<FloatArray>, w: Int, h: Int) {
        val lum = FloatArray(w * h) { raw[0][it] * 0.3f + raw[1][it] * 0.59f + raw[2][it] * 0.11f }
        val sorted = lum.copyOf().also { it.sort() }
        val limit = sorted[(sorted.size * 0.75f).toInt().coerceAtMost(sorted.size - 1)] * 0.42f
        // A cell whose hue differs clearly from the typical paper is printed colour, not paper
        val share = Array(3) { ch ->
            FloatArray(w * h) { raw[ch][it] / max(1f, raw[0][it] + raw[1][it] + raw[2][it]) }
        }
        val typical = FloatArray(3) { ch -> share[ch].copyOf().also { it.sort() }[w * h / 2] }
        val valid = BooleanArray(w * h) { i ->
            lum[i] >= limit && (0..2).all { ch -> abs(share[ch][i] - typical[ch]) < 0.06f }
        }
        dropEnclosedIslands(valid, w, h)
        var pending = valid.count { !it }
        while (pending > 0 && pending < w * h) {
            val before = valid.copyOf()
            for (y in 0 until h) for (x in 0 until w) {
                val i = y * w + x
                if (before[i]) continue
                var n = 0
                val acc = FloatArray(3)
                for (ny in max(0, y - 1)..min(h - 1, y + 1)) for (nx in max(0, x - 1)..min(w - 1, x + 1)) {
                    val j = ny * w + nx
                    if (before[j]) { n++; for (c in 0 until 3) acc[c] += raw[c][j] }
                }
                if (n > 0) {
                    for (c in 0 until 3) raw[c][i] = acc[c] / n
                    valid[i] = true
                    pending--
                }
            }
        }
    }

    /** Small "paper" patches fully surrounded by print are white lettering on a colour block. */
    private fun dropEnclosedIslands(valid: BooleanArray, w: Int, h: Int) {
        val seen = BooleanArray(w * h)
        val queue = IntArray(w * h)
        for (start in 0 until w * h) {
            if (!valid[start] || seen[start]) continue
            var head = 0
            var tail = 0
            var touchesEdge = false
            queue[tail++] = start
            seen[start] = true
            while (head < tail) {
                val i = queue[head++]
                val x = i % w
                val y = i / w
                if (x == 0 || y == 0 || x == w - 1 || y == h - 1) touchesEdge = true
                for (j in intArrayOf(
                    if (x > 0) i - 1 else -1, if (x < w - 1) i + 1 else -1,
                    if (y > 0) i - w else -1, if (y < h - 1) i + w else -1
                )) {
                    if (j >= 0 && valid[j] && !seen[j]) { seen[j] = true; queue[tail++] = j }
                }
            }
            if (!touchesEdge && tail < w * h / 10) {
                for (k in 0 until tail) valid[queue[k]] = false
            }
        }
    }

    private fun dilate(src: FloatArray, w: Int, h: Int, r: Int): FloatArray {
        val tmp = FloatArray(w * h)
        val out = FloatArray(w * h)
        for (y in 0 until h) for (x in 0 until w) {
            var m = 0f
            for (n in max(0, x - r)..min(w - 1, x + r)) m = max(m, src[y * w + n])
            tmp[y * w + x] = m
        }
        for (y in 0 until h) for (x in 0 until w) {
            var m = 0f
            for (n in max(0, y - r)..min(h - 1, y + r)) m = max(m, tmp[n * w + x])
            out[y * w + x] = m
        }
        return out
    }

    private fun erode(src: FloatArray, w: Int, h: Int, r: Int): FloatArray {
        val negated = FloatArray(src.size) { 255f - src[it] }
        val grown = dilate(negated, w, h, r)
        return FloatArray(src.size) { 255f - grown[it] }
    }

    private fun box(src: FloatArray, w: Int, h: Int, r: Int): FloatArray {
        val tmp = FloatArray(w * h)
        val out = FloatArray(w * h)
        for (y in 0 until h) for (x in 0 until w) {
            var s = 0f
            var n = 0
            for (i in max(0, x - r)..min(w - 1, x + r)) { s += src[y * w + i]; n++ }
            tmp[y * w + x] = s / n
        }
        for (y in 0 until h) for (x in 0 until w) {
            var s = 0f
            var n = 0
            for (i in max(0, y - r)..min(h - 1, y + r)) { s += tmp[i * w + x]; n++ }
            out[y * w + x] = s / n
        }
        return out
    }

    /** Divides every pixel by the local paper colour, removing shadows and colour casts. */
    private fun flatten(px: IntArray, w: Int, h: Int, target: Float, blend: Float) {
        val bg = estimateBackground(px, w, h)
        val gw = bg.gw
        val gh = bg.gh
        parallelRows(h) { from, to ->
            val gain = FloatArray(3)
            for (y in from until to) {
                val fy = ((y + 0.5f) * gh / h - 0.5f).coerceIn(0f, gh - 1f)
                val y0 = fy.toInt()
                val y1 = min(gh - 1, y0 + 1)
                val ty = fy - y0
                for (x in 0 until w) {
                    val fx = ((x + 0.5f) * gw / w - 0.5f).coerceIn(0f, gw - 1f)
                    val x0 = fx.toInt()
                    val x1 = min(gw - 1, x0 + 1)
                    val tx = fx - x0
                    for (ch in 0 until 3) {
                        val f = bg.channels[ch]
                        val top = f[y0 * gw + x0] * (1f - tx) + f[y0 * gw + x1] * tx
                        val bottom = f[y1 * gw + x0] * (1f - tx) + f[y1 * gw + x1] * tx
                        val paper = max(48f, top * (1f - ty) + bottom * ty)
                        gain[ch] = 1f - blend + blend * target / paper
                    }
                    val i = y * w + x
                    val c = px[i]
                    px[i] = argb(clamp(red(c) * gain[0]), clamp(green(c) * gain[1]), clamp(blue(c) * gain[2]))
                }
            }
        }
    }

    /** Darkest ink level actually present on the page, so faded prints get a stronger stretch. */
    private fun inkLevel(px: IntArray): Int {
        val hist = IntArray(256)
        val step = max(1, px.size / 200_000)
        var total = 0
        var i = 0
        while (i < px.size) {
            hist[luma(px[i])]++
            total++
            i += step
        }
        var acc = 0
        for (v in 0..255) {
            acc += hist[v]
            if (acc >= total * 0.01f) return v
        }
        return 0
    }

    private fun levels(px: IntArray, w: Int, h: Int, black: Float, white: Float, gamma: Float, saturation: Float) {
        val lut = FloatArray(256) { v ->
            val t = ((v - black) / (white - black)).coerceIn(0f, 1f)
            // S-curve blended by gamma: darkens ink, keeps paper clean
            val s = t * t * (3f - 2f * t)
            (t + (s - t) * gamma) * 255f
        }
        parallelRows(h) { from, to ->
            for (i in from * w until to * w) {
                val c = px[i]
                val l = max(1, luma(c))
                val out = lut[l]
                val k = out / l
                val r = out + (red(c) * k - out) * saturation
                val g = out + (green(c) * k - out) * saturation
                val b = out + (blue(c) * k - out) * saturation
                px[i] = argb(clamp(r), clamp(g), clamp(b))
            }
        }
    }

    /** Edge-gated unsharp mask: sharpens letters and leaves flat paper untouched. */
    private fun sharpen(px: IntArray, w: Int, h: Int, amount: Float, threshold: Float) {
        if (w < 3 || h < 3) return
        val lum = ByteArray(w * h)
        parallelRows(h) { from, to ->
            for (i in from * w until to * w) lum[i] = luma(px[i]).toByte()
        }
        fun at(i: Int) = lum[i].toInt() and 0xFF
        parallelRows(h) { from, to ->
            for (y in max(1, from) until min(h - 1, to)) for (x in 1 until w - 1) {
                val i = y * w + x
                val blur = (at(i - w - 1) + 2 * at(i - w) + at(i - w + 1) +
                    2 * at(i - 1) + 4 * at(i) + 2 * at(i + 1) +
                    at(i + w - 1) + 2 * at(i + w) + at(i + w + 1)) / 16f
                val detail = at(i) - blur
                if (abs(detail) <= threshold) continue
                val boost = (detail * amount).coerceIn(-48f, 48f)
                val c = px[i]
                px[i] = argb(clamp(red(c) + boost), clamp(green(c) + boost), clamp(blue(c) + boost))
            }
        }
    }

    /**
     * Evens out lighting by brightness only, so inks, stamps and coloured paper keep their hue.
     * A mild cast from room lighting is partly removed; strongly coloured paper is left alone.
     */
    private fun flattenKeepingColor(px: IntArray, w: Int, h: Int, target: Float, blend: Float) {
        val bg = estimateBackground(px, w, h)
        val gw = bg.gw
        val gh = bg.gh
        val light = FloatArray(gw * gh) {
            bg.channels[0][it] * 0.3f + bg.channels[1][it] * 0.59f + bg.channels[2][it] * 0.11f
        }
        val paperColor = FloatArray(3) { ch -> bg.channels[ch].copyOf().also { it.sort() }[gw * gh / 2] }
        val neutral = paperColor[0] * 0.3f + paperColor[1] * 0.59f + paperColor[2] * 0.11f
        val spread = max(paperColor[0], max(paperColor[1], paperColor[2])) -
            min(paperColor[0], min(paperColor[1], paperColor[2]))
        val correction = if (spread < 48f) 0.6f else 0f
        val cast = FloatArray(3) { 1f + correction * (neutral / max(1f, paperColor[it]) - 1f) }

        parallelRows(h) { from, to ->
            for (y in from until to) {
                val fy = ((y + 0.5f) * gh / h - 0.5f).coerceIn(0f, gh - 1f)
                val y0 = fy.toInt()
                val y1 = min(gh - 1, y0 + 1)
                val ty = fy - y0
                for (x in 0 until w) {
                    val fx = ((x + 0.5f) * gw / w - 0.5f).coerceIn(0f, gw - 1f)
                    val x0 = fx.toInt()
                    val x1 = min(gw - 1, x0 + 1)
                    val tx = fx - x0
                    val top = light[y0 * gw + x0] * (1f - tx) + light[y0 * gw + x1] * tx
                    val bottom = light[y1 * gw + x0] * (1f - tx) + light[y1 * gw + x1] * tx
                    val local = max(48f, top * (1f - ty) + bottom * ty)
                    val gain = 1f - blend + blend * target / local
                    val i = y * w + x
                    val c = px[i]
                    px[i] = argb(
                        clamp(red(c) * gain * cast[0]),
                        clamp(green(c) * gain * cast[1]),
                        clamp(blue(c) * gain * cast[2])
                    )
                }
            }
        }
    }

    fun naturalEnhance(px: IntArray, w: Int, h: Int, strength: EnhanceStrength) {
        val s = strength.ordinal // 0 light, 1 medium, 2 strong
        flattenKeepingColor(px, w, h, target = 236f, blend = floatArrayOf(0.65f, 0.85f, 1f)[s])
        val black = min(inkLevel(px) * floatArrayOf(0.35f, 0.55f, 0.75f)[s], 80f)
        levels(px, w, h, black, floatArrayOf(253f, 249f, 243f)[s], floatArrayOf(0.15f, 0.3f, 0.45f)[s], 1.0f)
        sharpen(px, w, h, floatArrayOf(0.6f, 0.9f, 1.2f)[s], 3f)
    }

    fun crispWhite(px: IntArray, w: Int, h: Int, strength: EnhanceStrength) {
        val s = strength.ordinal
        flatten(px, w, h, target = 250f, blend = 1f)
        val black = min(inkLevel(px) * floatArrayOf(0.7f, 0.9f, 1f)[s] + 10f, 130f)
        levels(px, w, h, black, floatArrayOf(232f, 222f, 208f)[s], floatArrayOf(0.4f, 0.6f, 0.8f)[s], 1.2f)
        sharpen(px, w, h, floatArrayOf(0.7f, 1.0f, 1.3f)[s], 4f)
    }

    fun grayscale(px: IntArray, w: Int, h: Int) {
        flatten(px, w, h, target = 244f, blend = 0.85f)
        val black = min(inkLevel(px) * 0.7f, 100f)
        levels(px, w, h, black, 246f, 0.4f, 0f)
        sharpen(px, w, h, 0.7f, 3f)
    }

    /** Sauvola adaptive threshold (keeps thin strokes and Arabic dots). */
    fun blackAndWhite(px: IntArray, w: Int, h: Int) {
        flatten(px, w, h, target = 240f, blend = 1f)
        sharpen(px, w, h, 0.6f, 3f)
        val lum = ByteArray(w * h)
        parallelRows(h) { from, to ->
            for (i in from * w until to * w) lum[i] = luma(px[i]).toByte()
        }
        val r = max(8, max(w, h) / 90)
        parallelRows(h) { from, to ->
            val colSum = LongArray(w)
            val colSq = LongArray(w)
            fun addRow(y: Int, sign: Int) {
                for (x in 0 until w) {
                    val v = (lum[y * w + x].toInt() and 0xFF).toLong()
                    colSum[x] += sign * v
                    colSq[x] += sign * v * v
                }
            }
            var top = max(0, from - r)
            var bottom = top
            for (y in from until to) {
                while (bottom < min(h, y + r + 1)) addRow(bottom++, 1)
                while (top < max(0, y - r)) addRow(top++, -1)
                var sum = 0L
                var sq = 0L
                var left = 0
                var right = 0
                for (x in 0 until w) {
                    while (right < min(w, x + r + 1)) { sum += colSum[right]; sq += colSq[right]; right++ }
                    while (left < max(0, x - r)) { sum -= colSum[left]; sq -= colSq[left]; left++ }
                    val n = ((right - left) * (bottom - top)).toFloat()
                    val mean = sum / n
                    val dev = sqrt(max(0f, sq / n - mean * mean))
                    val threshold = mean * (1f + 0.2f * (dev / 128f - 1f))
                    val i = y * w + x
                    val v = lum[i].toInt() and 0xFF
                    // Solid dark areas have no contrast; keep them black
                    val out = if (v < 100) 0 else clamp((v - threshold) * 12f + 128f)
                    px[i] = argb(out, out, out)
                }
            }
        }
    }
}
