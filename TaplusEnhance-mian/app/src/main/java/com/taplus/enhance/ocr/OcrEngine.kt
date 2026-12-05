package com.taplus.enhance.ocr

import android.content.Context
import android.graphics.Bitmap

/**
 * Modular OCR abstraction. Every engine — system, bundled, or a future network/remote
 * one — implements this and returns the same plain-text lines. Callers never branch on
 * engine type: they get an [OcrEngine], call [OcrEngine.read], and use the lines.
 */
interface OcrEngine {
    /** Stable id, also the Settings key suffix used to select/enable the engine. */
    val id: String
    /** Human-readable name, shown in settings. */
    val title: String
    /** True when this engine can currently run (library present, model ready, etc.). */
    fun available(context: Context): Boolean
    /**
     * Read text lines from a crop. Implementations own their own retry/upscale policy.
     * Never throws; returns null when nothing could be read.
     */
    fun read(bitmap: Bitmap, context: Context): List<String>?
}

/** Registry of engines. Adding a new engine is one [register] call — no hook changes. */
object OcrEngines {
    private val engines = linkedMapOf<String, OcrEngine>()

    fun register(engine: OcrEngine) {
        engines[engine.id] = engine
    }

    fun all(): List<OcrEngine> = engines.values.toList()

    fun find(id: String?): OcrEngine? = id?.let { engines[it] }

    /** The default/fallback engine — always the system one. */
    fun system(): OcrEngine? = engines[SYSTEM_ID]

    /**
     * The active external text engine. [preferredId] comes from Settings; when it is
     * unset or unavailable we fall back to the bundled engine, then to none (system only).
     */
    fun active(context: Context, preferredId: String?): OcrEngine? {
        val chosen = find(preferredId)?.takeIf { it.available(context) }
        if (chosen != null) return chosen
        return find("ppocrv5")?.takeIf { it.available(context) }
    }

    const val SYSTEM_ID = "system"
}