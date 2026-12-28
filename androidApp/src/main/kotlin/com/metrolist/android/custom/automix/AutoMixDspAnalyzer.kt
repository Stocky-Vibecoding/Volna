package com.metrolist.android.custom.automix

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import kotlin.math.sqrt

/**
 * Чисто локальный DSP-анализатор окна PCM (моно Float32, 0 внешних ML-библиотек):
 * - определяет реальные границы звука (`audibleStartMs` / `audibleEndMs`) и скачок энергии вступления;
 * - строит огибающую энергии (40 бинов);
 * - извлекает BPM, уверенность и фазу сетки долей/тактов (`BeatGrid`) через двухполосный onset-flux + автокорреляцию;
 * - определяет музыкальную тональность по колесу Камелота (`CamelotKey`) через 12-полутоновый Goertzel-хромограм + Krumhansl-Schmuckler;
 * - извлекает интервалы вокала из LRC-текстов.
 */
object AutoMixDspAnalyzer {
    private const val MIN_WINDOW_SEC = 4.0
    private const val ENERGY_BINS = 40
    private const val SILENCE_THRESHOLD_DB = -36f
    private const val MIN_BPM = 74.0
    private const val MAX_BPM = 172.0
    private const val PREFERRED_LOW_BPM = 92.0
    private const val PREFERRED_HIGH_BPM = 152.0
    private const val ONSET_HOP_MS = 10.0 // 100 Гц поток onset-силы

    // Профили Krumhansl-Schmuckler (мажор и минор) от тоники C..B.
    private val MAJOR_PROFILE = doubleArrayOf(6.35, 2.23, 3.48, 2.33, 4.38, 4.09, 2.52, 5.19, 2.39, 3.66, 2.29, 2.88)
    private val MINOR_PROFILE = doubleArrayOf(6.33, 2.68, 3.52, 5.38, 2.60, 3.53, 2.54, 4.75, 3.98, 2.69, 3.34, 3.17)

    private val LRC_LINE_REGEX = Regex("""\[(\d{1,2}):(\d{2})(?:[.:](\d{1,3}))?](.*)""")
    private val NON_VOCAL_REGEX = Regex("""^[\s♪♫♬•·.\-_~*()\[\]{}!?]+$""")

    fun analyzeWindow(
        pcm: FloatArray,
        sampleRate: Int,
        windowStartMs: Long,
        isIntro: Boolean,
        useNeuralBeatModel: Boolean = true,
    ): WindowAcousticAnalysis? {
        if (sampleRate < 8_000 || pcm.size < (sampleRate * MIN_WINDOW_SEC).toInt()) return null
        val durationMs = ((pcm.size.toDouble() / sampleRate) * 1000.0).roundToLong()
        val windowEndMs = windowStartMs + durationMs

        // 1. Огибающая RMS в кадрах по 50 мс
        val rmsHop = (sampleRate * 0.05).roundToInt().coerceAtLeast(64)
        val rmsFrames = pcm.size / rmsHop
        if (rmsFrames < 10) return null
        val rmsValues = FloatArray(rmsFrames)
        var peakRms = 1e-6f
        var sumSqTotal = 0.0
        for (f in 0 until rmsFrames) {
            val base = f * rmsHop
            var sq = 0.0
            for (i in 0 until rmsHop) {
                val s = pcm[base + i].toDouble()
                sq += s * s
            }
            sumSqTotal += sq
            val rms = sqrt(sq / rmsHop).toFloat()
            rmsValues[f] = rms
            if (rms > peakRms) peakRms = rms
        }
        val overallRms = sqrt(sumSqTotal / pcm.size.coerceAtLeast(1)).toFloat().coerceAtLeast(1e-6f)
        val meanRmsDb = (20.0 * log10(overallRms.toDouble())).toFloat()

        // 2. Реальные границы слышимого звука (отсекаем тишину -36 dB от пика окна)
        val silenceLinear = peakRms * 10.0.pow(SILENCE_THRESHOLD_DB / 20.0).toFloat()
        var firstAudibleFrame = 0
        while (firstAudibleFrame < rmsFrames - 1 && rmsValues[firstAudibleFrame] < silenceLinear) {
            firstAudibleFrame++
        }
        var lastAudibleFrame = rmsFrames - 1
        while (lastAudibleFrame > firstAudibleFrame && rmsValues[lastAudibleFrame] < silenceLinear) {
            lastAudibleFrame--
        }
        val audibleStartMs = windowStartMs + firstAudibleFrame * 50L
        val audibleEndMs = (windowStartMs + (lastAudibleFrame + 1) * 50L).coerceAtMost(windowEndMs)

        // 3. Нормированный профиль энергии (40 бинов)
        val energyProfile = FloatArray(ENERGY_BINS)
        val framesPerBin = rmsFrames.toDouble() / ENERGY_BINS
        for (b in 0 until ENERGY_BINS) {
            val s = (b * framesPerBin).toInt().coerceIn(0, rmsFrames - 1)
            val e = ((b + 1) * framesPerBin).toInt().coerceIn(s + 1, rmsFrames)
            var sum = 0f
            for (k in s until e) sum += rmsValues[k]
            energyProfile[b] = ((sum / (e - s)) / peakRms).coerceIn(0f, 1f)
        }

        // 4. Энергетический якорь: для intro — точка выхода на рабочий уровень бита, для outro — начало спада
        val energyAnchorMs =
            if (isIntro) {
                detectIntroBeatEntryMs(rmsValues, peakRms, windowStartMs, audibleStartMs)
            } else {
                detectOutroFadeStartMs(rmsValues, peakRms, windowStartMs, audibleEndMs)
            }

        // 5. Микро-нейросеть битов/тактов (beats.mbm); при отсутствии ассета — фолбэк на onset-flux
        val grid =
            if (useNeuralBeatModel && AutoMixNeuralBeatEngine.isReady) {
                AutoMixNeuralBeatEngine.detectBeatGrid(pcm, sampleRate, windowStartMs)
            } else {
                detectBeatGrid(pcm, sampleRate, windowStartMs)
            }

        // 6. Тональность (Camelot)
        val (camelotKey, keyConfidence) = detectCamelotKey(pcm, sampleRate)

        // 7. Голосовая полоса (300–3400 Гц), доля низа (<180 Гц), резкий старт / жёсткая концовка
        val edgeSliceStartSample =
            if (isIntro) {
                (firstAudibleFrame * rmsHop).coerceIn(0, (pcm.size - 1).coerceAtLeast(0))
            } else {
                val edgeStartMs = (audibleEndMs - windowStartMs - 6_500L).coerceAtLeast(0L)
                ((edgeStartMs * sampleRate) / 1_000L).toInt().coerceIn(0, (pcm.size - 1).coerceAtLeast(0))
            }
        val edgeSliceEndSample =
            if (isIntro) {
                (edgeSliceStartSample + sampleRate * 6).coerceAtMost(pcm.size)
            } else {
                ((lastAudibleFrame + 1) * rmsHop).coerceIn(edgeSliceStartSample, pcm.size)
            }
        val (vocalTailRatio, lowEndTailRatio) = measureEdgeBandRatios(pcm, edgeSliceStartSample, edgeSliceEndSample, sampleRate)

        // startsHot: в первые 1.2с после audibleStart уровень сразу >= 74% от пика окна
        val startsHot =
            if (isIntro) {
                val checkEnd = (firstAudibleFrame + 24).coerceAtMost(rmsFrames)
                var hotCount = 0
                for (f in firstAudibleFrame until checkEnd) {
                    if (rmsValues[f] >= peakRms * 0.72f) hotCount++
                }
                hotCount >= 8
            } else {
                false
            }

        // isHardEnding: в последние 1.8с перед audibleEnd уровень остаётся >= 58% от пика (нет плавного fade-out)
        val isHardEnding =
            if (!isIntro) {
                val checkStart = (lastAudibleFrame - 35).coerceAtLeast(firstAudibleFrame)
                var sumTail = 0f
                var cnt = 0
                for (f in checkStart..lastAudibleFrame) {
                    sumTail += rmsValues[f]
                    cnt++
                }
                cnt > 4 && (sumTail / cnt) >= peakRms * 0.56f
            } else {
                false
            }

        return WindowAcousticAnalysis(
            startMs = windowStartMs,
            endMs = windowEndMs,
            audibleStartMs = audibleStartMs,
            audibleEndMs = audibleEndMs,
            energyAnchorMs = energyAnchorMs,
            meanRmsDb = meanRmsDb,
            energyProfile = energyProfile,
            grid = grid,
            camelotKey = camelotKey,
            keyConfidence = keyConfidence,
            vocalTailRatio = vocalTailRatio,
            lowEndTailRatio = lowEndTailRatio,
            startsHot = startsHot,
            isHardEnding = isHardEnding,
        )
    }

    /**
     * Измеряет долю голосовой полосы (300–3400 Гц) и долю баса (<180 Гц) на участке PCM.
     * Позволяет распознавать речевые аутро / акапельные вступления даже без синхронного LRC.
     */
    internal fun measureEdgeBandRatios(
        pcm: FloatArray,
        from: Int,
        to: Int,
        sampleRate: Int,
    ): Pair<Float, Float> {
        val len = to - from
        if (len < sampleRate / 4 || sampleRate <= 0) return 0f to 0.5f
        val alphaLow = (1.0 - exp(-2.0 * PI * 180.0 / sampleRate))
        val alphaVoiceHp = (1.0 - exp(-2.0 * PI * 300.0 / sampleRate))
        val alphaVoiceLp = (1.0 - exp(-2.0 * PI * 3_400.0 / sampleRate))
        var lpLow = 0.0
        var hpVoiceState = 0.0
        var lpVoiceState = 0.0
        var totalSq = 0.0
        var lowSq = 0.0
        var voiceSq = 0.0
        for (i in from until to) {
            val x = pcm[i].toDouble()
            totalSq += x * x
            lpLow += alphaLow * (x - lpLow)
            lowSq += lpLow * lpLow
            hpVoiceState += alphaVoiceHp * (x - hpVoiceState)
            val hpOut = x - hpVoiceState
            lpVoiceState += alphaVoiceLp * (hpOut - lpVoiceState)
            voiceSq += lpVoiceState * lpVoiceState
        }
        if (totalSq <= 1e-8) return 0f to 0.5f
        val voiceRatio = sqrt(voiceSq / totalSq).toFloat().coerceIn(0f, 1f)
        val lowRatio = sqrt(lowSq / totalSq).toFloat().coerceIn(0f, 1f)
        return voiceRatio to lowRatio
    }

    /**
     * Парсит синхронизированные строки LRC в интервалы вокала (`VocalSpan`).
     * Игнорирует пустые и инструментальные строки (`♪`, `...`, `[Instrumental]`).
     */
    fun parseVocalSpansFromLrc(
        rawLrc: String?,
        durationMs: Long = Long.MAX_VALUE,
    ): List<VocalSpan> {
        if (rawLrc.isNullOrBlank()) return emptyList()
        val timestamps = ArrayList<Pair<Long, String>>()
        for (rawLine in rawLrc.lineSequence()) {
            val line = rawLine.trim()
            if (line.isEmpty()) continue
            var cursor = line
            val lineTimes = ArrayList<Long>(2)
            while (true) {
                val m = LRC_LINE_REGEX.matchEntire(cursor) ?: break
                val min = m.groupValues[1].toLongOrNull() ?: break
                val sec = m.groupValues[2].toLongOrNull() ?: break
                val fracRaw = m.groupValues[3]
                val fracMs =
                    when (fracRaw.length) {
                        0 -> 0L
                        1 -> (fracRaw.toLongOrNull() ?: 0L) * 100L
                        2 -> (fracRaw.toLongOrNull() ?: 0L) * 10L
                        else -> fracRaw.take(3).toLongOrNull() ?: 0L
                    }
                lineTimes.add(min * 60_000L + sec * 1_000L + fracMs)
                cursor = m.groupValues[4].trim()
            }
            if (lineTimes.isNotEmpty()) {
                val cleanedText = cursor.replace(Regex("""<\d{1,2}:\d{2}(?:[.:]\d{1,3})?>"""), "").trim()
                for (t in lineTimes) {
                    timestamps.add(t to cleanedText)
                }
            }
        }
        if (timestamps.isEmpty()) return emptyList()
        timestamps.sortBy { it.first }

        val spans = ArrayList<VocalSpan>(timestamps.size)
        for (i in timestamps.indices) {
            val (start, text) = timestamps[i]
            if (text.isBlank() || NON_VOCAL_REGEX.matches(text)) continue
            if (text.equals("instrumental", ignoreCase = true) || text.equals("инструментал", ignoreCase = true)) continue
            val nextStart = timestamps.getOrNull(i + 1)?.first
            val rawEnd =
                if (nextStart != null && nextStart > start) {
                    minOf(nextStart, start + 5_500L)
                } else {
                    minOf(start + 4_000L, durationMs)
                }
            val end = rawEnd.coerceAtLeast(start + 400L).coerceAtMost(durationMs)
            if (end > start) {
                spans.add(VocalSpan(startMs = start, endMs = end))
            }
        }
        return spans
    }

    private fun detectIntroBeatEntryMs(
        rmsValues: FloatArray,
        peakRms: Float,
        windowStartMs: Long,
        audibleStartMs: Long,
    ): Long {
        // Ищем первый устойчивый выход энергии >= 48% от пика (минимум 0.4с подряд = 8 кадров по 50мс)
        val target = peakRms * 0.48f
        var streak = 0
        val maxFrame = minOf(rmsValues.size - 1, 560) // не дальше 28 сек
        for (f in 0..maxFrame) {
            if (rmsValues[f] >= target) {
                streak++
                if (streak >= 8) {
                    val entryFrame = (f - 7).coerceAtLeast(0)
                    return maxOf(audibleStartMs, windowStartMs + entryFrame * 50L)
                }
            } else {
                streak = 0
            }
        }
        return audibleStartMs
    }

    private fun detectOutroFadeStartMs(
        rmsValues: FloatArray,
        peakRms: Float,
        windowStartMs: Long,
        audibleEndMs: Long,
    ): Long {
        // Идём с конца: ищем последнюю точку, где энергия ещё >= 55% от пика
        val target = peakRms * 0.55f
        for (f in rmsValues.lastIndex downTo 0) {
            if (rmsValues[f] >= target) {
                return (windowStartMs + (f + 1) * 50L).coerceAtMost(audibleEndMs)
            }
        }
        return audibleEndMs
    }

    /**
     * Извлекает ритмическую сетку (BPM + фаза доли + 4-дольный такт).
     */
    internal fun detectBeatGrid(
        pcm: FloatArray,
        sampleRate: Int,
        windowStartMs: Long,
    ): BeatGrid? {
        val hopSamples = (sampleRate * (ONSET_HOP_MS / 1000.0)).roundToInt().coerceAtLeast(32)
        val numFrames = pcm.size / hopSamples
        if (numFrames < 300) return null // минимум 3 секунды

        // Однополюсный ФНЧ ~190 Гц для выделения ударов бочки (kick)
        val alphaLow = (1.0 - exp(-2.0 * PI * 190.0 / sampleRate)).toFloat()
        var lpState = 0f

        val lowEnergy = FloatArray(numFrames)
        val highEnergy = FloatArray(numFrames)
        for (f in 0 until numFrames) {
            val base = f * hopSamples
            var lowSq = 0.0
            var highSq = 0.0
            for (i in 0 until hopSamples) {
                val x = pcm[base + i]
                lpState += alphaLow * (x - lpState)
                val hi = x - lpState
                lowSq += lpState * lpState
                highSq += hi * hi
            }
            lowEnergy[f] = ln(1.0 + 100.0 * sqrt(lowSq / hopSamples)).toFloat()
            highEnergy[f] = ln(1.0 + 100.0 * sqrt(highSq / hopSamples)).toFloat()
        }

        // Onset strength: полуволновой выпрямитель разности (бочка весит 0.72, снейр/хэт 0.28)
        val onset = FloatArray(numFrames)
        var onsetSum = 0.0
        for (f in 1 until numFrames) {
            val dLow = (lowEnergy[f] - lowEnergy[f - 1]).coerceAtLeast(0f)
            val dHigh = (highEnergy[f] - highEnergy[f - 1]).coerceAtLeast(0f)
            val v = dLow * 0.72f + dHigh * 0.28f
            onset[f] = v
            onsetSum += v
        }
        val meanOnset = (onsetSum / numFrames).toFloat()
        if (meanOnset < 1e-4f) return null

        // Вычитаем скользящее среднее (±250 мс) с адаптивным порогом, чтобы выделить реальные ритмические атаки
        val normOnset = FloatArray(numFrames)
        val halfWin = 25
        var normSum = 0.0
        for (f in 0 until numFrames) {
            val s = (f - halfWin).coerceAtLeast(0)
            val e = (f + halfWin).coerceAtMost(numFrames - 1)
            var loc = 0f
            for (k in s..e) loc += onset[k]
            val localMean = loc / (e - s + 1)
            val v = (onset[f] - localMean * 1.12f).coerceAtLeast(0f)
            normOnset[f] = v
            normSum += v
        }
        val normMean = (normSum / numFrames).toFloat()
        if (normMean < 1e-5f) return null

        val frameRate = sampleRate.toDouble() / hopSamples // ~100 Гц
        val minLag = (frameRate * 60.0 / MAX_BPM).roundToInt().coerceAtLeast(15)
        val maxLag = (frameRate * 60.0 / MIN_BPM).roundToInt().coerceAtMost(numFrames / 3)
        if (maxLag <= minLag) return null

        // Центрированная автокорреляция с октавным усилением (1x + 2x лаг) и мягким приором на 92..152 BPM
        val centered = FloatArray(numFrames) { i -> normOnset[i] - normMean }
        val scores = DoubleArray(maxLag + 1)
        var maxScore = 0.0
        var bestLag = minLag
        var scoreSum = 0.0
        var scoreCount = 0

        for (lag in minLag..maxLag) {
            var corr1 = 0.0
            val limit1 = numFrames - lag
            for (i in 0 until limit1) {
                corr1 += centered[i] * centered[i + lag]
            }
            corr1 = (corr1 / limit1.coerceAtLeast(1)).coerceAtLeast(0.0)

            var corr2 = 0.0
            val lag2 = lag * 2
            if (lag2 < numFrames - 10) {
                val limit2 = numFrames - lag2
                for (i in 0 until limit2) corr2 += centered[i] * centered[i + lag2]
                corr2 = (corr2 / limit2.coerceAtLeast(1)).coerceAtLeast(0.0)
            }

            val bpm = frameRate * 60.0 / lag
            val prior =
                when {
                    bpm in PREFERRED_LOW_BPM..PREFERRED_HIGH_BPM -> 1.0
                    bpm < PREFERRED_LOW_BPM -> 0.88 + 0.12 * ((bpm - MIN_BPM) / (PREFERRED_LOW_BPM - MIN_BPM)).coerceIn(0.0, 1.0)
                    else -> 0.88 + 0.12 * ((MAX_BPM - bpm) / (MAX_BPM - PREFERRED_HIGH_BPM)).coerceIn(0.0, 1.0)
                }
            val combined = (corr1 * 0.65 + corr2 * 0.35) * prior
            scores[lag] = combined
            scoreSum += combined
            scoreCount++
            if (combined > maxScore) {
                maxScore = combined
                bestLag = lag
            }
        }

        if (maxScore <= 1e-8 || scoreCount == 0) return null

        // Параболическая интерполяция пика для субкадровой точности BPM (±0.2 BPM)
        val refinedLag =
            if (bestLag in (minLag + 1) until maxLag) {
                val y0 = scores[bestLag - 1]
                val y1 = scores[bestLag]
                val y2 = scores[bestLag + 1]
                val denom = (y0 - 2.0 * y1 + y2)
                val delta = if (abs(denom) > 1e-12) (0.5 * (y0 - y2) / denom).coerceIn(-0.5, 0.5) else 0.0
                bestLag + delta
            } else {
                bestLag.toDouble()
            }

        var bpm = (frameRate * 60.0 / refinedLag)
        // Октавная нормализация в естественный DJ-диапазон
        if (bpm < 80.0 && bpm * 2.0 <= MAX_BPM) bpm *= 2.0
        if (bpm > 164.0 && bpm / 2.0 >= MIN_BPM) bpm /= 2.0

        val meanScore = scoreSum / scoreCount
        val peakToMean = (maxScore / meanScore.coerceAtLeast(1e-9))

        // Поиск точной фазы удара (beatPhaseFrames) на сетке
        val beatPeriodFrames = frameRate * 60.0 / bpm
        val phaseSteps = beatPeriodFrames.roundToInt().coerceIn(10, 120)
        var bestPhase = 0.0
        var bestPhaseEnergy = -1.0
        var phaseEnergySum = 0.0
        for (p in 0 until phaseSteps) {
            val offset = (p.toDouble() / phaseSteps) * beatPeriodFrames
            var acc = 0.0
            var beats = 0
            var pos = offset
            while (pos < numFrames - 1) {
                val idx = pos.roundToInt().coerceIn(0, numFrames - 1)
                // Суммируем с узким окном ±1 кадр (±10мс)
                val localPeak =
                    maxOf(
                        normOnset[(idx - 1).coerceAtLeast(0)],
                        normOnset[idx],
                        normOnset[(idx + 1).coerceAtMost(numFrames - 1)],
                    )
                acc += localPeak
                beats++
                pos += beatPeriodFrames
            }
            val avg = if (beats > 0) acc / beats else 0.0
            phaseEnergySum += avg
            if (avg > bestPhaseEnergy) {
                bestPhaseEnergy = avg
                bestPhase = offset
            }
        }
        val phaseMean = phaseEnergySum / phaseSteps.coerceAtLeast(1)
        val phaseSharpness = bestPhaseEnergy / phaseMean.coerceAtLeast(1e-6)

        // Определяем сильную долю такта (1 из 4 долей) по акценту баса
        val barScores = DoubleArray(BeatGrid.BEATS_PER_BAR)
        var beatIdx = 0
        var pos = bestPhase
        while (pos < numFrames - 1) {
            val idx = pos.roundToInt().coerceIn(0, numFrames - 1)
            barScores[beatIdx % BeatGrid.BEATS_PER_BAR] += lowEnergy[idx]
            beatIdx++
            pos += beatPeriodFrames
        }
        var bestDownbeatSlot = 0
        var bestBarScore = -1.0
        var barScoreSum = 0.0
        for (slot in 0 until BeatGrid.BEATS_PER_BAR) {
            barScoreSum += barScores[slot]
            if (barScores[slot] > bestBarScore) {
                bestBarScore = barScores[slot]
                bestDownbeatSlot = slot
            }
        }
        val barConfidence =
            if (barScoreSum > 1e-6) {
                ((bestBarScore / (barScoreSum / BeatGrid.BEATS_PER_BAR) - 1.0) * 4.0 + 0.5).toFloat().coerceIn(0.25f, 1f)
            } else {
                0.5f
            }

        // Итоговая уверенность сетки (0..1), откалиброванная под реальный сведённый мастеринг
        val tempoConf = ((peakToMean - 1.15) / 1.85).coerceIn(0.0, 1.0)
        val phaseConf = ((phaseSharpness - 1.10) / 1.15).coerceIn(0.0, 1.0)
        val confidence = (tempoConf * 0.58 + phaseConf * 0.42).toFloat().coerceIn(0f, 1f)

        val firstDownbeatMs = windowStartMs + ((bestPhase + bestDownbeatSlot * beatPeriodFrames) / frameRate) * 1000.0
        return BeatGrid(
            bpm = bpm.toFloat(),
            firstDownbeatMs = firstDownbeatMs,
            confidence = confidence,
            barConfidence = barConfidence,
        )
    }

    /**
     * Оценка музыкальной тональности (CamelotKey) через 12-полутоновый хромограм (Goertzel) + Krumhansl-Schmuckler.
     */
    internal fun detectCamelotKey(
        pcm: FloatArray,
        sampleRate: Int,
    ): Pair<CamelotKey?, Float> {
        val frameSize = (sampleRate * 0.12).roundToInt().coerceIn(1024, 4096)
        if (pcm.size < frameSize * 4) return null to 0f

        // Берём равномерно до 48 кадров по окну, чтобы анализ занимал < 15 мс
        val maxFrames = 48
        val step = ((pcm.size - frameSize) / maxFrames).coerceAtLeast(frameSize / 2)
        val chroma = DoubleArray(12)

        // Предвычисляем 2*cos(2*pi*f/sr) для нот C2..B5 (4 октавы, 48 частот)
        val coeffs = DoubleArray(48)
        for (semi in 0 until 48) {
            val midi = 36 + semi // 36 = C2 (~65.41 Hz) .. 83 = B5 (~987.77 Hz)
            val freq = 440.0 * 2.0.pow((midi - 69) / 12.0)
            coeffs[semi] = 2.0 * cos(2.0 * PI * freq / sampleRate)
        }

        // Окно Хэннинга
        val hann = FloatArray(frameSize) { i -> (0.5 * (1.0 - cos(2.0 * PI * i / (frameSize - 1)))).toFloat() }
        val windowed = DoubleArray(frameSize)

        var framesUsed = 0
        var offset = 0
        while (offset + frameSize <= pcm.size && framesUsed < maxFrames) {
            var energy = 0.0
            for (i in 0 until frameSize) {
                val v = (pcm[offset + i] * hann[i]).toDouble()
                windowed[i] = v
                energy += v * v
            }
            if (energy > 1e-5) {
                for (semi in 0 until 48) {
                    val coeff = coeffs[semi]
                    var s0 = 0.0
                    var s1 = 0.0
                    var s2 = 0.0
                    for (i in 0 until frameSize) {
                        s0 = windowed[i] + coeff * s1 - s2
                        s2 = s1
                        s1 = s0
                    }
                    val power = (s1 * s1 + s2 * s2 - coeff * s1 * s2).coerceAtLeast(0.0)
                    chroma[semi % 12] += sqrt(power)
                }
                framesUsed++
            }
            offset += step
        }

        if (framesUsed < 3) return null to 0f
        val chromaSum = chroma.sum()
        if (chromaSum <= 1e-6) return null to 0f

        var bestCorr = -2.0
        var secondCorr = -2.0
        var bestPc = 0
        var bestMajor = true

        for (pc in 0 until 12) {
            val maj = pearsonShifted(chroma, MAJOR_PROFILE, pc)
            if (maj > bestCorr) {
                secondCorr = bestCorr
                bestCorr = maj
                bestPc = pc
                bestMajor = true
            } else if (maj > secondCorr) {
                secondCorr = maj
            }
            val min = pearsonShifted(chroma, MINOR_PROFILE, pc)
            if (min > bestCorr) {
                secondCorr = bestCorr
                bestCorr = min
                bestPc = pc
                bestMajor = false
            } else if (min > secondCorr) {
                secondCorr = min
            }
        }

        if (bestCorr < 0.25) return null to 0f
        val margin = (bestCorr - secondCorr).coerceAtLeast(0.0)
        val confidence = ((bestCorr * 0.65) + (margin * 2.5).coerceAtMost(0.35)).toFloat().coerceIn(0f, 1f)
        return CamelotKey.fromPitchClass(bestPc, bestMajor) to confidence
    }

    private fun pearsonShifted(
        chroma: DoubleArray,
        profile: DoubleArray,
        tonic: Int,
    ): Double {
        var meanX = 0.0
        var meanY = 0.0
        for (i in 0 until 12) {
            meanX += chroma[(tonic + i) % 12]
            meanY += profile[i]
        }
        meanX /= 12.0
        meanY /= 12.0
        var num = 0.0
        var denX = 0.0
        var denY = 0.0
        for (i in 0 until 12) {
            val dx = chroma[(tonic + i) % 12] - meanX
            val dy = profile[i] - meanY
            num += dx * dy
            denX += dx * dx
            denY += dy * dy
        }
        val den = sqrt(denX * denY)
        return if (den > 1e-9) num / den else 0.0
    }
}
