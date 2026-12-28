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
}
