/*
 * SPDX-FileCopyrightText: The Yasvara Project
 * SPDX-License-Identifier: Apache-2.0
 */
package org.yasvara.rekam.core

/**
 * How the user wants Rekam's controller: the preview's cost and size, and which sections it shows.
 * Packed into one int for the engine's state; 0 reads as the defaults.
 */
data class InterfaceSettings(
    val preview: Boolean = true,
    /** Frames a second; [PREVIEW_DISPLAY] follows the display. */
    val previewFps: Int = 30,
    val previewSize: Int = SIZE_MEDIUM,
    val storage: Boolean = true,
    val scenes: Boolean = true,
    val mixer: Boolean = true,
    /** Rekam's own windows appear in screenshots, mirrors and recordings too. */
    val showInCapture: Boolean = false,
) {
    fun pack(): Int =
        MARKER or bit(preview, 0) or bit(storage, 1) or bit(scenes, 2) or bit(mixer, 3) or
            (previewSize.coerceIn(SIZE_SMALL, SIZE_LARGE) shl 4) or (validFps(previewFps) shl 8) or bit(showInCapture, 17)

    companion object {
        const val SIZE_SMALL = 0
        const val SIZE_MEDIUM = 1
        const val SIZE_LARGE = 2
        const val PREVIEW_DISPLAY = 0
        /** Settings.Global: 1 while controls may show in captures, read by every app hosting them. */
        const val SHOW_IN_CAPTURE_SETTING = "rekam_show_in_capture"
        val PREVIEW_FPS = intArrayOf(15, 30, 60, PREVIEW_DISPLAY)
        private const val MARKER = 1 shl 16
        private const val DEFAULT_FPS = 30

        fun unpack(v: Int): InterfaceSettings {
            if (v and MARKER == 0) return InterfaceSettings()
            return InterfaceSettings(
                preview = v and 1 != 0,
                storage = v and 2 != 0,
                scenes = v and 4 != 0,
                mixer = v and 8 != 0,
                previewSize = ((v shr 4) and 0xf).coerceIn(SIZE_SMALL, SIZE_LARGE),
                previewFps = validFps((v shr 8) and 0xff),
                showInCapture = v and (1 shl 17) != 0,
            )
        }

        private fun validFps(fps: Int) = if (fps in PREVIEW_FPS) fps else DEFAULT_FPS

        private fun bit(on: Boolean, at: Int) = if (on) 1 shl at else 0
    }
}
