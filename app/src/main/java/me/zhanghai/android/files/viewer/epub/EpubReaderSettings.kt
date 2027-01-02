package me.zhanghai.android.files.viewer.epub

import android.content.Context
import androidx.core.content.edit

enum class EpubPageMode {
    SLIDE,
    COVER,
    SCROLL
}

enum class EpubThemePreset(
    val bgHex: String?,
    val fgHex: String?,
    val accentHex: String?,
    val isDark: Boolean?
) {
    SYSTEM(null, null, null, null),
    PAPER_WHITE("#FFFFFF", "#1F1F1F", "#1A73E8", false),
    WARM_SEPIA("#F5ECD7", "#3B2F21", "#8C5A2B", false),
    PARCHMENT("#EFE4C9", "#382C1E", "#7C4D25", false),
    EYE_GREEN("#CCE8CF", "#1F3322", "#2E7D32", false),
    NIGHT_GRAY("#1C1D20", "#D1D5DB", "#8AB4F8", true),
    AMOLED_BLACK("#000000", "#C4C7CE", "#8AB4F8", true)
}

data class EpubReaderConfig(
    val pageMode: EpubPageMode = EpubPageMode.SLIDE,
    val themePreset: EpubThemePreset = EpubThemePreset.SYSTEM,
    val fontSizePercent: Int = 110,
    val lineHeight: Float = 1.75f,
    val paragraphSpacingEm: Float = 0.6f,
    val horizontalMarginDp: Int = 20,
    val fontWeight: Int = 400,
    val showHeaderFooter: Boolean = true,
    val keepScreenOn: Boolean = false,
    val volumeKeyPaging: Boolean = true,
    val brightnessOverride: Float = -1f, // < 0 means follow system
    val customFontName: String? = null
)

object EpubReaderPrefs {
    private const val PREF_NAME = "epub_reader_prefs"
    private const val KEY_PAGE_MODE = "page_mode"
    private const val KEY_THEME = "theme_preset"
    private const val KEY_FONT_SIZE = "font_size_percent"
    private const val KEY_LINE_HEIGHT = "line_height"
    private const val KEY_PARA_SPACING = "para_spacing"
    private const val KEY_MARGIN_DP = "margin_dp"
    private const val KEY_FONT_WEIGHT = "font_weight"
    private const val KEY_HEADER_FOOTER = "show_header_footer"
    private const val KEY_KEEP_SCREEN_ON = "keep_screen_on"
    private const val KEY_VOLUME_PAGING = "volume_key_paging"
    private const val KEY_BRIGHTNESS = "brightness_override"
    private const val KEY_CUSTOM_FONT_NAME = "custom_font_name"

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)

    fun load(context: Context): EpubReaderConfig {
        val p = prefs(context)
        val pageMode = runCatching {
            EpubPageMode.valueOf(p.getString(KEY_PAGE_MODE, EpubPageMode.SLIDE.name)!!)
        }.getOrDefault(EpubPageMode.SLIDE)
        val themePreset = runCatching {
            EpubThemePreset.valueOf(p.getString(KEY_THEME, EpubThemePreset.SYSTEM.name)!!)
        }.getOrDefault(EpubThemePreset.SYSTEM)
        return EpubReaderConfig(
            pageMode = pageMode,
            themePreset = themePreset,
            fontSizePercent = p.getInt(KEY_FONT_SIZE, 110).coerceIn(70, 220),
            lineHeight = p.getFloat(KEY_LINE_HEIGHT, 1.75f).coerceIn(1.25f, 2.5f),
            paragraphSpacingEm = p.getFloat(KEY_PARA_SPACING, 0.6f).coerceIn(0.2f, 1.5f),
            horizontalMarginDp = p.getInt(KEY_MARGIN_DP, 20).coerceIn(8, 40),
            fontWeight = p.getInt(KEY_FONT_WEIGHT, 400).coerceIn(300, 700),
            showHeaderFooter = p.getBoolean(KEY_HEADER_FOOTER, true),
            keepScreenOn = p.getBoolean(KEY_KEEP_SCREEN_ON, false),
            volumeKeyPaging = p.getBoolean(KEY_VOLUME_PAGING, true),
            brightnessOverride = p.getFloat(KEY_BRIGHTNESS, -1f),
            customFontName = p.getString(KEY_CUSTOM_FONT_NAME, null)
        )
    }

    fun save(context: Context, config: EpubReaderConfig) {
        prefs(context).edit {
            putString(KEY_PAGE_MODE, config.pageMode.name)
            putString(KEY_THEME, config.themePreset.name)
            putInt(KEY_FONT_SIZE, config.fontSizePercent)
            putFloat(KEY_LINE_HEIGHT, config.lineHeight)
            putFloat(KEY_PARA_SPACING, config.paragraphSpacingEm)
            putInt(KEY_MARGIN_DP, config.horizontalMarginDp)
            putInt(KEY_FONT_WEIGHT, config.fontWeight)
            putBoolean(KEY_HEADER_FOOTER, config.showHeaderFooter)
            putBoolean(KEY_KEEP_SCREEN_ON, config.keepScreenOn)
            putBoolean(KEY_VOLUME_PAGING, config.volumeKeyPaging)
            putFloat(KEY_BRIGHTNESS, config.brightnessOverride)
            if (config.customFontName != null) {
                putString(KEY_CUSTOM_FONT_NAME, config.customFontName)
            } else {
                remove(KEY_CUSTOM_FONT_NAME)
            }
        }
    }
}
