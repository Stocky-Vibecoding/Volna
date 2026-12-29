package com.metrolist.android.custom.automix

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.math.sqrt

class AutoMixStage2Test {
    @Test
    fun eqProcessorIsBitIdenticalWhenIdle() {
        val proc = AutoMixEqAudioProcessor()
        proc.resetToOpen()
        val original = ShortArray(2048) { i -> (sin(i * 0.13) * 16000.0).toInt().toShort() }
        val copy = original.copyOf()
        proc.processPcm16InPlace(copy, copy.size, sr = 44_100, channels = 2)
        assertArrayEquals(original, copy)
    }

    @Test
    fun eqProcessorAttenuatesSubBassWhilePreservingMidrange() {
        val sr = 44_100
        val frames = sr / 2 // 0.5 sec (enough for 20ms engagement + 45ms slew to settle)
        val bassWave = ShortArray(frames * 2)
        val midWave = ShortArray(frames * 2)
        for (f in 0 until frames) {
            val t = f.toDouble() / sr
            val b = (sin(2.0 * PI * 55.0 * t) * 16000.0).toInt().toShort()
            val m = (sin(2.0 * PI * 1200.0 * t) * 16000.0).toInt().toShort()
            bassWave[f * 2] = b
            bassWave[f * 2 + 1] = b
            midWave[f * 2] = m
            midWave[f * 2 + 1] = m
        }

        val bassProc = AutoMixEqAudioProcessor()
        bassProc.setLevels(bass = 0f, treble = 1f, activeMix = true)
        bassProc.processPcm16InPlace(bassWave, bassWave.size, sr, channels = 2)

        val midProc = AutoMixEqAudioProcessor()
        midProc.setLevels(bass = 0f, treble = 1f, activeMix = true)
        midProc.processPcm16InPlace(midWave, midWave.size, sr, channels = 2)

        val tailStart = (frames * 0.6).toInt() * 2
        val bassTailRms = rms(bassWave, tailStart, bassWave.size)
        val midTailRms = rms(midWave, tailStart, midWave.size)

        assertTrue("55Hz bass should be strongly attenuated (<25% of original), got $bassTailRms", bassTailRms < 0.25 * 11313.0)
        assertTrue("1200Hz mid should stay mostly intact (>80% of original), got $midTailRms", midTailRms > 0.80 * 11313.0)
        assertTrue("Live RMS power meter should be populated", midProc.currentRmsPower > 0.05)
    }

    @Test
    fun bassSwapCurveHoldsBassOnOutgoingThenSwapsToIncoming() {
        val early = AutoMixCurves.evaluate(0.15f, AutoMixTechnique.BASS_SWAP)
        assertEquals(1f, early.outgoingBass, 0.01f)
        assertEquals(0f, early.incomingBass, 0.01f)
        assertTrue(early.outgoingGain > early.incomingGain)

        val mid = AutoMixCurves.evaluate(0.50f, AutoMixTechnique.BASS_SWAP)
        assertEquals(0.5f, mid.outgoingBass, 0.05f)
        assertEquals(0.5f, mid.incomingBass, 0.05f)
        assertTrue("Summed gain must stay capped <= 1.38", mid.outgoingGain + mid.incomingGain <= 1.39f)

        val late = AutoMixCurves.evaluate(0.85f, AutoMixTechnique.BASS_SWAP)
        assertEquals(0f, late.outgoingBass, 0.01f)
        assertEquals(1f, late.incomingBass, 0.01f)
        assertTrue(late.incomingGain > late.outgoingGain)
    }

    @Test
    fun filterSweepCurveClosesOutgoingTrebleAndMidWhileKeepingIncomingClean() {
        val start = AutoMixCurves.evaluate(0.05f, AutoMixTechnique.FILTER_SWEEP)
        val mid = AutoMixCurves.evaluate(0.55f, AutoMixTechnique.FILTER_SWEEP)
        val end = AutoMixCurves.evaluate(0.95f, AutoMixTechnique.FILTER_SWEEP)
        assertTrue(start.outgoingTreble > 0.9f)
        assertEquals(0f, start.incomingGain, 0.001f)
        assertTrue("Midway outgoing vocal mid must be ducked (<0.5), got ${mid.outgoingMid}", mid.outgoingMid < 0.5f)
        assertEquals(1f, end.incomingTreble, 0.01f)
        assertTrue("End outgoing treble must be closed (<0.15), got ${end.outgoingTreble}", end.outgoingTreble < 0.15f)
        assertEquals(1f, end.incomingGain, 0.01f)
    }

    @Test
    fun midScoopDucks1400HzVocalBandWithoutKillingSubBass() {
        val sr = 44_100
        val frames = sr / 2
        val vocalWave = ShortArray(frames * 2)
        val bassWave = ShortArray(frames * 2)
        for (f in 0 until frames) {
            val t = f.toDouble() / sr
            val v = (sin(2.0 * PI * 1400.0 * t) * 16000.0).toInt().toShort()
            val b = (sin(2.0 * PI * 75.0 * t) * 16000.0).toInt().toShort()
            vocalWave[f * 2] = v
            vocalWave[f * 2 + 1] = v
            bassWave[f * 2] = b
            bassWave[f * 2 + 1] = b
        }
        val vocalProc = AutoMixEqAudioProcessor()
        vocalProc.setLevels(bass = 1f, treble = 1f, mid = 0f, activeMix = true)
        vocalProc.processPcm16InPlace(vocalWave, vocalWave.size, sr, channels = 2)

        val bassProc = AutoMixEqAudioProcessor()
        bassProc.setLevels(bass = 1f, treble = 1f, mid = 0f, activeMix = true)
        bassProc.processPcm16InPlace(bassWave, bassWave.size, sr, channels = 2)

        val tailStart = (frames * 0.6).toInt() * 2
        val vocalRms = rms(vocalWave, tailStart, vocalWave.size)
        val bassRms = rms(bassWave, tailStart, bassWave.size)
        assertTrue("1400Hz vocal band should be ducked (<45% of 11313 RMS), got $vocalRms", vocalRms < 0.45 * 11313.0)
        assertTrue("75Hz sub-bass should remain mostly intact (>85%), got $bassRms", bassRms > 0.85 * 11313.0)
    }

    @Test
    fun phaseLockSeeksEarlyOnLargeDriftAndNudgesSpeedOnSmallDrift() {
        val plan =
            AutoMixPlan(
                cueOutMs = 150_000L,
                cueInMs = 10_000L,
                overlapMs = 15_000L,
                technique = AutoMixTechnique.BASS_SWAP,
                tempoRatio = 1.02f,
                beatLocked = true,
            )
        val lock = AutoMixPhaseLock(plan)

        // Large drift (+80ms) during early quiet window -> should request a seek on SETTLE_SAMPLES (5th) update
        var seekAction: AutoMixPhaseLock.Action = AutoMixPhaseLock.Action.None
        for (i in 0 until 5) {
            val outPos = 150_500L + i * 20L
            val expectedIn = plan.incomingTimeFor(outPos)
            val res = lock.update(outgoingPosMs = outPos, incomingPosMs = expectedIn + 80L, progress = 0.06f)
            if (res !is AutoMixPhaseLock.Action.None) seekAction = res
        }
        assertTrue("Expected SeekIncoming on +80ms early drift, got $seekAction", seekAction is AutoMixPhaseLock.Action.SeekIncoming)

        // Small drift (+18ms) mid-transition -> should nudge speed slightly below tempoRatio
        var speedAction: AutoMixPhaseLock.Action = AutoMixPhaseLock.Action.None
        for (i in 0 until 6) {
            val outPos = 156_000L + i * 20L
            val expectedIn = plan.incomingTimeFor(outPos)
            val res = lock.update(outgoingPosMs = outPos, incomingPosMs = expectedIn + 18L, progress = 0.40f)
            if (res !is AutoMixPhaseLock.Action.None) speedAction = res
        }
        assertTrue("Expected SetIncomingSpeed on +18ms drift, got $speedAction", speedAction is AutoMixPhaseLock.Action.SetIncomingSpeed)
        val nudged = (speedAction as AutoMixPhaseLock.Action.SetIncomingSpeed).speed
        assertTrue("Nudged speed ($nudged) should slow down slightly from ${plan.tempoRatio}", nudged < plan.tempoRatio)
        assertTrue("Nudge must stay bounded within ±2%", abs(nudged - plan.tempoRatio) <= 0.02f)
    }

    @Test
    fun levelGuideBoostsQuietMidpointAndTapersToUnityAtEdges() {
        val guide = AutoMixLevelGuide()
        val edge = guide.correction(progress = 0.0f, outGain = 1f, inGain = 0f, outPower = 0.2, inPower = 0.05)
        assertEquals(1f, edge, 0.01f)

        var mid = 1f
        repeat(20) {
            mid = guide.correction(progress = 0.5f, outGain = 0.6f, inGain = 0.6f, outPower = 0.2, inPower = 0.2)
        }
        assertTrue("Level guide should lift dipped equal-gain midpoint (>1.05), got $mid", mid > 1.05f && mid <= 1.26f)
    }

    @Test
    fun echoThrowStageRingsAudibleTailAfterDryCut() {
        val sr = 44_100
        val delayMs = 300L
        val proc = AutoMixEqAudioProcessor()
        proc.setEchoThrow(enabled = true, delayMs = delayMs, dryCut = false)

        // 1. Заряжаем 0.5с импульс-сигналом (1 кГц)
        val primeFrames = sr / 2
        val primeBuf = ShortArray(primeFrames * 2)
        for (f in 0 until primeFrames) {
            val s = (sin(2.0 * PI * 1000.0 * f / sr) * 16000.0).toInt().toShort()
            primeBuf[f * 2] = s
            primeBuf[f * 2 + 1] = s
        }
        proc.processPcm16InPlace(primeBuf, primeBuf.size, sr, channels = 2)

        // 2. Включаем dryCut = true и подаём 0.6с тишины -> должен звучать хвост эха!
        proc.setEchoThrow(enabled = true, delayMs = delayMs, dryCut = true)
        val tailBuf = ShortArray((sr * 0.6).toInt() * 2) // нули (сухой сигнал вырезан)
        proc.processPcm16InPlace(tailBuf, tailBuf.size, sr, channels = 2)
        val tailRms = rms(tailBuf, (sr * 0.1).toInt() * 2, (sr * 0.5).toInt() * 2)
        assertTrue("Echo tail after dry-cut must be clearly audible (>1200 RMS), got $tailRms", tailRms > 1200.0)
    }

    @Test
    fun echoOutAndVinylBrakeCurvesTriggerDelayedCleanEntry() {
        val echoPre = AutoMixCurves.evaluate(0.15f, AutoMixTechnique.ECHO_OUT)
        assertTrue(echoPre.outgoingEchoActive && !echoPre.outgoingDryCut)
        assertEquals(0f, echoPre.incomingGain, 0.001f)

        val echoPost = AutoMixCurves.evaluate(0.50f, AutoMixTechnique.ECHO_OUT)
        assertTrue(echoPost.outgoingEchoActive && echoPost.outgoingDryCut)
        assertEquals(1f, echoPost.incomingGain, 0.01f)

        val brakeMid = AutoMixCurves.evaluate(0.35f, AutoMixTechnique.VINYL_BRAKE)
        assertTrue("Vinyl brake should slow outgoing deck (<0.9), got ${brakeMid.outgoingSpeedFactor}", brakeMid.outgoingSpeedFactor < 0.9f)
        assertEquals(0f, brakeMid.incomingGain, 0.001f)

        val brakeDrop = AutoMixCurves.evaluate(0.75f, AutoMixTechnique.VINYL_BRAKE)
        assertEquals(0f, brakeDrop.outgoingGain, 0.01f)
        assertEquals(1f, brakeDrop.incomingGain, 0.01f)
    }

    @Test
    fun offlineRendererProducesSampleAccurateWsolaBassSwapAndSpliceProcessorReplacesExactFrames() {
        val sr = 44_100
        val outFrames = sr * 10
        val inFrames = sr * 12
        val outPcm = ShortArray(outFrames * 2)
        val inPcm = ShortArray(inFrames * 2)
        for (f in 0 until outFrames) {
            val t = f.toDouble() / sr
            val s = ((sin(2.0 * PI * 65.0 * t) * 0.45 + sin(2.0 * PI * 440.0 * t) * 0.25) * 24000.0).toInt().toShort()
            outPcm[f * 2] = s
            outPcm[f * 2 + 1] = s
        }
        for (f in 0 until inFrames) {
            val t = f.toDouble() / sr
            val s = ((sin(2.0 * PI * 80.0 * t) * 0.45 + sin(2.0 * PI * 880.0 * t) * 0.25) * 24000.0).toInt().toShort()
            inPcm[f * 2] = s
            inPcm[f * 2 + 1] = s
        }

        val outgoingWin = DecodedStereoWindow(pcm = outPcm, sampleRate = sr, startFrame = sr * 100L, durationMs = 110_000L)
        val incomingWin = DecodedStereoWindow(pcm = inPcm, sampleRate = sr, startFrame = 0L, durationMs = 180_000L)
        val plan =
            AutoMixPlan(
                cueOutMs = 101_000L,
                cueInMs = 500L,
                overlapMs = 4_000L,
                technique = AutoMixTechnique.BASS_SWAP,
                tempoRatio = 1.06f,
                beatLocked = true,
                bassSwapAtMs = 103_000L,
                bassSwapRampMs = 300L,
                bpm = 128f,
                incomingBpm = 120.7f,
            )

        val rendered =
            AutoMixOfflineRenderer.render(
                plan = plan,
                outgoing = outgoingWin,
                incoming = incomingWin,
                outgoingDurationMs = 110_000L,
            )
        assertTrue("Offline renderer must produce a valid RenderedAutoMixTransition", rendered != null)
        val tr = rendered!!
        assertEquals(sr, tr.sampleRate)
        assertEquals((tr.totalFrames * 4L).toInt(), tr.pcm.size)
        assertTrue("Total length should include blend + WSOLA release (> 5.5s)", tr.totalFrames > sr * 5L)
        assertTrue("Resume PCM window must be populated", tr.resumePcm.size >= sr * 2 * 40 / 1000)
        assertTrue("nextStartMs must advance past cueIn + blend", tr.nextStartMs > 5_000L)

        // Проверяем, что сэмплы в центре бленда и на хвосте не пустые и без перегрузки
        val bb = java.nio.ByteBuffer.wrap(tr.pcm).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        val renderedShorts = ShortArray(tr.pcm.size / 2) { bb.getShort(it * 2) }
        val midRms = rms(renderedShorts, renderedShorts.size / 3, renderedShorts.size * 2 / 3)
        assertTrue("Rendered mix must have strong clean audio (> 2500 RMS), got $midRms", midRms > 2500.0)

        // Проверяем точную вклейку через AutoMixSpliceAudioProcessor
        val splicer = AutoMixSpliceAudioProcessor()
        val blockFrames = 1024
        val blockBefore = ByteArray(blockFrames * 4) { 0x22 }
        val blockBeforeOrig = blockBefore.copyOf()
        val beforeOut = splicer.applySpliceInPlace(tr, tr.startFrame - blockFrames - 10, blockBefore, blockFrames)
        assertEquals(blockFrames, beforeOut)
        assertArrayEquals("Frames strictly before startFrame must stay untouched", blockBeforeOrig, blockBefore)

        val blockInside = ByteArray(blockFrames * 4) { 0x11 }
        val insideOut = splicer.applySpliceInPlace(tr, tr.startFrame, blockInside, blockFrames)
        assertEquals(blockFrames, insideOut)
        assertTrue(splicer.spliceStarted)
        assertArrayEquals(
            "Frames inside [startFrame, endFrame) must be byte-exact copy of rendered PCM",
            tr.pcm.copyOfRange(0, blockFrames * 4),
            blockInside,
        )

        val blockAfter = ByteArray(blockFrames * 4) { 0x33 }
        val afterOut = splicer.applySpliceInPlace(tr, tr.endFrame, blockAfter, blockFrames)
        assertTrue(splicer.spliceFinished)
        assertEquals("Frames after endFrame must be dropped (0 output) so ExoPlayer hits EOF seamlessly", 0, afterOut)
    }

    @Test
    fun offlineRendererProducesCleanReverbWashDropStartingIncomingAtZero() {
        val sr = 44_100
        val outPcm = ShortArray(sr * 6 * 2) { i -> (sin(2.0 * PI * 320.0 * (i / 2) / sr) * 18000.0).toInt().toShort() }
        // Первая 0.5 с входящего трека имеет мощный маркер-импульс (90 Гц), дальше тише — проверяем, что он НЕ съеден до дропа!
        val inPcm =
            ShortArray(sr * 6 * 2) { i ->
                val frame = i / 2
                val amp = if (frame < sr / 2) 24000.0 else 6000.0
                (sin(2.0 * PI * 90.0 * frame / sr) * amp).toInt().toShort()
            }
        val outgoingWin = DecodedStereoWindow(outPcm, sr, startFrame = sr * 60L, durationMs = 66_000L)
        val incomingWin = DecodedStereoWindow(inPcm, sr, startFrame = 0L, durationMs = 150_000L)
        val plan =
            AutoMixPlan(
                cueOutMs = 60_500L,
                cueInMs = 0L,
                overlapMs = 2_600L,
                technique = AutoMixTechnique.REVERB_WASH_DROP,
                tempoRatio = 1f,
                beatLocked = false,
            )
        val tr = AutoMixOfflineRenderer.render(plan, outgoingWin, incomingWin, outgoingDurationMs = 66_000L)
        assertTrue("REVERB_WASH_DROP must render cleanly", tr != null)
        // Проверяем, что nextStartMs соответствует только post-drop длительности (~1.46с + 0.50с pad ≈ 1.96с), а не съеденным 3.1с!
        assertTrue("REVERB_WASH_DROP must start incoming at dropFrame (nextStartMs ~1700..2250ms), got ${tr!!.nextStartMs}", tr.nextStartMs in 1_650L..2_300L)
        val bb = java.nio.ByteBuffer.wrap(tr.pcm).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        val shorts = ShortArray(tr.pcm.size / 2) { bb.getShort(it * 2) }
        val dropStartSample = ((tr.fadeEndFrame - tr.startFrame) * AutoMixOfflineRenderer.REVERB_DROP_AT).toInt() * 2
        val postDropHeadRms = rms(shorts, dropStartSample + sr / 20 * 2, dropStartSample + sr / 3 * 2)
        assertTrue("Incoming track's first 0.5s must play loudly right after drop (> 4500 RMS), got $postDropHeadRms", postDropHeadRms > 4500.0)
    }

    private fun rms(
        samples: ShortArray,
        from: Int,
        to: Int,
    ): Double {
        var sum = 0.0
        for (i in from until to) {
            val v = samples[i].toDouble()
            sum += v * v
        }
        return sqrt(sum / (to - from).coerceAtLeast(1))
    }
}
