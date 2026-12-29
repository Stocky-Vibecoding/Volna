package com.metrolist.android.custom.automix

import com.metrolist.android.custom.WaveTasteModel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class AutoMixStage3Test {
    private data class MockTrack(
        val id: String,
        val artist: String,
        val bpm: Double,
        val key: CamelotKey,
    )

    @Test
    fun djAutoMixModeChainsCompatibleBpmAndHarmonicKeys() {
        val tracks =
            listOf(
                MockTrack("t1", "artist_a", 128.0, CamelotKey(5, 'A')),
                MockTrack("t2", "artist_b", 88.0, CamelotKey(11, 'A')),  // далеко по BPM и конфликт тональности
                MockTrack("t3", "artist_c", 148.0, CamelotKey(10, 'B')), // далеко по BPM
                MockTrack("t4", "artist_d", 126.0, CamelotKey(6, 'A')),  // идеально по BPM (±1.5%) и Camelot ADJACENT
                MockTrack("t5", "artist_e", 124.0, CamelotKey(6, 'B')),  // идеально за t4 (PERFECT Camelot)
            )

        val ordered =
            WaveTasteModel.smoothSequenceByEnergyAndArtist(
                items = tracks,
                artistKeyOf = { it.artist },
                bpmOf = { it.bpm },
                keyOf = { it.key },
                djAutoMixMode = true,
            )

        assertEquals("t1", ordered[0].id)
        assertEquals("t4 should follow t1 (128 -> 126 BPM, 5A -> 6A)", "t4", ordered[1].id)
        assertEquals("t5 should follow t4 (126 -> 124 BPM, 6A -> 6B)", "t5", ordered[2].id)
        // Ни один артист не идёт подряд
        for (i in 1 until ordered.size) {
            assertNotEquals(ordered[i - 1].artist, ordered[i].artist)
        }
    }

    @Test
    fun djAutoMixModeRecognizesHalfDoubleOctaveBpmMatch() {
        val tracks =
            listOf(
                MockTrack("t1", "artist_a", 140.0, CamelotKey(8, 'A')),
                MockTrack("t2", "artist_b", 105.0, CamelotKey(2, 'A')),
                MockTrack("t3", "artist_c", 71.0, CamelotKey(8, 'A')), // 71 * 2 = 142 BPM (~1.4% от 140) + PERFECT key
            )

        val ordered =
            WaveTasteModel.smoothSequenceByEnergyAndArtist(
                items = tracks,
                artistKeyOf = { it.artist },
                bpmOf = { it.bpm },
                keyOf = { it.key },
                djAutoMixMode = true,
            )

        assertEquals("t1", ordered[0].id)
        assertEquals("71 BPM (half-time 142) should chain right after 140 BPM", "t3", ordered[1].id)
        assertTrue(abs(ordered[0].bpm / (ordered[1].bpm * 2.0) - 1.0) <= 0.065)
    }

    @Test
    fun lookaheadOptimizerPromotesMatchingBpmAndKeyCandidateToNextSlot() {
        fun sig(
            id: String,
            bpm: Float,
            key: CamelotKey,
        ): TrackAcousticSignature {
            val win =
                WindowAcousticAnalysis(
                    startMs = 0L,
                    endMs = 24_000L,
                    audibleStartMs = 0L,
                    audibleEndMs = 24_000L,
                    energyAnchorMs = 2_000L,
                    meanRmsDb = -12f,
                    energyProfile = FloatArray(40) { 0.7f },
                    grid = BeatGrid(bpm = bpm, firstDownbeatMs = 0.0, confidence = 0.86f, barConfidence = 0.8f),
                    camelotKey = key,
                    keyConfidence = 0.8f,
                )
            return TrackAcousticSignature(id, 180_000L, intro = win, outro = win, vocals = emptyList())
        }

        val current = sig("cur", 128f, CamelotKey(5, 'A'))
        // i+1 = 95 BPM (плохой стык), i+2 = тот же артист, i+3 = 130 BPM + 6A (идеальный DJ-стык!)
        val upcoming =
            listOf(
                AutoMixQueueCandidate(queueIndex = 1, songId = "bad", artistKey = "artist_b", signature = sig("bad", 95f, CamelotKey(11, 'A'))),
                AutoMixQueueCandidate(queueIndex = 2, songId = "same_art", artistKey = "artist_a", signature = sig("same_art", 128f, CamelotKey(5, 'A'))),
                AutoMixQueueCandidate(queueIndex = 3, songId = "match", artistKey = "artist_c", signature = sig("match", 130f, CamelotKey(6, 'A'))),
            )
        val promoted =
            AutoMixTransitionPlanner.selectBestNextIndex(
                currentSignature = current,
                currentArtistKey = "artist_a",
                upcoming = upcoming,
            )
        assertEquals(3, promoted)

        // Если i+1 уже отлично подходит (127 BPM, 5A) — перестановка не выполняется
        val alreadyGood =
            listOf(
                AutoMixQueueCandidate(queueIndex = 1, songId = "good", artistKey = "artist_b", signature = sig("good", 127f, CamelotKey(5, 'A'))),
                AutoMixQueueCandidate(queueIndex = 2, songId = "other", artistKey = "artist_c", signature = sig("other", 128f, CamelotKey(5, 'B'))),
            )
        val noSwap =
            AutoMixTransitionPlanner.selectBestNextIndex(
                currentSignature = current,
                currentArtistKey = "artist_a",
                upcoming = alreadyGood,
            )
        assertEquals(null, noSwap)

        // Полная перестановка окна (как в VK-волне): 93 -> 157 -> 130 -> 133 -> 96 должна собраться в плавную DJ-цепочку от 128 BPM!
        val unsortedVkWindow =
            listOf(
                AutoMixQueueCandidate(1, "vk1", "art_1", sig("vk1", 93f, CamelotKey(11, 'A'))),
                AutoMixQueueCandidate(2, "vk2", "art_2", sig("vk2", 157f, CamelotKey(2, 'B'))),
                AutoMixQueueCandidate(3, "vk3", "art_3", sig("vk3", 130f, CamelotKey(6, 'A'))),
                AutoMixQueueCandidate(4, "vk4", "art_4", sig("vk4", 133f, CamelotKey(6, 'B'))),
                AutoMixQueueCandidate(5, "vk5", "art_5", sig("vk5", 96f, CamelotKey(10, 'A'))),
            )
        val chainedOrder =
            AutoMixTransitionPlanner.orderUpcomingWindow(
                anchorSignature = current,
                anchorArtistKey = "artist_a",
                upcoming = unsortedVkWindow,
            )
        assertTrue("Unsorted VK window must be reordered into a DJ chain", chainedOrder != null)
        assertEquals("130 BPM (6A) must come first after 128 BPM (5A)", 3, chainedOrder!![0])
        assertEquals("133 BPM (6B) must follow 130 BPM (6A)", 4, chainedOrder[1])
    }
}
