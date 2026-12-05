package com.onetv.core.player

import com.onetv.model.AudioPassthroughMode
import com.onetv.model.DvColorMode
import com.onetv.model.PlayerSettings

internal data class PlaybackPipelineKey(
    val dv: DvColorMode, val audio: AudioPassthroughMode,
    val hardwareDecode: Boolean, val bufferMs: Int
)

internal fun PlayerSettings.pipelineKey() = PlaybackPipelineKey(
    dvColorMode, audioOutputMode, preferHardwareDecode, bufferMaxMs.coerceIn(20_000, 60_000)
)
