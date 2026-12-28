package io.github.sparkcyf.voicesipagent.app

import android.content.Context
import ai.moonshine.voice.MicTranscriber

object MoonshineArabicModel {
    fun ensureLoaded(context: Context) {
        val mic = MicTranscriber(context)
            .language("ar")
            .modelArch(1)
        mic.load()
    }
}
