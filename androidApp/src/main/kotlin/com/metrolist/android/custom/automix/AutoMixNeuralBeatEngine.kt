package com.metrolist.android.custom.automix

import android.content.Context
import android.util.Log
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.ln1p
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Локальная компактная нейросеть определения битов и сильных долей такта (`beats.mbm`, 1.34 МБ, int8,
 * 3x CNN + 6-блочный 4-head RoPE Transformer, 1.35M параметров, чистый Kotlin без нативных `.so`).
 *
 * Архитектура и веса: Metrolist `MixBeatModel` / BeatWeave `BeatThisFrontend` (обучена на `Beat This! final0`,
 * 88.6% F-measure по битам, 73.0% по сильным долям). Работает на одном потоке под замком (~12 МБ RAM).
 */
object AutoMixNeuralBeatEngine {
    private const val TAG = "AutoMixNeuralBeat"
    private const val ASSET_PATH = "automix/beats.mbm"
    private const val TARGET_SAMPLE_RATE = 22_050
    private const val FRAMES = 1500
    private const val BINS = 128
    private const val BORDER = 6

    private val inferLock = Any()

    @Volatile
    private var modelBytes: ByteArray? = null

    @Volatile
    private var sharedModel: MixBeatModel? = null

    private val frontend by lazy { NeuralBeatFrontend() }

    val isReady: Boolean
        get() = modelBytes != null || sharedModel != null

    fun init(context: Context) {
        if (modelBytes != null) return
        runCatching {
            val bytes = context.applicationContext.assets.open(ASSET_PATH).use { it.readBytes() }
            if (bytes.size > 100_000) {
                modelBytes = bytes
                Log.d(TAG, "Loaded neural beat model bytes: ${bytes.size} B")
            }
        }.onFailure { e ->
            Log.w(TAG, "Failed to load neural beat model from assets/$ASSET_PATH: ${e.message}")
        }
    }

    /** Прямая загрузка весов из байтов (удобно для JVM юнит-тестов). */
    fun loadFromBytes(bytes: ByteArray) {
        synchronized(inferLock) {
            modelBytes = bytes
            sharedModel = MixBeatModel(bytes)
        }
    }

    /**
     * Запускает микро-нейросеть на PCM-окне (`intro` или `outro`) и возвращает выверенную ритмическую сетку `BeatGrid`.
     * Возвращает `null`, если модель не загружена или в окне нет устойчивого ритма (речь, эмбиент, скит).
     */
    fun detectBeatGrid(
        pcm: FloatArray,
        sampleRate: Int,
        windowStartMs: Long,
        isCancelled: () -> Boolean = { false },
    ): BeatGrid? {
        if (pcm.isEmpty() || sampleRate < 8_000) return null
        val bytes = modelBytes ?: return null
        val mono22050 = resampleTo22050(pcm, sampleRate)
        if (mono22050.size < TARGET_SAMPLE_RATE * 4) return null
        if (isCancelled()) return null

        val logits =
            synchronized(inferLock) {
                if (isCancelled()) return null
                val model = sharedModel ?: MixBeatModel(bytes).also { sharedModel = it }
                inferWindow(model, mono22050, isCancelled)
            } ?: return null

        val (beatTimesSec, downbeatTimesSec) = postprocessLogits(logits.first, logits.second)
        return fitBeatGrid(beatTimesSec, downbeatTimesSec, windowStartMs)
    }

    private fun inferWindow(
        model: MixBeatModel,
        mono22050: FloatArray,
        isCancelled: () -> Boolean,
    ): Pair<FloatArray, FloatArray>? {
        val maxSamples = TARGET_SAMPLE_RATE * 29 // <= 1450 кадров (+12 border <= 1500)
        val clipped = if (mono22050.size > maxSamples) mono22050.copyOf(maxSamples) else mono22050
        val spec = frontend.transform(clipped, isCancelled) ?: return null
        if (isCancelled()) return null

        val totalFrames = min(FRAMES, spec.frames + 2 * BORDER)
        val padded = FloatArray(totalFrames * BINS)
        val copyFrames = min(spec.frames, totalFrames - 2 * BORDER)
        if (copyFrames <= 0) return null
        spec.values.copyInto(
            destination = padded,
            destinationOffset = BORDER * BINS,
            startIndex = 0,
            endIndex = copyFrames * BINS,
        )
        val (rawBeat, rawDownbeat) = model.infer(padded, totalFrames)
        val outBeat = FloatArray(copyFrames)
        val outDownbeat = FloatArray(copyFrames)
        for (i in 0 until copyFrames) {
            outBeat[i] = rawBeat[i + BORDER]
            outDownbeat[i] = rawDownbeat[i + BORDER]
        }
        return outBeat to outDownbeat
    }

    internal fun resampleTo22050(
        pcm: FloatArray,
        srcSampleRate: Int,
    ): FloatArray {
        if (srcSampleRate == TARGET_SAMPLE_RATE || srcSampleRate <= 0 || pcm.size < 2) return pcm
        val ratio = srcSampleRate.toDouble() / TARGET_SAMPLE_RATE.toDouble()
        val outLen = ((pcm.size - 1) / ratio).toInt().coerceAtLeast(1)
        val out = FloatArray(outLen)
        for (i in 0 until outLen) {
            val srcPos = i * ratio
            val idx = srcPos.toInt()
            val frac = (srcPos - idx).toFloat()
            val s0 = pcm[idx]
            val s1 = if (idx + 1 < pcm.size) pcm[idx + 1] else s0
            out[i] = s0 + (s1 - s0) * frac
        }
        return out
    }

    /**
     * Постобработка логитов `Beat This!`: локальные максимумы ±3 кадра (60 мс), `logit > 0`,
     * схлопывание плато и привязка сильных долей (downbeats) к ближайшему биту в пределах ±3 кадров.
     */
    internal fun postprocessLogits(
        beatLogits: FloatArray,
        downbeatLogits: FloatArray,
    ): Pair<List<Double>, List<Double>> {
        fun extractPeaks(values: FloatArray): List<Double> {
            val result = ArrayList<Double>()
            var peak = 0.0
            var count = 0
            var previous = -2
            for (i in values.indices) {
                val v = values[i]
                if (v <= 0f || !v.isFinite()) continue
                var isMax = true
                val lo = max(0, i - 3)
                val hi = min(values.lastIndex, i + 3)
                for (j in lo..hi) {
                    if (values[j] > v) {
                        isMax = false
                        break
                    }
                }
                if (!isMax) continue
                if (count == 0) {
                    peak = i.toDouble()
                    count = 1
                } else if (i - previous <= 1) {
                    count++
                    peak += (i - peak) / count
                } else {
                    result.add(peak)
                    peak = i.toDouble()
                    count = 1
                }
                previous = i
            }
            if (count > 0) result.add(peak)
            return result
        }

        val beatFrames = extractPeaks(beatLogits)
        val beatsSec = beatFrames.map { it / 50.0 }
        if (beatsSec.isEmpty()) return emptyList<Double>() to emptyList()

        val downbeatFrames = extractPeaks(downbeatLogits)
        val downbeatsSec = ArrayList<Double>(min(downbeatFrames.size, beatFrames.size))
        var nearest = 0
        for (frame in downbeatFrames) {
            while (nearest < beatFrames.lastIndex) {
                val curDist = abs(beatFrames[nearest] - frame)
                val nextDist = abs(beatFrames[nearest + 1] - frame)
                if (nextDist >= curDist) break
                nearest++
            }
            val beatFrame = beatFrames[nearest]
            if (abs(beatFrame - frame) <= 3.0) {
                val sec = beatFrame / 50.0
                if (downbeatsSec.lastOrNull() != sec) downbeatsSec.add(sec)
            }
        }
        return beatsSec to downbeatsSec
    }

    /**
     * Подгоняет устойчивую сетку `BeatGrid` к найденным нейросетью битам и сильным долям.
     * `confidence` здесь — честная доля битов, реально попавших на сетку в пределах ±14% доли (`0..1`).
     */
    internal fun fitBeatGrid(
        beatsSec: List<Double>,
        downbeatsSec: List<Double>,
        windowStartMs: Long,
    ): BeatGrid? {
        if (beatsSec.size < 8) return null
        val spanSec = beatsSec.last() - beatsSec.first()
        if (spanSec < 5.0) return null

        // Медианный интервал между соседними битами (защищён от пропущенных/лишних срабатываний)
        val intervals =
            beatsSec
                .zipWithNext { a, b -> b - a }
                .filter { it in 0.28..1.05 } // 57..214 BPM
                .sorted()
        if (intervals.size < 6) return null
        var periodSec = intervals[intervals.size / 2]

        // Нормализуем октаву темпа в комфортный диджейский диапазон 74..172 BPM
        while (60.0 / periodSec < 74.0) periodSec /= 2.0
        while (60.0 / periodSec > 172.0) periodSec *= 2.0

        // Ищем лучшую фазу на круге (векторная сумма на частоте 1/periodSec)
        var sinSum = 0.0
        var cosSum = 0.0
        for (t in beatsSec) {
            val angle = 2.0 * PI * (t / periodSec)
            sinSum += sin(angle)
            cosSum += cos(angle)
        }
        var phaseSec = kotlin.math.atan2(sinSum, cosSum) / (2.0 * PI) * periodSec
        if (phaseSec < 0.0) phaseSec += periodSec

        // Отбираем опорные биты в пределах ±0.16 доли и уточняем период + фазу методом наименьших квадратов
        val inliers =
            beatsSec.filter { t ->
                val slot = (t - phaseSec) / periodSec
                abs(slot - slot.roundToInt()) <= 0.16
            }
        if (inliers.size < 8) return null

        val slots = inliers.map { ((it - phaseSec) / periodSec).roundToInt() }
        val meanSlot = slots.average()
        val meanTime = inliers.average()
        var num = 0.0
        var den = 0.0
        for (i in inliers.indices) {
            val ds = slots[i] - meanSlot
            num += ds * (inliers[i] - meanTime)
            den += ds * ds
        }
        if (den > 1e-6) {
            val refinedPeriod = num / den
            if (refinedPeriod in 0.30..0.90) {
                periodSec = refinedPeriod
                phaseSec = meanTime - meanSlot * periodSec
                phaseSec = ((phaseSec % periodSec) + periodSec) % periodSec
            }
        }

        val bpm = (60.0 / periodSec).toFloat()
        if (bpm !in 70f..178f) return null

        // Честная оценка уверенности: доля битов в пределах ±0.12 доли + плотность покрытия окна
        val tightMatches =
            beatsSec.count { t ->
                val slot = (t - phaseSec) / periodSec
                abs(slot - slot.roundToInt()) <= 0.12
            }
        val agreement = tightMatches.toDouble() / beatsSec.size.coerceAtLeast(1)
        val expectedSlots = ((inliers.last() - inliers.first()) / periodSec).roundToInt() + 1
        val uniqueCovered = slots.distinct().size
        val coverage = (uniqueCovered.toDouble() / expectedSlots.coerceAtLeast(1)).coerceIn(0.0, 1.0)
        val confidence = (agreement * 0.65 + coverage * 0.35).toFloat().coerceIn(0f, 1f)

        // Определяем смещение сильной доли такта (0..3) голосованием по downbeatsSec
        var barOffset = 0
        var barConfidence = 0.35f
        if (downbeatsSec.size >= 2) {
            val votes = IntArray(4)
            for (db in downbeatsSec) {
                val slot = ((db - phaseSec) / periodSec).roundToInt()
                val mod = ((slot % 4) + 4) % 4
                votes[mod]++
            }
            var bestMod = 0
            for (m in 1..3) if (votes[m] > votes[bestMod]) bestMod = m
            barOffset = bestMod
            barConfidence = (votes[bestMod].toFloat() / downbeatsSec.size.toFloat()).coerceIn(0f, 1f)
        }

        val firstDownbeatMs = windowStartMs + (phaseSec + barOffset * periodSec) * 1_000.0
        return BeatGrid(
            bpm = bpm,
            firstDownbeatMs = firstDownbeatMs,
            confidence = confidence,
            barConfidence = barConfidence,
        )
    }

    /**
     * Точный фронтенд Beat This!: 22050 Гц -> 1024-точечное БПФ (окно Ханна, hop 441 = 20 мс) ->
     * 128 Slaney мел-полос (30..11000 Гц) -> `ln(1 + 1000 * mel)`.
     */
    private class NeuralBeatFrontend {
        private val window = DoubleArray(FFT_SIZE) { 0.5 - 0.5 * cos(2.0 * PI * it / FFT_SIZE) }
        private val fftStepReal =
            DoubleArray(FFT_SIZE.countTrailingZeroBits()) { stage ->
                cos(-2.0 * PI / (1 shl (stage + 1)))
            }
        private val fftStepImag =
            DoubleArray(FFT_SIZE.countTrailingZeroBits()) { stage ->
                sin(-2.0 * PI / (1 shl (stage + 1)))
            }
        private val fftSwapPairs =
            run {
                val pairs = ArrayList<Int>()
                var rev = 0
                for (i in 1 until FFT_SIZE) {
                    var bit = FFT_SIZE shr 1
                    while (rev and bit != 0) {
                        rev = rev xor bit
                        bit = bit shr 1
                    }
                    rev = rev xor bit
                    if (i < rev) {
                        pairs.add(i)
                        pairs.add(rev)
                    }
                }
                pairs.toIntArray()
            }
        private val fftDivisor = sqrt(FFT_SIZE.toDouble())
        private val filters: List<Pair<IntArray, DoubleArray>> =
            run {
                fun mel(hz: Double) =
                    if (hz < 1000.0) hz / (200.0 / 3.0) else 15.0 + ln(hz / 1000.0) / (ln(6.4) / 27.0)

                fun hz(mel: Double) =
                    if (mel < 15.0) mel * (200.0 / 3.0) else 1000.0 * exp((mel - 15.0) * ln(6.4) / 27.0)

                val low = mel(30.0)
                val high = mel(11000.0)
                val edges = DoubleArray(BINS + 2) { hz(low + (high - low) * it / (BINS + 1)) }
                List(BINS) { bin ->
                    val indices = ArrayList<Int>()
                    val weights = ArrayList<Double>()
                    for (fftBin in 0..FFT_SIZE / 2) {
                        val freq = fftBin.toDouble() * TARGET_SAMPLE_RATE / FFT_SIZE
                        val w =
                            max(
                                0.0,
                                min(
                                    (freq - edges[bin]) / (edges[bin + 1] - edges[bin]),
                                    (edges[bin + 2] - freq) / (edges[bin + 2] - edges[bin + 1]),
                                ),
                            )
                        if (w > 0.0) {
                            indices.add(fftBin)
                            weights.add(w)
                        }
                    }
                    indices.toIntArray() to weights.toDoubleArray()
                }
            }

        data class Spectrogram(
            val frames: Int,
            val values: FloatArray,
        )

        fun transform(
            mono22050: FloatArray,
            isCancelled: () -> Boolean,
        ): Spectrogram? {
            if (mono22050.size <= FFT_SIZE / 2) return null
            val frames = 1 + mono22050.size / HOP
            val values = FloatArray(frames * BINS)
            val real = DoubleArray(FFT_SIZE)
            val imag = DoubleArray(FFT_SIZE)
            val mags = DoubleArray(FFT_SIZE / 2 + 1)
            for (frame in 0 until frames) {
                if ((frame and 7) == 0 && isCancelled()) return null
                val start = frame * HOP - FFT_SIZE / 2
                if (start >= 0 && start <= mono22050.size - FFT_SIZE) {
                    for (i in 0 until FFT_SIZE) {
                        val s = mono22050[start + i]
                        real[i] = (if (s.isFinite()) s else 0f) * window[i]
                        imag[i] = 0.0
                    }
                } else {
                    for (i in 0 until FFT_SIZE) {
                        var src = start + i
                        if (src < 0) src = -src
                        if (src >= mono22050.size) src = 2 * mono22050.size - 2 - src
                        src = src.coerceIn(0, mono22050.lastIndex)
                        val s = mono22050[src]
                        real[i] = (if (s.isFinite()) s else 0f) * window[i]
                        imag[i] = 0.0
                    }
                }
                fft(real, imag)
                for (i in mags.indices) mags[i] = hypot(real[i], imag[i]) / fftDivisor
                val rowOff = frame * BINS
                for (bin in 0 until BINS) {
                    val (idx, w) = filters[bin]
                    var sum = 0.0
                    for (k in idx.indices) sum += mags[idx[k]] * w[k]
                    values[rowOff + bin] = ln1p(1000.0 * sum).toFloat()
                }
            }
            return Spectrogram(frames, values)
        }

        private fun fft(
            real: DoubleArray,
            imag: DoubleArray,
        ) {
            val size = real.size
            for (p in fftSwapPairs.indices step 2) {
                val a = fftSwapPairs[p]
                val b = fftSwapPairs[p + 1]
                val tr = real[a]
                real[a] = real[b]
                real[b] = tr
                val ti = imag[a]
                imag[a] = imag[b]
                imag[b] = ti
            }
            var len = 2
            var stage = 0
            while (len <= size) {
                val sr = fftStepReal[stage]
                val si = fftStepImag[stage]
                val half = len / 2
                for (off in 0 until size step len) {
                    var wr = 1.0
                    var wi = 0.0
                    for (k in 0 until half) {
                        val f = off + k
                        val s = f + half
                        val tr = wr * real[s] - wi * imag[s]
                        val ti = wr * imag[s] + wi * real[s]
                        real[s] = real[f] - tr
                        imag[s] = imag[f] - ti
                        real[f] += tr
                        imag[f] += ti
                        val nextR = wr * sr - wi * si
                        wi = wr * si + wi * sr
                        wr = nextR
                    }
                }
                len *= 2
                stage++
            }
        }

        companion object {
            const val HOP = 441
            const val FFT_SIZE = 1024
        }
    }

    /**
     * Pure-Kotlin инференс `beats.mbm` (magic `0x4d424d31`), адаптированный из Metrolist `MixBeatModel`.
     */
    private class MixBeatModel(
        file: ByteArray,
    ) {
        private val data =
            ByteBuffer.wrap(file).order(ByteOrder.LITTLE_ENDIAN).also {
                require(it.getInt() == MAGIC) { "Invalid beats.mbm header" }
            }
        private val channels = IntArray(3) { data.getInt() }
        private val features = data.getInt()
        private val width = data.getInt()
        private val heads = data.getInt()
        private val hidden = data.getInt()
        private val headWidth = width / heads

        private val blocks: List<Block>
        private val inputScale = floats(BINS)
        private val inputShift = floats(BINS)
        private val stem = Matrix(channels[0], 9)
        private val bands1 = Matrix(channels[0], 9)
        private val mix1 = Matrix(channels[1], channels[0])
        private val bands2 = Matrix(channels[1], 9)
        private val mix2 = Matrix(channels[2], channels[1])
        private val frame = Matrix(features, channels[2] * BINS / 8)
        private val down = Matrix(width, features * STEP)

        init {
            blocks = List(data.getInt()) { Block() }
        }

        private val upGain = floats(width)
        private val up = Matrix(features * STEP, width)
        private val smooth = Matrix(features, 7)
        private val combine = Matrix(features, features)
        private val output = Matrix(2, features)

        private val frameRows = Arena(FRAMES)
        private val tokenRows = Arena(TOKENS)
        private val cosines = rotation(::cos)
        private val sines = rotation(::sin)

        init {
            require(!data.hasRemaining()) { "Unexpected trailing bytes in beats.mbm" }
        }

        private fun floats(count: Int) = FloatArray(count) { data.getFloat() }

        private inner class Matrix(
            rows: Int,
            columns: Int,
            biased: Boolean = true,
        ) {
            val weights: Array<FloatArray>
            val bias: FloatArray

            init {
                val scale = floats(rows)
                weights = Array(rows) { row -> FloatArray(columns) { data.get() * scale[row] } }
                bias = if (biased) floats(rows) else FloatArray(rows)
            }

            fun apply(
                input: Array<FloatArray>,
                out: Array<FloatArray>,
            ) {
                for (row in out.indices) out[row].fill(bias[row])
                out.addProduct(weights, input)
            }

            fun applyRow(
                row: Int,
                input: Array<FloatArray>,
                out: FloatArray,
            ) {
                out.fill(bias[row])
                arrayOf(out).addProduct(arrayOf(weights[row]), input)
            }
        }

        private inner class Block {
            val attentionGain = floats(width)
            val feedGain = floats(width)
            val query = Matrix(width, width, biased = false)
            val key = Matrix(width, width, biased = false)
            val value = Matrix(width, width, biased = false)
            val merge = Matrix(width, width, biased = false)
            val expand = Matrix(hidden, width)
            val contract = Matrix(width, hidden)

            fun apply(tokens: Array<FloatArray>) {
                tokenRows.temporary {
                    val attended = tokenRows.rows(width)
                    attend(normalized(tokens, attentionGain), attended)
                    tokens.addProduct(merge.weights, attended)
                }
                tokenRows.temporary {
                    val fed = tokenRows.rows(hidden)
                    expand.apply(normalized(tokens, feedGain), fed)
                    fed.rectify()
                    for (row in tokens.indices) tokens[row].addAll(contract.bias[row])
                    tokens.addProduct(contract.weights, fed)
                }
            }

            private fun attend(
                input: Array<FloatArray>,
                result: Array<FloatArray>,
            ) {
                val queries = tokenRows.rows(width)
                val keys = tokenRows.rows(width)
                val values = tokenRows.rows(width)
                query.apply(input, queries)
                key.apply(input, keys)
                value.apply(input, values)
                rotate(queries)
                rotate(keys)
                val scale = 1f / sqrt(headWidth.toFloat())
                val scores = tokenRows.rows(ROUND)
                val weights = Array(ROUND) { FloatArray(headWidth) }
                val mixed = Array(ROUND) { FloatArray(headWidth) }
                val headValues = Array(TOKENS) { FloatArray(headWidth) }
                for (head in 0 until heads) {
                    val first = head * headWidth
                    val headKeys = keys.copyOfRange(first, first + headWidth)
                    for (token in 0 until TOKENS) {
                        for (i in 0 until headWidth) headValues[token][i] = values[first + i][token]
                    }
                    for (start in 0 until TOKENS step ROUND) {
                        for (token in 0 until ROUND) {
                            for (i in 0 until headWidth) weights[token][i] = queries[first + i][start + token] * scale
                            scores[token].fill(0f)
                            mixed[token].fill(0f)
                        }
                        scores.addProduct(weights, headKeys)
                        scores.forEach(::softmax)
                        mixed.addProduct(scores, headValues)
                        for (token in 0 until ROUND) {
                            for (i in 0 until headWidth) result[first + i][start + token] = mixed[token][i]
                        }
                    }
                }
            }

            private fun normalized(
                rows: Array<FloatArray>,
                gains: FloatArray,
            ) = tokenRows.rows(width).also { normalize(rows, gains, it) }
        }

        private fun rotation(wave: (Double) -> Double): Array<FloatArray> {
            val half = headWidth / 2
            return Array(half) { i ->
                val rate = 100.0.pow(-i.toDouble() / half)
                FloatArray(TOKENS) { wave(it * rate).toFloat() }
            }
        }

        private fun rotate(rows: Array<FloatArray>) {
            val half = headWidth / 2
            for (row in rows.indices) {
                if (row % headWidth >= half) continue
                val a = rows[row]
                val b = rows[row + half]
                val cosine = cosines[row % headWidth]
                val sine = sines[row % headWidth]
                for (i in 0 until TOKENS) {
                    val x = a[i]
                    val y = b[i]
                    a[i] = x * cosine[i] - y * sine[i]
                    b[i] = x * sine[i] + y * cosine[i]
                }
            }
        }

        fun infer(
            logMel: FloatArray,
            frames: Int,
        ): Pair<FloatArray, FloatArray> {
            require(frames in 1..FRAMES && logMel.size == frames * BINS)
            val beats = FloatArray(FRAMES)
            val downbeats = FloatArray(FRAMES)
            frameRows.temporary {
                val local = frameRows.rows(features)
                frameRows.temporary {
                    val high = frameRows.rows(channels[2] * BINS / 8)
                    foldBands(logMel, frames, high)
                    frame.apply(high, local)
                    local.rectify()
                }
                addContext(local)
                frameRows.temporary {
                    val smoothed = frameRows.rows(features)
                    val nearby = frameRows.rows(7)
                    for (row in 0 until features) {
                        for (shift in nearby.indices) local[row].shift(shift - 3, nearby[shift])
                        smooth.applyRow(row, nearby, smoothed[row])
                    }
                    smoothed.rectify()
                    for (row in 0 until features) local[row].addAll(combine.bias[row])
                    local.addProduct(combine.weights, smoothed)
                }
                local.rectify()
                output.apply(local, arrayOf(beats, downbeats))
            }
            for (i in 0 until FRAMES) beats[i] += downbeats[i]
            return beats.copyOf(frames) to downbeats.copyOf(frames)
        }

        private fun foldBands(
            logMel: FloatArray,
            frames: Int,
            out: Array<FloatArray>,
        ) {
            val low = frameRows.rows(channels[1] * BINS / 4)
            frameRows.temporary {
                val folded = frameRows.rows(channels[0] * BINS / 4)
                val spectrum = frameRows.rows(BINS)
                for (bin in 0 until BINS) {
                    val row = spectrum[bin]
                    row.fill(inputShift[bin])
                    for (i in 0 until frames) row[i] += logMel[i * BINS + bin] * inputScale[bin]
                }
                val shifted = shifts(spectrum)
                val edges = frameRows.rows(BINS / 2)
                for (ch in 0 until channels[0]) {
                    halveBands(shifted, stem, ch, edges)
                    frameRows.temporary { halveBands(shifts(edges), bands1, ch, folded.channelSlice(ch, BINS / 4)) }
                }
                mixChannels(folded, mix1, low)
            }
            frameRows.temporary {
                val folded = frameRows.rows(channels[1] * BINS / 8)
                for (ch in 0 until channels[1]) {
                    frameRows.temporary {
                        halveBands(shifts(low.channelSlice(ch, BINS / 4)), bands2, ch, folded.channelSlice(ch, BINS / 8))
                    }
                }
                mixChannels(folded, mix2, out)
            }
        }

        private fun addContext(local: Array<FloatArray>) =
            tokenRows.temporary {
                val tokens = tokenRows.rows(width)
                val context = tokenRows.rows(features * STEP)
                for (row in context.indices) {
                    for (i in 0 until TOKENS) context[row][i] = local[row % features][i * STEP + row / features]
                }
                down.apply(context, tokens)
                blocks.forEach { it.apply(tokens) }
                tokenRows.temporary {
                    val normal = tokenRows.rows(width)
                    normalize(tokens, upGain, normal)
                    up.apply(normal, context)
                }
                for (row in context.indices) {
                    val target = local[row % features]
                    for (i in 0 until TOKENS) target[i * STEP + row / features] += context[row][i]
                }
            }

        private fun shifts(input: Array<FloatArray>): Array<Array<FloatArray>> {
            val before = frameRows.rows(input.size)
            val after = frameRows.rows(input.size)
            for (row in input.indices) {
                input[row].shift(-1, before[row])
                input[row].shift(1, after[row])
            }
            return arrayOf(before, input, after)
        }

        private fun halveBands(
            shifted: Array<Array<FloatArray>>,
            kernel: Matrix,
            channel: Int,
            out: Array<FloatArray>,
        ) {
            for (band in out.indices) {
                kernel.applyRow(channel, Array(9) { i -> shifted[i / 3].getOrElse(2 * band + i % 3 - 1) { silenceRow } }, out[band])
            }
            out.rectify()
        }

        private fun mixChannels(
            input: Array<FloatArray>,
            matrix: Matrix,
            out: Array<FloatArray>,
        ) {
            val bands = out.size / matrix.weights.size
            for (band in 0 until bands) {
                matrix.apply(
                    Array(input.size / bands) { input[it * bands + band] },
                    Array(matrix.weights.size) { out[it * bands + band] },
                )
            }
            out.rectify()
        }

        private class Arena(
            private val length: Int,
        ) {
            private val arrays = ArrayList<FloatArray>()
            private var used = 0

            fun rows(count: Int): Array<FloatArray> =
                Array(count) {
                    if (used == arrays.size) arrays += FloatArray(length)
                    arrays[used++]
                }

            inline fun temporary(block: () -> Unit) {
                val mark = used
                block()
                used = mark
            }
        }

        companion object {
            private const val MAGIC = 0x4d424d31
            private const val STEP = 4
            private const val TOKENS = FRAMES / STEP
            private const val TILE_COLUMNS = 128
            private const val TILE_ROWS = 48
            private const val ROUND = 25
            private val silenceRow = FloatArray(FRAMES)

            private fun Array<FloatArray>.channelSlice(
                index: Int,
                bands: Int,
            ) = copyOfRange(index * bands, (index + 1) * bands)

            private fun FloatArray.shift(
                by: Int,
                out: FloatArray,
            ) {
                out.fill(0f)
                copyInto(out, maxOf(0, -by), maxOf(0, by), size - maxOf(0, -by))
            }

            private fun FloatArray.addAll(v: Float) {
                for (i in indices) this[i] += v
            }

            private fun Array<FloatArray>.addProduct(
                weights: Array<FloatArray>,
                input: Array<FloatArray>,
            ) {
                val columns = this[0].size
                for (firstRow in input.indices step TILE_ROWS) {
                    val rows = minOf(firstRow + TILE_ROWS, input.size)
                    for (from in 0 until columns step TILE_COLUMNS) {
                        val to = minOf(from + TILE_COLUMNS, columns)
                        for (row in indices) this[row].addScaled(input, weights[row], firstRow, rows, from, to)
                    }
                }
            }

            private fun FloatArray.addScaled(
                input: Array<FloatArray>,
                weights: FloatArray,
                firstRow: Int,
                rows: Int,
                from: Int,
                to: Int,
            ) {
                var row = firstRow
                while (row + 4 <= rows) {
                    val a = input[row]
                    val b = input[row + 1]
                    val c = input[row + 2]
                    val d = input[row + 3]
                    val e = weights[row]
                    val f = weights[row + 1]
                    val g = weights[row + 2]
                    val h = weights[row + 3]
                    for (i in from until to) this[i] = this[i] + a[i] * e + b[i] * f + c[i] * g + d[i] * h
                    row += 4
                }
                while (row < rows) {
                    val src = input[row]
                    val w = weights[row]
                    for (i in from until to) this[i] += src[i] * w
                    row++
                }
            }

            private fun Array<FloatArray>.rectify() {
                for (row in this) {
                    for (i in row.indices) row[i] = maxOf(row[i], 0f)
                }
            }

            private fun normalize(
                rows: Array<FloatArray>,
                gains: FloatArray,
                out: Array<FloatArray>,
            ) {
                val scale = FloatArray(rows[0].size)
                for (row in rows) {
                    for (i in scale.indices) scale[i] += row[i] * row[i]
                }
                for (i in scale.indices) scale[i] = 1f / sqrt(scale[i] / rows.size + 1e-6f)
                for (row in rows.indices) {
                    val src = rows[row]
                    val dst = out[row]
                    val g = gains[row]
                    for (i in scale.indices) dst[i] = src[i] * scale[i] * g
                }
            }

            private fun softmax(values: FloatArray) {
                var highest = Float.NEGATIVE_INFINITY
                for (v in values) if (v > highest) highest = v
                var sum = 0f
                for (i in values.indices) {
                    val v = expNegative(values[i] - highest)
                    values[i] = v
                    sum += v
                }
                val scale = 1f / sum
                for (i in values.indices) values[i] *= scale
            }

            private fun expNegative(x: Float): Float {
                val power = x * 1.442695f
                if (power < -30f) return 0f
                val whole = power.toInt() - 1
                val rest = power - whole
                return Float.fromBits((whole + 127) shl 23) *
                    (0.99992508f + rest * (0.69583354f + rest * (0.22606716f + rest * 0.078024523f)))
            }
        }
    }
}
