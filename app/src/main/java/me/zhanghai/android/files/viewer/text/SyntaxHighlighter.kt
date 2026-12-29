/*
 * Copyright (c) 2026 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.viewer.text

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import org.json.JSONArray
import org.json.JSONObject

/**
 * Lightweight zero-dependency syntax highlighter for common source code and config formats.
 */
object SyntaxHighlighter {
    private data class Palette(
        val keyword: Color,
        val string: Color,
        val comment: Color,
        val number: Color,
        val tagOrKey: Color,
        val type: Color
    )

    private val lightPalette = Palette(
        keyword = Color(0xFF0033B3),
        string = Color(0xFF067D17),
        comment = Color(0xFF8C8C8C),
        number = Color(0xFF1750EB),
        tagOrKey = Color(0xFF871094),
        type = Color(0xFF00627A)
    )

    private val darkPalette = Palette(
        keyword = Color(0xFFCF8E6D),
        string = Color(0xFF6AAB73),
        comment = Color(0xFF7A7E85),
        number = Color(0xFF2AACB8),
        tagOrKey = Color(0xFFC77DBB),
        type = Color(0xFF56A8F5)
    )

    private val cStyleKeywords = setOf(
        "abstract", "as", "async", "await", "boolean", "break", "byte", "case", "catch", "char",
        "class", "companion", "const", "continue", "data", "default", "do", "double", "else",
        "enum", "export", "extends", "extern", "false", "final", "finally", "float", "for", "from",
        "fun", "function", "goto", "if", "implements", "import", "in", "inline", "int", "interface",
        "internal", "is", "lateinit", "let", "long", "match", "mut", "namespace", "new", "null",
        "object", "open", "operator", "override", "package", "private", "protected", "pub",
        "public", "return", "sealed", "short", "signed", "sizeof", "static", "struct", "super",
        "suspend", "switch", "template", "this", "throw", "throws", "true", "try", "type",
        "typealias", "typeof", "typedef", "undefined", "unsigned", "use", "using", "val", "var",
        "virtual", "void", "volatile", "when", "where", "while", "yield", "def", "elif", "except",
        "lambda", "None", "True", "False", "pass", "raise", "with", "select", "SELECT", "FROM",
        "WHERE", "INSERT", "INTO", "UPDATE", "DELETE", "CREATE", "TABLE", "INDEX", "DROP", "JOIN",
        "LEFT", "RIGHT", "INNER", "OUTER", "ORDER", "GROUP", "BY", "HAVING", "LIMIT", "VALUES",
        "AND", "OR", "NOT", "NULL", "PRIMARY", "KEY", "TEXT", "INTEGER", "REAL", "BLOB"
    )

    private val tokenRegex = Regex(
        """(//[^\n]*|/\*[\s\S]*?\*/|#[^\n]*|"(?:\\.|[^"\\])*"|'(?:\\.|[^'\\])*'|\b0[xX][0-9a-fA-F]+\b|\b\d+(?:\.\d+)?\b|</?[A-Za-z_][\w:.-]*|/?\s*>|\b[A-Za-z_][A-Za-z0-9_]*\b)"""
    )

    fun isHighlightableExtension(extension: String): Boolean =
        extension.lowercase() in setOf(
            "kt", "kts", "java", "c", "h", "cpp", "cc", "hpp", "cs", "go", "rs", "py", "js", "jsx",
            "ts", "tsx", "json", "xml", "html", "htm", "css", "scss", "yaml", "yml", "toml",
            "ini", "conf", "properties", "prop", "sh", "bash", "zsh", "sql", "gradle", "md", "mkd"
        )

    fun highlight(
        text: String,
        extension: String,
        isDark: Boolean,
        searchQuery: String = ""
    ): AnnotatedString {
        // Avoid expensive regex tokenization on huge texts; search highlight still works.
        if (text.length > 200_000) {
            return buildAnnotatedString {
                append(text)
                applySearchHighlights(text, searchQuery, isDark)
            }
        }
        val palette = if (isDark) darkPalette else lightPalette
        val ext = extension.lowercase()
        val isHashCommentLang = ext in setOf("py", "sh", "bash", "zsh", "yaml", "yml", "toml", "ini", "conf", "properties", "prop")
        val isJson = ext == "json"
        val isMarkup = ext in setOf("xml", "html", "htm", "svg")

        return buildAnnotatedString {
            append(text)
            for (match in tokenRegex.findAll(text)) {
                val token = match.value
                val start = match.range.first
                val end = match.range.last + 1
                val style = when {
                    token.startsWith("//") || token.startsWith("/*") ->
                        SpanStyle(color = palette.comment, fontStyle = FontStyle.Italic)
                    token.startsWith("#") && isHashCommentLang ->
                        SpanStyle(color = palette.comment, fontStyle = FontStyle.Italic)
                    token.startsWith("\"") || token.startsWith("'") -> {
                        val isJsonKey = isJson && isFollowedByColon(text, end)
                        SpanStyle(color = if (isJsonKey) palette.tagOrKey else palette.string)
                    }
                    isMarkup && (token.startsWith("<") || token.endsWith(">")) ->
                        SpanStyle(color = palette.keyword, fontWeight = FontWeight.Medium)
                    token[0].isDigit() ->
                        SpanStyle(color = palette.number)
                    token in cStyleKeywords ->
                        SpanStyle(color = palette.keyword, fontWeight = FontWeight.Medium)
                    token[0].isUpperCase() && token.any { it.isLowerCase() } ->
                        SpanStyle(color = palette.type)
                    else -> null
                }
                if (style != null) {
                    addStyle(style, start, end)
                }
            }
            applySearchHighlights(text, searchQuery, isDark)
        }
    }

    private fun AnnotatedString.Builder.applySearchHighlights(
        text: String,
        query: String,
        isDark: Boolean
    ) {
        if (query.isEmpty()) {
            return
        }
        val bg = if (isDark) Color(0xFF6B5B00) else Color(0xFFFFEB3B)
        val fg = if (isDark) Color.White else Color.Black
        val style = SpanStyle(background = bg, color = fg, fontWeight = FontWeight.Bold)
        var index = text.indexOf(query, ignoreCase = true)
        var hits = 0
        while (index >= 0 && hits < 2000) {
            addStyle(style, index, index + query.length)
            index = text.indexOf(query, startIndex = index + query.length, ignoreCase = true)
            hits++
        }
    }

    private fun isFollowedByColon(text: String, startIndex: Int): Boolean {
        var i = startIndex
        while (i < text.length && text[i].isWhitespace()) {
            i++
        }
        return i < text.length && text[i] == ':'
    }

    fun tryFormatJson(raw: String): String? {
        val trimmed = raw.trim()
        return runCatching {
            when {
                trimmed.startsWith("{") -> JSONObject(trimmed).toString(2)
                trimmed.startsWith("[") -> JSONArray(trimmed).toString(2)
                else -> null
            }
        }.getOrNull()
    }
}
