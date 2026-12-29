package com.metrolist.android.custom.automix

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.sin

class AutoMixStage1Test {
    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun dspAnalyzerDetectsBpmLeadingSilenceAndCamelotKey() {
        val sampleRate = 22_050
        val totalSec = 24
        val pcm = FloatArray(sampleRate * totalSec)
        val silenceSec = 2.0
        val targetBpm = 128.0
        val beatPeriodSec = 60.0 / targetBpm

        // Синтезируем 2с тишины + чёткий 4/4 кик (128 BPM) с акцентом на 1-ю долю + аккорд C-minor (C4, Eb4, G4)
        val cMinorFreqs = doubleArrayOf(261.63, 311.13, 392.00, 523.25)
        for (i in pcm.indices) {
            val t = i.toDouble() / sampleRate
            if (t < silenceSec) continue
            val localT = t - silenceSec
            val beatIndex = (localT / beatPeriodSec).toInt()
            val posInBeat = localT - beatIndex * beatPeriodSec

            // Бочка с экспоненциальным спадом (1-я доля такта громче)
            val accent = if (beatIndex % 4 == 0) 1.0 else 0.72
            val kickEnv = exp(-posInBeat * 28.0)
            val kickFreq = 55.0 + 95.0 * exp(-posInBeat * 35.0)
            val kick = accent * kickEnv * sin(2.0 * PI * kickFreq * posInBeat) * 0.65

            // Мягкий аккорд C-minor (Camelot 5A)
            var chord = 0.0
            for (f in cMinorFreqs) chord += sin(2.0 * PI * f * t)
            chord *= 0.09

            pcm[i] = (kick + chord).toFloat().coerceIn(-1f, 1f)
        }

        val analysis =
            AutoMixDspAnalyzer.analyzeWindow(
                pcm = pcm,
                sampleRate = sampleRate,
                windowStartMs = 0L,
                isIntro = true,
                useNeuralBeatModel = false,
            )
        assertNotNull(analysis)
        val win = analysis!!
        assertTrue("Audible start should detect ~2s silence, got ${win.audibleStartMs}", win.audibleStartMs in 1_850L..2_200L)
        assertEquals(40, win.energyProfile.size)
        assertNotNull("BeatGrid must be detected", win.grid)
        val grid = win.grid!!
        assertTrue("BPM expected ~128, got ${grid.bpm}", abs(grid.bpm - 128f) <= 2.0f)
        assertTrue("Beat confidence should be high, got ${grid.confidence}", grid.confidence >= 0.55f)
        assertEquals("C-minor should map to Camelot 5A", CamelotKey(5, 'A'), win.camelotKey)
        assertTrue("Key confidence should be confident, got ${win.keyConfidence}", win.keyConfidence >= 0.5f)
    }

    @Test
    fun camelotWheelEvaluatesHarmonicCompatibility() {
        assertEquals(HarmonicCompatibility.PERFECT, CamelotWheel.evaluate(CamelotKey(5, 'A'), CamelotKey(5, 'A')))
        assertEquals(HarmonicCompatibility.PERFECT, CamelotWheel.evaluate(CamelotKey(5, 'A'), CamelotKey(5, 'B')))
        assertEquals(HarmonicCompatibility.ADJACENT, CamelotWheel.evaluate(CamelotKey(12, 'A'), CamelotKey(1, 'A')))
        assertEquals(HarmonicCompatibility.ENERGY_BOOST, CamelotWheel.evaluate(CamelotKey(5, 'A'), CamelotKey(7, 'A')))
        assertEquals(HarmonicCompatibility.CLASH, CamelotWheel.evaluate(CamelotKey(5, 'A'), CamelotKey(11, 'A')))
    }

    @Test
    fun lrcParserExtractsVocalSpansAndSkipsInstrumentalLines() {
        val lrc =
            """
            [00:02.00] ♪
            [00:10.50] Первая строчка куплета
            [00:14.00] Вторая строчка куплета
            [00:18.00] ...
            [02:40.00] Финальный припев
            """.trimIndent()
        val spans = AutoMixDspAnalyzer.parseVocalSpansFromLrc(lrc, durationMs = 180_000L)
        assertEquals(3, spans.size)
        assertEquals(10_500L, spans[0].startMs)
        assertEquals(14_000L, spans[0].endMs)
        assertEquals(14_000L, spans[1].startMs)
        assertEquals(18_000L, spans[1].endMs)
        assertEquals(160_000L, spans[2].startMs)
    }

    @Test
    fun plannerSelectsSeamlessBassSwapForCompatibleTracksAndNeverJumpsIntoVerse() {
        val outSig = fakeSignature(id = "out", durMs = 190_000L, bpm = 126f, key = CamelotKey(5, 'A'), introSilenceMs = 0L)
        val inSig = fakeSignature(id = "in", durMs = 200_000L, bpm = 128f, key = CamelotKey(6, 'A'), introSilenceMs = 2_200L)

        val decision =
            AutoMixTransitionPlanner.plan(
                AutoMixPlanInput(
                    outgoing = AutoMixTrackMeta("out", "Track A", "Artist A", 190_000L),
                    incoming = AutoMixTrackMeta("in", "Track B", "Artist B", 200_000L),
                    outgoingSignature = outSig,
                    incomingSignature = inSig,
                ),
            )
        assertTrue("Expected AutoMixPlan, got $decision", decision is AutoMixPlan)
        val plan = decision as AutoMixPlan
        assertEquals(AutoMixTechnique.BASS_SWAP, plan.technique)
        assertTrue(plan.beatLocked)
        assertTrue("Tempo ratio should match ~126/128, got ${plan.tempoRatio}", abs(plan.tempoRatio - (126f / 128f)) < 0.01f)
        assertNotNull(plan.bassSwapAtMs)
        assertTrue("Bass swap must lie inside overlap", plan.bassSwapAtMs!! in plan.cueOutMs..plan.endOutMs)
        assertTrue("Clean instrumental beatmix should be 4–8 bars (<= 11.5s), got ${plan.overlapMs}", plan.overlapMs in 4_000L..11_500L)
        assertTrue("Incoming cue should trim leading silence (~2.2s) without jumping into verse, got ${plan.cueInMs}", plan.cueInMs in 2_000L..4_200L)
        assertEquals("5A → 6A", plan.keyPair)

        // При плотном вокале на одном из краёв — собранный 4-тактовый свап (<= 8.2с)
        val vocalOutSig = outSig.copy(outro = outSig.outro!!.copy(vocalTailRatio = 0.56f, lowEndTailRatio = 0.45f, meanRmsDb = -11f))
        val vocalPlan =
            AutoMixTransitionPlanner.plan(
                AutoMixPlanInput(
                    outgoing = AutoMixTrackMeta("out", "Vocal A", "Artist A", 190_000L),
                    incoming = AutoMixTrackMeta("in", "Track B", "Artist B", 200_000L),
                    outgoingSignature = vocalOutSig,
                    incomingSignature = inSig,
                ),
            ) as AutoMixPlan
        assertEquals(AutoMixTechnique.BASS_SWAP, vocalPlan.technique)
        assertTrue("Vocal-edge beatmix must stay compact (4 bars, <= 8.2s), got ${vocalPlan.overlapMs}", vocalPlan.overlapMs <= 8_200L)

        // Инструментальный разгон 9с до дропа без вокала -> drop-aligned cueIn выравнивает дроп на bassSwapAtMs!
        val dropIntroSig =
            fakeSignature(id = "in_drop", durMs = 200_000L, bpm = 128f, key = CamelotKey(6, 'A'), introSilenceMs = 0L).let { sig ->
                sig.copy(
                    intro =
                        sig.intro!!.copy(
                            energyAnchorMs = 9_500L,
                            vocalTailRatio = 0.22f,
                        ),
                    vocals = listOf(VocalSpan(startMs = 12_000L, endMs = 16_000L)),
                )
            }
        val dropPlan =
            AutoMixTransitionPlanner.plan(
                AutoMixPlanInput(
                    outgoing = AutoMixTrackMeta("out", "Track A", "Artist A", 190_000L),
                    incoming = AutoMixTrackMeta("in_drop", "Track B", "Artist B", 200_000L),
                    outgoingSignature = outSig,
                    incomingSignature = dropIntroSig,
                ),
            ) as AutoMixPlan
        assertEquals(AutoMixTechnique.BASS_SWAP, dropPlan.technique)
        assertTrue(dropPlan.beatLocked)

        // Если вокал начинается рано (на 2-й секунде), планировщик НИКОГДА не прыгает в середину куплета
        val earlyVocalSig =
            fakeSignature(id = "in_early_v", durMs = 200_000L, bpm = 128f, key = CamelotKey(6, 'A'), introSilenceMs = 9_500L).copy(
                vocals = listOf(VocalSpan(startMs = 2_000L, endMs = 8_000L)),
            )
        val deepPlan =
            AutoMixTransitionPlanner.plan(
                AutoMixPlanInput(
                    outgoing = AutoMixTrackMeta("out", "Track A", "Artist A", 190_000L),
                    incoming = AutoMixTrackMeta("in_early_v", "Track B", "Artist B", 200_000L),
                    outgoingSignature = outSig,
                    incomingSignature = earlyVocalSig,
                ),
            ) as AutoMixPlan
        assertTrue("cueInMs must stay capped <= 4.5s when vocals start early, got ${deepPlan.cueInMs}", deepPlan.cueInMs <= 4_500L)
    }

    @Test
    fun plannerUsesBeatLockedFilterMixOnHarmonicClashAndKeepsBassSwapOnHotStartOrDenseVocals() {
        val outSig = fakeSignature(id = "out", durMs = 190_000L, bpm = 128f, key = CamelotKey(5, 'A'))
        val clashInSig = fakeSignature(id = "in", durMs = 195_000L, bpm = 128f, key = CamelotKey(11, 'A'))

        // Конфликт тональностей при близком BPM -> бит-лоченный клубный FILTER_SWEEP
        val clashPlan =
            AutoMixTransitionPlanner.plan(
                AutoMixPlanInput(
                    outgoing = AutoMixTrackMeta("out", "Track A", "Artist A", 190_000L),
                    incoming = AutoMixTrackMeta("in", "Track B", "Artist B", 195_000L),
                    outgoingSignature = outSig,
                    incomingSignature = clashInSig,
                ),
            ) as AutoMixPlan

        assertEquals(AutoMixTechnique.FILTER_SWEEP, clashPlan.technique)
        assertTrue("Harmonic clash within ±12% BPM must still stay beat-locked!", clashPlan.beatLocked)
        assertTrue("Beat-locked filter mix should be 4–8.2s, got ${clashPlan.overlapMs}", clashPlan.overlapMs in 3_200L..8_200L)

        // startsHot и плотный вокал/снейры на краю больше НЕ блокируют настоящий BASS_SWAP!
        val hotDenseOut = outSig.copy(outro = outSig.outro!!.copy(vocalTailRatio = 0.58f, lowEndTailRatio = 0.45f, meanRmsDb = -10f))
        val hotDenseIn =
            fakeSignature(id = "in_v", durMs = 195_000L, bpm = 128f, key = CamelotKey(5, 'A')).let { s ->
                s.copy(intro = s.intro!!.copy(vocalTailRatio = 0.58f, lowEndTailRatio = 0.45f, meanRmsDb = -10f, startsHot = true))
            }
        val beatPlan =
            AutoMixTransitionPlanner.plan(
                AutoMixPlanInput(
                    outgoing = AutoMixTrackMeta("out", "Hot A", "Artist A", 190_000L),
                    incoming = AutoMixTrackMeta("in_v", "Hot B", "Artist B", 195_000L),
                    outgoingSignature = hotDenseOut,
                    incomingSignature = hotDenseIn,
                ),
            ) as AutoMixPlan
        assertEquals(AutoMixTechnique.BASS_SWAP, beatPlan.technique)
        assertTrue(beatPlan.beatLocked)
        assertTrue("Vocal-edge beatmix should stay compact (<= 8.2s), got ${beatPlan.overlapMs}", beatPlan.overlapMs <= 8_200L)
    }

    @Test
    fun plannerUsesReverbWashDropOnWideTempoMismatchOrSpokenOutroAndBassSwapWithin12Pct() {
        val outSig = fakeSignature(id = "out", durMs = 190_000L, bpm = 133f, key = CamelotKey(5, 'A'))
        val inSig = fakeSignature(id = "in", durMs = 195_000L, bpm = 101f, key = CamelotKey(5, 'A'))

        // Большой разрыв BPM (> 12%) -> REVERB_WASH_DROP (никакого наложения двух разных ритмов!)
        val widePlan =
            AutoMixTransitionPlanner.plan(
                AutoMixPlanInput(
                    outgoing = AutoMixTrackMeta("out", "Fast", "Artist A", 190_000L),
                    incoming = AutoMixTrackMeta("in", "Slow", "Artist B", 195_000L),
                    outgoingSignature = outSig,
                    incomingSignature = inSig,
                    bassSwapEnabled = true,
                ),
            ) as AutoMixPlan

        assertEquals(AutoMixTechnique.REVERB_WASH_DROP, widePlan.technique)
        assertFalse(widePlan.beatLocked)
        assertTrue("Reverb wash drop should be ~2.0–2.8s, got ${widePlan.overlapMs}", widePlan.overlapMs in 1_800L..2_800L)

        // Речевое аутро без баса -> REVERB_WASH_DROP без нахлёста
        val spokenOutSig =
            outSig.copy(
                outro = outSig.outro!!.copy(vocalTailRatio = 0.72f, lowEndTailRatio = 0.14f),
            )
        val spokenPlan =
            AutoMixTransitionPlanner.plan(
                AutoMixPlanInput(
                    outgoing = AutoMixTrackMeta("out", "SpokenOutro", "Artist A", 190_000L),
                    incoming = AutoMixTrackMeta("in", "SameBpm", "Artist B", 195_000L),
                    outgoingSignature = spokenOutSig,
                    incomingSignature = fakeSignature(id = "in2", durMs = 195_000L, bpm = 133f, key = CamelotKey(5, 'A')),
                    bassSwapEnabled = true,
                ),
            ) as AutoMixPlan
        assertEquals(AutoMixTechnique.REVERB_WASH_DROP, spokenPlan.technique)

        // Разница темпов ~10.8% (133 vs 120 BPM) -> WSOLA сводит в бит через BASS_SWAP!
        val stretchInSig = fakeSignature(id = "in_stretch", durMs = 195_000L, bpm = 120f, key = CamelotKey(5, 'A'))
        val stretchPlan =
            AutoMixTransitionPlanner.plan(
                AutoMixPlanInput(
                    outgoing = AutoMixTrackMeta("out", "Fast", "Artist A", 190_000L),
                    incoming = AutoMixTrackMeta("in_stretch", "Near", "Artist B", 195_000L),
                    outgoingSignature = outSig,
                    incomingSignature = stretchInSig,
                    bassSwapEnabled = true,
                ),
            ) as AutoMixPlan
        assertEquals(AutoMixTechnique.BASS_SWAP, stretchPlan.technique)
        assertTrue(stretchPlan.beatLocked)

        // Разница темпов ~14.6% (133 vs 116 BPM) -> вне допуска ±12%, уходит в чистый REVERB_WASH_DROP (никакого кривого нахлёста!)
        val farInSig = fakeSignature(id = "in_far", durMs = 195_000L, bpm = 116f, key = CamelotKey(5, 'A'))
        val farPlan =
            AutoMixTransitionPlanner.plan(
                AutoMixPlanInput(
                    outgoing = AutoMixTrackMeta("out", "Fast", "Artist A", 190_000L),
                    incoming = AutoMixTrackMeta("in_far", "Far", "Artist B", 195_000L),
                    outgoingSignature = outSig,
                    incomingSignature = farInSig,
                    bassSwapEnabled = true,
                ),
            ) as AutoMixPlan
        assertEquals(AutoMixTechnique.REVERB_WASH_DROP, farPlan.technique)

        // Фильтр мусора VK: отсекаем Type Beat [FREE]
        assertTrue(
            com.metrolist.android.custom.WaveQualityValidator.isLongAlbumOrMix(
                "SNOT x LILBUBBLEGUM x 1NONLY Type Beat [FREE]",
                150L,
            ),
        )

        // При выключенном bassSwapEnabled -> SMOOTH_FADE
        val plainPlan =
            AutoMixTransitionPlanner.plan(
                AutoMixPlanInput(
                    outgoing = AutoMixTrackMeta("out", "Fast", "Artist A", 190_000L),
                    incoming = AutoMixTrackMeta("in", "Slow", "Artist B", 195_000L),
                    outgoingSignature = outSig,
                    incomingSignature = inSig,
                    bassSwapEnabled = false,
                ),
            ) as AutoMixPlan
        assertEquals(AutoMixTechnique.SMOOTH_FADE, plainPlan.technique)
    }

    @Test
    fun neuralBeatModelLoadsMbmAssetAndTracks128BpmGrid() {
        val candidates =
            listOf(
                java.io.File("src/main/assets/automix/beats.mbm"),
                java.io.File("androidApp/src/main/assets/automix/beats.mbm"),
            )
        val mbmFile = candidates.firstOrNull { it.isFile }
        assertNotNull("beats.mbm asset must exist in androidApp/src/main/assets/automix/", mbmFile)
        AutoMixNeuralBeatEngine.loadFromBytes(mbmFile!!.readBytes())
        assertTrue(AutoMixNeuralBeatEngine.isReady)

        val sr = 44_100
        val durSec = 14
        val pcm = FloatArray(sr * durSec)
        val beatSec = 60.0 / 128.0
        for (i in pcm.indices) {
            val t = i.toDouble() / sr
            val beatIdx = (t / beatSec).toInt()
            val pos = t - beatIdx * beatSec
            val kick = exp(-pos * 24.0) * sin(2.0 * PI * (52.0 + 110.0 * exp(-pos * 32.0)) * pos) * 0.72
            val snare =
                if (beatIdx % 2 == 1) {
                    exp(-pos * 30.0) * sin(2.0 * PI * 210.0 * pos) * 0.30
                } else {
                    0.0
                }
            val halfPos = (t % (beatSec / 2.0))
            val hat = exp(-halfPos * 95.0) * sin(2.0 * PI * 7_500.0 * t) * 0.14
            pcm[i] = (kick + snare + hat).toFloat().coerceIn(-1f, 1f)
        }

        val grid = AutoMixNeuralBeatEngine.detectBeatGrid(pcm, sr, windowStartMs = 0L)
        assertNotNull("Neural model must detect a beat grid on 128 BPM rhythm", grid)
        val bpm = grid!!.bpm
        val bpmMatches = abs(bpm - 128f) <= 3.0f || abs(bpm - 64f) <= 2.0f
        assertTrue("Neural BPM expected ~128 (or half-time 64), got $bpm", bpmMatches)
        assertTrue("Neural confidence on steady beat must be >= 0.70, got ${grid.confidence}", grid.confidence >= 0.70f)

        val drone = FloatArray(22_050 * 8) { i -> (sin(2.0 * PI * 440.0 * i / 22_050.0) * 0.35).toFloat() }
        val droneGrid = AutoMixNeuralBeatEngine.detectBeatGrid(drone, 22_050, windowStartMs = 0L)
        assertTrue(
            "Pure drone without beats must not produce high-confidence grid, got $droneGrid",
            droneGrid == null || droneGrid.confidence < 0.72f,
        )
    }

    @Test
    fun voiceBandDetectorDistinguishesSpeechFromSubBassBeat() {
        val sr = 22_050
        val speechPcm = FloatArray(sr * 2) { i -> (sin(2.0 * PI * 900.0 * i / sr) * 0.7).toFloat() }
        val bassPcm = FloatArray(sr * 2) { i -> (sin(2.0 * PI * 70.0 * i / sr) * 0.7).toFloat() }

        val (speechVoice, speechLow) = AutoMixDspAnalyzer.measureEdgeBandRatios(speechPcm, 0, speechPcm.size, sr)
        val (bassVoice, bassLow) = AutoMixDspAnalyzer.measureEdgeBandRatios(bassPcm, 0, bassPcm.size, sr)

        assertTrue("900Hz tone should have high voice ratio (>0.65), got $speechVoice", speechVoice > 0.65f)
        assertTrue("900Hz tone should have low sub-bass ratio (<0.25), got $speechLow", speechLow < 0.25f)
        assertTrue("70Hz tone should have high low-end ratio (>0.70), got $bassLow", bassLow > 0.70f)
        assertTrue("70Hz tone should have low voice ratio (<0.30), got $bassVoice", bassVoice < 0.30f)
    }

    @Test
    fun waveQualityValidatorFiltersFullAlbumsAndLongMixes() {
        assertTrue(com.metrolist.android.custom.WaveQualityValidator.isLongAlbumOrMix("2alive geek pack (full album)", 240L))
        assertTrue(com.metrolist.android.custom.WaveQualityValidator.isLongAlbumOrMix("Some DJ Set 2026", 180L))
        assertTrue(com.metrolist.android.custom.WaveQualityValidator.isLongAlbumOrMix("Normal Title", 620L))
        assertFalse(com.metrolist.android.custom.WaveQualityValidator.isLongAlbumOrMix("LET GO", 174L))
    }

    @Test
    fun plannerBypassesShortOrAlbumConsecutiveTracks() {
        val shortDecision =
            AutoMixTransitionPlanner.plan(
                AutoMixPlanInput(
                    outgoing = AutoMixTrackMeta("s1", "Skit", "Artist", 18_000L),
                    incoming = AutoMixTrackMeta("s2", "Track", "Artist", 180_000L),
                ),
            )
        assertTrue(shortDecision is AutoMixBypass)

        val albumDecision =
            AutoMixTransitionPlanner.plan(
                AutoMixPlanInput(
                    outgoing = AutoMixTrackMeta("a1", "Part 1", "Artist", 180_000L, albumId = "alb1"),
                    incoming = AutoMixTrackMeta("a2", "Part 2", "Artist", 190_000L, albumId = "alb1"),
                    isConsecutiveAlbumTrack = true,
                ),
            )
        assertTrue(albumDecision is AutoMixBypass)
    }

    @Test
    fun signatureStoreRoundTripsToDisk() {
        val store = AutoMixSignatureStore(tempFolder.newFolder("automix_sigs"))
        val original =
            fakeSignature(id = "ym_123456", durMs = 210_000L, bpm = 124.5f, key = CamelotKey(8, 'B'))
                .copy(vocals = listOf(VocalSpan(12_000L, 16_000L), VocalSpan(180_000L, 184_000L)))
        store.put(original)

        // Создаём новый экземпляр store поверх той же папки — читаем строго с диска
        val reloaded = AutoMixSignatureStore(store.let { tempFolder.root.resolve("automix_sigs") }).get("ym_123456")
        assertNotNull(reloaded)
        assertEquals(original.durationMs, reloaded!!.durationMs)
        assertEquals(original.primaryBpm!!, reloaded.primaryBpm!!, 0.01f)
        assertEquals(CamelotKey(8, 'B'), reloaded.primaryKey)
        assertEquals(2, reloaded.vocals?.size)
    }

    private fun fakeSignature(
        id: String,
        durMs: Long,
        bpm: Float,
        key: CamelotKey,
        introSilenceMs: Long = 0L,
    ): TrackAcousticSignature {
        val barMs = (60_000.0 / bpm) * 4.0
        val intro =
            WindowAcousticAnalysis(
                startMs = 0L,
                endMs = 40_000L,
                audibleStartMs = introSilenceMs,
                audibleEndMs = 40_000L,
                energyAnchorMs = introSilenceMs + 1_000L,
                meanRmsDb = -12f,
                energyProfile = FloatArray(40) { i -> if (i * 1000L < introSilenceMs) 0.05f else 0.85f },
                grid = BeatGrid(bpm = bpm, firstDownbeatMs = introSilenceMs.toDouble(), confidence = 0.88f, barConfidence = 0.8f),
                camelotKey = key,
                keyConfidence = 0.78f,
            )
        val outroStart = (durMs - 40_000L).coerceAtLeast(0L)
        val outro =
            WindowAcousticAnalysis(
                startMs = outroStart,
                endMs = durMs,
                audibleStartMs = outroStart,
                audibleEndMs = durMs - 1_500L,
                energyAnchorMs = durMs - 12_000L,
                meanRmsDb = -13f,
                energyProfile = FloatArray(40) { i -> (1f - i / 50f).coerceIn(0.15f, 0.9f) },
                grid = BeatGrid(bpm = bpm, firstDownbeatMs = outroStart + (barMs * 0.5), confidence = 0.86f, barConfidence = 0.75f),
                camelotKey = key,
                keyConfidence = 0.76f,
            )
        return TrackAcousticSignature(
            trackKey = id,
            durationMs = durMs,
            intro = intro,
            outro = outro,
            vocals = emptyList(),
        )
    }
}
