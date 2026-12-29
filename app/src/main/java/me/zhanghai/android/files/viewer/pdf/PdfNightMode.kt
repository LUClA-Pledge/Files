/*
 * Copyright (c) 2026 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.viewer.pdf

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorMatrix

/**
 * Night-mode rendering options for PDF pages applied via GPU [ColorFilter] without re-rendering
 * underlying bitmaps.
 */
enum class PdfNightMode {
    /** Original PDF colors on white paper. */
    OFF,
    /**
     * Soft lightness inversion combined with a 180-degree hue rotation around the neutral gray
     * axis: maps white paper to soft dark gray (#121212) and black ink to soft white (#E8E8E8)
     * while preserving the hue of colored highlights, charts, and images.
     */
    SMART_INVERT,
    /** Pure RGB color inversion (white -> pure black, black -> pure white) for max OLED contrast. */
    PURE_INVERT;

    val isEnabled: Boolean
        get() = this != OFF

    val pagePlaceholderColor: Color
        get() = when (this) {
            OFF -> Color.White
            SMART_INVERT -> Color(0xFF121212)
            PURE_INVERT -> Color.Black
        }

    val colorFilter: ColorFilter?
        get() = when (this) {
            OFF -> null
            SMART_INVERT -> SMART_INVERT_FILTER
            PURE_INVERT -> PURE_INVERT_FILTER
        }

    companion object {
        // Maps white (255,255,255) -> (18,18,18) and black (0,0,0) -> (232,232,232)
        // with 180-degree hue rotation so chromatic colors keep their original hue.
        private const val SMART_SCALE = (232f - 18f) / 255f
        private const val SMART_DIAG = SMART_SCALE / 3f
        private const val SMART_OFF_DIAG = -2f * SMART_SCALE / 3f
        private const val SMART_OFFSET = 232f

        private val SMART_INVERT_FILTER = ColorFilter.colorMatrix(
            ColorMatrix(
                floatArrayOf(
                    SMART_DIAG, SMART_OFF_DIAG, SMART_OFF_DIAG, 0f, SMART_OFFSET,
                    SMART_OFF_DIAG, SMART_DIAG, SMART_OFF_DIAG, 0f, SMART_OFFSET,
                    SMART_OFF_DIAG, SMART_OFF_DIAG, SMART_DIAG, 0f, SMART_OFFSET,
                    0f, 0f, 0f, 1f, 0f
                )
            )
        )

        private val PURE_INVERT_FILTER = ColorFilter.colorMatrix(
            ColorMatrix(
                floatArrayOf(
                    -1f, 0f, 0f, 0f, 255f,
                    0f, -1f, 0f, 0f, 255f,
                    0f, 0f, -1f, 0f, 255f,
                    0f, 0f, 0f, 1f, 0f
                )
            )
        )
    }
}
