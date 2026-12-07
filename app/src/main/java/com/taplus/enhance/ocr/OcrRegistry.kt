package com.taplus.enhance.ocr

/** Registers every available text engine. Adding a new engine = one line here. */
object OcrRegistry {
    @Volatile private var done = false

    fun install() {
        if (done) return
        synchronized(this) {
            if (done) return
            OcrEngines.register(PPOcrEngine)
            // Future engines (network/remote, other bundled versions) register here:
            // OcrEngines.register(NetworkOcrEngine)
            done = true
        }
    }
}