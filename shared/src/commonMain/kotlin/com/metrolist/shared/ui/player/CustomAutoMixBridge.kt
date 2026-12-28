package com.metrolist.shared.ui.player

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/**
 * Мост состояния DJ-автомикса (Volna AutoMix) между `androidApp` и общим UI плеера в `shared`.
 */
object CustomAutoMixBridge {
    const val PHASE_IDLE = "IDLE"
    const val PHASE_PREPARING = "PREPARING"
    const val PHASE_ARMED = "ARMED"
    const val PHASE_MIXING = "MIXING"

    var enabled by mutableStateOf(false)
    var phaseKind by mutableStateOf(PHASE_IDLE)
    var nextSongId by mutableStateOf<String?>(null)
    var nextTitle by mutableStateOf<String?>(null)
    var nextThumbnailUrl by mutableStateOf<String?>(null)
    var cueOutMs by mutableLongStateOf(0L)
    var overlapMs by mutableLongStateOf(0L)
    var techniqueLabel by mutableStateOf("")
    var mixProgress by mutableFloatStateOf(0f)
    var metaBadge by mutableStateOf<String?>(null)
    var onToggleAutoMix: (() -> Unit)? = null
}
