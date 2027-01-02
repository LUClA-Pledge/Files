package me.zhanghai.android.files.viewer.converter

import java.io.BufferedReader
import java.io.Reader
import java.io.StringReader

enum class SplitPreset {
    AUTO,
    STANDARD_ONLY,
    INCLUDE_NUMERIC,
    NONE,
    CUSTOM_REGEX
}

/**
 * Line-indexed chapter span produced by Pass 1 so Pass 2 can stream lines directly into the
 * output ZIP without keeping the full book text in memory or seeking raw byte offsets.
 */
data class ChapterSpan(
    val title: String,
    val startLine: Int,
    val bodyStartLine: Int,
    val endLineExclusive: Int,
    val charCount: Int
)

data class SplitPlan(
    val chapters: List<ChapterSpan>,
    val totalLines: Int,
    val totalChars: Int,
    val usedInlineBreakExpansion: Boolean
)

/**
 * Two-pass line-indexed chapter splitter for TXT novels and plain text documents.
 *
 * Defenses built in:
 * - Three-tier regex hierarchy (high-confidence -> decorated/variant -> fallback numeric)
 * - Leading plain-text TOC block isolation (>= 5 consecutive empty/near-empty titles near top)
 * - Sequence-number continuity filter that ONLY merges anomalous titles when followed by short
 *   body text (< 200 chars), preserving volume resets ("Volume 2 Chapter 1"), missing chapters,
 *   and combined chapters ("Chapter 214-215")
 * - Inline chapter-break expansion for compressed single-line TXT files
 * - Fixed-length (~15,000 chars) fallback split for unchaptered large files
 */
object ChapterSplitter {

    private const val MAX_TITLE_LENGTH = 48
    private const val SHORT_BODY_THRESHOLD = 200
    private const val EMPTY_SHELL_THRESHOLD = 15
    private const val FALLBACK_CHUNK_CHARS = 15_000
    private const val FALLBACK_TRIGGER_CHARS = 18_000

    private val DECORATION_CHARS = setOf(
        '=', '*', '-', '—', '–', '_', '~', '·', '•', '☆', '★', '◆', '◇', '●', '○', '■', '□', '※',
        '【', '】', '《', '》', '「', '」', '『', '』', '[', ']', '#', '|', '｜', '　', ' ', '\t', '、'
    )

    private val NUM_TOKEN = "[0-9０-９零〇○一二两兩三四五六七八九十百千万萬壹贰貳叁參肆伍陆陸柒捌玖拾佰仟]+"
    private val ROMAN_TOKEN = "[IVXLCDMivxlcdm]{1,7}"

    // Tier 1: High-confidence standard chapter / volume / prologue / epilogue headings.
    private val TIER1_ZH_CHAPTER = Regex(
        """^(?:第\s*(?:$NUM_TOKEN(?:\s+$NUM_TOKEN)*)\s*[章节回卷部篇集幕话話折辑輯](?:\s*[-—~到至]\s*$NUM_TOKEN\s*[章节回卷部篇集幕话話折辑輯]?)?)(?:\s*[:：、.\-—]\s*|\s+|$)(.*)$"""
    )
    private val TIER1_ZH_VOLUME_CHAPTER = Regex(
        """^(?:(?:卷|部|篇)\s*$NUM_TOKEN|[上中下外前后前後]卷)(?:\s+.*|$)"""
    )
    private val TIER1_ZH_SPECIAL = Regex(
        """^(?:序|序章|序言|自序|楔子|引子|引言|前言|导语|導語|内容简介|內容簡介|尾声|尾聲|终章|終章|大结局|大結局|番外|外传|外傳|后记|後記|完本感言|作品相关|作品相關|本纪|本紀|世家|列传|列傳)(?:\s*$NUM_TOKEN)?(?:\s*[:：、.\-—\s].*|$)"""
    )
    private val TIER1_EN_CHAPTER = Regex(
        """^(?:Chapter|Ch\.?|Part|Section|Book|Volume|Vol\.?|Act|Episode|Ep\.?)\s+(?:[0-9]+|$ROMAN_TOKEN)(?:\s*[:.\-—]\s*|\s+|$).*$""",
        RegexOption.IGNORE_CASE
    )
    private val TIER1_EN_SPECIAL = Regex(
        """^(?:Prologue|Epilogue|Interlude|Appendix|Afterword|Foreword|Preface)(?:\s*[:.\-—\s].*|$)""",
        RegexOption.IGNORE_CASE
    )

    // Tier 2: Common web-novel / light-novel variants (matched after stripping outer decorations).
    private val TIER2_ZH_SHORT = Regex(
        """^(?:正文\s*(?:第?$NUM_TOKEN[章节回]?|$NUM_TOKEN)|$NUM_TOKEN\s*[章节回话話](?:\s+.*|$)|章\s*$NUM_TOKEN(?:\s+.*|$)|(?:幕间|幕間|间章|間章|断章|斷章|闲话|閒話|特典|SS)(?:\s*[:：、.\-—\s].*|$))""",
        RegexOption.IGNORE_CASE
    )
    private val TIER2_BRACKETED_DI = Regex(
        """^第\s*[\[【(（]\s*$NUM_TOKEN\s*[\]】)）]\s*[章节回卷部篇集话話](?:\s+.*|$)"""
    )

    // Tier 3: Weak / numeric-only / diary headings (only enabled when Tier 1+2 fail or requested).
    private val TIER3_NUMERIC = Regex(
        """^(?:(?:[0-9０-９]{1,4})\s*[.、:：\s]\s*\S.*|(?:[一二三四五六七八九十百千]{1,5})\s*[、.]\s*\S.*|[(（\[【]\s*(?:[0-9０-９]{1,4}|[一二三四五六七八九十]{1,4})\s*[)）\]】](?:\s*\S.*|$)|No\.?\s*[0-9]{1,4}(?:\s+.*|$)|$ROMAN_TOKEN(?:\s*[.\-—:]\s*\S.*|$))""",
        RegexOption.IGNORE_CASE
    )
    private val TIER3_DIARY = Regex(
        """^(?:Day\s*[0-9]{1,4}|第\s*$NUM_TOKEN\s*天|[0-9]{4}\s*[年/\-.]\s*[0-9]{1,2}\s*[月/\-.]\s*[0-9]{1,2}\s*日?)(?:\s+.*|$)""",
        RegexOption.IGNORE_CASE
    )

    // Inline chapter marker for compressed single-line TXT files.
    private val INLINE_CHAPTER_MARKER = Regex(
        """(?<=[\s　。！？…」”】\)）])(第\s*$NUM_TOKEN\s*[章节回卷话話](?:[^\r\n。！？]{0,24}))"""
    )

    private val EXTRACT_NUM_REGEX = Regex(
        """(?:第\s*[\[【(（]?|Chapter\s+|Ch\.?\s+|Part\s+|Section\s+|Book\s+|Volume\s+|Vol\.?\s+|Act\s+|Episode\s+|Ep\.?\s+|No\.?\s*|章\s*|卷\s*|^[(（\[【]?)([0-9０-９零〇○一二两兩三四五六七八九十百千万萬壹贰貳叁參肆伍陆陸柒捌玖拾佰仟]+|$ROMAN_TOKEN)""",
        RegexOption.IGNORE_CASE
    )

    private data class Candidate(
        val lineIndex: Int,
        val rawTitle: String,
        val cleanTitle: String,
        val tier: Int,
        val sequenceNumber: Int?
    )

    /**
     * Pass 1: Streams lines from [openReader] once to build a validated [SplitPlan].
     */
    fun analyze(
        openReader: () -> BufferedReader,
        fallbackTitle: String,
        preset: SplitPreset = SplitPreset.AUTO,
        customRegexPattern: String? = null
    ): SplitPlan {
        val customRegex = if (preset == SplitPreset.CUSTOM_REGEX && !customRegexPattern.isNullOrBlank()) {
            runCatching { Regex(customRegexPattern) }.getOrNull()
        } else {
            null
        }

        // First scan: collect line counts, char counts, and candidate headings across tiers.
        var totalLines = 0
        var totalChars = 0
        val lineCharCounts = IntArrayList()
        val tier1And2Candidates = ArrayList<Candidate>()
        val tier3Candidates = ArrayList<Candidate>()
        val customCandidates = ArrayList<Candidate>()

        openReader().use { reader ->
            var line = reader.readLine()
            while (line != null) {
                val trimmed = line.trim()
                val charCount = trimmed.length
                lineCharCounts.add(charCount)
                totalChars += charCount

                if (preset != SplitPreset.NONE && trimmed.isNotEmpty() && isPlausibleHeadingLine(trimmed)) {
                    if (customRegex != null) {
                        if (customRegex.containsMatchIn(trimmed)) {
                            val clean = stripDecorations(trimmed).ifBlank { trimmed }
                            customCandidates += Candidate(
                                lineIndex = totalLines,
                                rawTitle = trimmed,
                                cleanTitle = clean,
                                tier = 1,
                                sequenceNumber = extractSequenceNumber(clean)
                            )
                        }
                    } else {
                        val stripped = stripDecorations(trimmed)
                        val tier = classifyHeading(trimmed, stripped)
                        if (tier == 1 || tier == 2) {
                            tier1And2Candidates += Candidate(
                                lineIndex = totalLines,
                                rawTitle = trimmed,
                                cleanTitle = stripped.ifBlank { trimmed },
                                tier = tier,
                                sequenceNumber = extractSequenceNumber(stripped.ifBlank { trimmed })
                            )
                        } else if (tier == 3 && (preset == SplitPreset.INCLUDE_NUMERIC || preset == SplitPreset.AUTO)) {
                            tier3Candidates += Candidate(
                                lineIndex = totalLines,
                                rawTitle = trimmed,
                                cleanTitle = stripped.ifBlank { trimmed },
                                tier = 3,
                                sequenceNumber = extractSequenceNumber(stripped.ifBlank { trimmed })
                            )
                        }
                    }
                }

                totalLines++
                line = reader.readLine()
            }
        }

        if (totalLines == 0) {
            return SplitPlan(
                chapters = listOf(ChapterSpan(fallbackTitle, 0, 0, 0, 0)),
                totalLines = 0,
                totalChars = 0,
                usedInlineBreakExpansion = false
            )
        }

        // Detect compressed single-line TXT (very few newlines, large text, almost no line headings).
        val shouldTryInline = preset != SplitPreset.NONE &&
            preset != SplitPreset.CUSTOM_REGEX &&
            totalChars >= 6_000 &&
            totalLines < 30 &&
            tier1And2Candidates.size < 2

        if (shouldTryInline) {
            val inlinePlan = analyzeWithInlineExpansion(openReader, fallbackTitle, preset)
            if (inlinePlan != null && inlinePlan.chapters.size >= 2) {
                return inlinePlan
            }
        }

        val chosenCandidates: List<Candidate> = when (preset) {
            SplitPreset.NONE -> emptyList()
            SplitPreset.CUSTOM_REGEX -> customCandidates
            SplitPreset.STANDARD_ONLY -> tier1And2Candidates.filter { it.tier == 1 }
            SplitPreset.INCLUDE_NUMERIC -> (tier1And2Candidates + tier3Candidates).sortedBy { it.lineIndex }
            SplitPreset.AUTO -> {
                if (tier1And2Candidates.size >= 2) {
                    tier1And2Candidates
                } else if (tier1And2Candidates.isEmpty() && tier3Candidates.size >= 2) {
                    tier3Candidates
                } else if (tier1And2Candidates.size == 1 && totalChars > 6_000 && tier3Candidates.size >= 3) {
                    (tier1And2Candidates + tier3Candidates).sortedBy { it.lineIndex }
                } else {
                    tier1And2Candidates
                }
            }
        }

        val spans = buildValidatedSpans(
            candidates = chosenCandidates,
            lineCharCounts = lineCharCounts,
            totalLines = totalLines,
            totalChars = totalChars,
            fallbackTitle = fallbackTitle,
            allowLengthFallback = preset != SplitPreset.NONE
        )

        return SplitPlan(
            chapters = spans,
            totalLines = totalLines,
            totalChars = totalChars,
            usedInlineBreakExpansion = false
        )
    }

    /**
     * Wraps a reader to expand inline chapter markers into separate lines when [SplitPlan.usedInlineBreakExpansion]
     * is true, ensuring Pass 1 and Pass 2 see identical line numbers.
     */
    fun wrapReaderForPlan(rawReader: BufferedReader, plan: SplitPlan): BufferedReader {
        if (!plan.usedInlineBreakExpansion) return rawReader
        val expanded = StringBuilder()
        rawReader.use { reader ->
            var line = reader.readLine()
            while (line != null) {
                val replaced = INLINE_CHAPTER_MARKER.replace(line) { m -> "\n${m.groupValues[1]}\n" }
                expanded.append(replaced).append('\n')
                line = reader.readLine()
            }
        }
        return BufferedReader(StringReader(expanded.toString()))
    }

    private fun analyzeWithInlineExpansion(
        openReader: () -> BufferedReader,
        fallbackTitle: String,
        preset: SplitPreset
    ): SplitPlan? {
        val expanded = StringBuilder()
        var markerHits = 0
        openReader().use { reader ->
            var line = reader.readLine()
            while (line != null) {
                val replaced = INLINE_CHAPTER_MARKER.replace(line) { m ->
                    markerHits++
                    "\n${m.groupValues[1]}\n"
                }
                expanded.append(replaced).append('\n')
                line = reader.readLine()
            }
        }
        if (markerHits < 2) return null
        val text = expanded.toString()
        val plan = analyze(
            openReader = { BufferedReader(StringReader(text)) },
            fallbackTitle = fallbackTitle,
            preset = preset
        )
        return plan.copy(usedInlineBreakExpansion = true)
    }

    private fun buildValidatedSpans(
        candidates: List<Candidate>,
        lineCharCounts: IntArrayList,
        totalLines: Int,
        totalChars: Int,
        fallbackTitle: String,
        allowLengthFallback: Boolean
    ): List<ChapterSpan> {
        if (candidates.isEmpty()) {
            return if (allowLengthFallback && totalChars > FALLBACK_TRIGGER_CHARS) {
                splitByCharCount(lineCharCounts, totalLines, fallbackTitle)
            } else {
                listOf(ChapterSpan(fallbackTitle, 0, 0, totalLines, totalChars))
            }
        }

        // Prefix sum of chars per line for O(1) body-length queries.
        val prefixChars = IntArray(totalLines + 1)
        for (i in 0 until totalLines) {
            prefixChars[i + 1] = prefixChars[i] + lineCharCounts[i]
        }
        fun bodyChars(startBodyLine: Int, endLineExclusive: Int): Int {
            if (startBodyLine >= endLineExclusive) return 0
            return prefixChars[endLineExclusive] - prefixChars[startBodyLine]
        }

        // Step 1: Isolate leading plain-text TOC block (>= 5 consecutive near-empty titles near start).
        var firstValidCandidateIdx = 0
        var tocEndLine = -1
        if (candidates.size >= 6) {
            var runStart = -1
            var runCount = 0
            val scanLimit = minOf(candidates.size - 1, 800)
            for (i in 0 until scanLimit) {
                val cur = candidates[i]
                val next = candidates[i + 1]
                // Only treat as TOC if it begins within the first 10% of the book.
                if (runStart < 0 && prefixChars[cur.lineIndex] > totalChars / 10) break
                val between = bodyChars(cur.lineIndex + 1, next.lineIndex)
                if (between < 30) {
                    if (runStart < 0) runStart = i
                    runCount++
                } else {
                    if (runCount >= 5) {
                        // candidates[i] is the first real chapter WITH body text; TOC ends right before it.
                        tocEndLine = candidates[i].lineIndex
                        firstValidCandidateIdx = i
                        break
                    }
                    runStart = -1
                    runCount = 0
                }
            }
            if (tocEndLine < 0 && runCount >= 5 && runStart >= 0) {
                // Entire scanned block was empty titles; leave last candidate as real start if body follows.
                val lastIdx = minOf(runStart + runCount, candidates.size - 1)
                tocEndLine = candidates[lastIdx - 1].lineIndex + 1
                firstValidCandidateIdx = lastIdx
            }
        }

        val working = candidates.subList(firstValidCandidateIdx, candidates.size).toMutableList()
        if (working.isEmpty()) {
            return if (allowLengthFallback && totalChars > FALLBACK_TRIGGER_CHARS) {
                splitByCharCount(lineCharCounts, totalLines, fallbackTitle)
            } else {
                listOf(ChapterSpan(fallbackTitle, 0, 0, totalLines, totalChars))
            }
        }

        // Step 2: Sequence-number continuity filter.
        // ONLY merge an anomalous candidate into the previous chapter when BOTH:
        // (a) its parsed number breaks monotonicity sharply, AND
        // (b) its following body text is short (< SHORT_BODY_THRESHOLD).
        // This preserves volume resets (e.g. "Volume 2 Chapter 1" followed by 2000+ chars),
        // missing chapters, and combined chapters.
        val filtered = ArrayList<Candidate>(working.size)
        for (i in working.indices) {
            val cur = working[i]
            val nextLine = if (i + 1 < working.size) working[i + 1].lineIndex else totalLines
            val curBodyLen = bodyChars(cur.lineIndex + 1, nextLine)

            val prev = filtered.lastOrNull()
            val prevNum = prev?.sequenceNumber
            val curNum = cur.sequenceNumber
            val nextNum = working.getOrNull(i + 1)?.sequenceNumber

            val isAnomalousNumber = if (prevNum != null && curNum != null) {
                val droppedBack = curNum <= prevNum && curNum != 1
                val spikedAndReturned = nextNum != null &&
                    nextNum >= prevNum &&
                    nextNum - prevNum <= 5 &&
                    (curNum < prevNum || curNum > nextNum + 5)
                droppedBack || spikedAndReturned
            } else {
                false
            }

            if (prev != null && isAnomalousNumber && curBodyLen < SHORT_BODY_THRESHOLD) {
                // Likely in-body false positive (e.g. "第一章" mentioned inside dialogue/narrative).
                continue
            }
            filtered += cur
        }

        // Step 3: Merge consecutive empty-shell headings (e.g. "第一卷" immediately followed by "第一章").
        val merged = ArrayList<ChapterSpan>(filtered.size + 1)

        // Preserve prologue / preface text before the first chapter (or isolated TOC block).
        val firstChapterLine = filtered.first().lineIndex
        val prefaceChars = bodyChars(0, firstChapterLine)
        if (firstChapterLine > 0 && prefaceChars >= 30) {
            val prefaceTitle = if (tocEndLine > 0) "前言与目录" else "序言"
            merged += ChapterSpan(
                title = prefaceTitle,
                startLine = 0,
                bodyStartLine = 0,
                endLineExclusive = firstChapterLine,
                charCount = prefaceChars
            )
        }

        var i = 0
        while (i < filtered.size) {
            val cur = filtered[i]
            val nextStart = if (i + 1 < filtered.size) filtered[i + 1].lineIndex else totalLines
            val curBodyChars = bodyChars(cur.lineIndex + 1, nextStart)

            if (curBodyChars < EMPTY_SHELL_THRESHOLD && i + 1 < filtered.size) {
                // Combine volume/section shell with the next real chapter title.
                val next = filtered[i + 1]
                val afterNext = if (i + 2 < filtered.size) filtered[i + 2].lineIndex else totalLines
                val combinedTitle = if (cur.cleanTitle.length + next.cleanTitle.length <= 56) {
                    "${cur.cleanTitle} · ${next.cleanTitle}"
                } else {
                    next.cleanTitle
                }
                merged += ChapterSpan(
                    title = combinedTitle,
                    startLine = cur.lineIndex,
                    bodyStartLine = next.lineIndex + 1,
                    endLineExclusive = afterNext,
                    charCount = bodyChars(next.lineIndex + 1, afterNext)
                )
                i += 2
            } else {
                merged += ChapterSpan(
                    title = cur.cleanTitle,
                    startLine = cur.lineIndex,
                    bodyStartLine = cur.lineIndex + 1,
                    endLineExclusive = nextStart,
                    charCount = curBodyChars
                )
                i++
            }
        }

        // If after filtering we still ended up with a single gigantic chapter, fall back to length split.
        if (allowLengthFallback && merged.size == 1 && totalChars > FALLBACK_TRIGGER_CHARS) {
            return splitByCharCount(lineCharCounts, totalLines, fallbackTitle)
        }
        return merged
    }

    private fun splitByCharCount(
        lineCharCounts: IntArrayList,
        totalLines: Int,
        fallbackTitle: String
    ): List<ChapterSpan> {
        val result = ArrayList<ChapterSpan>()
        var startLine = 0
        var accChars = 0
        var partIndex = 1
        for (line in 0 until totalLines) {
            accChars += lineCharCounts[line]
            if (accChars >= FALLBACK_CHUNK_CHARS && line + 1 < totalLines) {
                result += ChapterSpan(
                    title = "$fallbackTitle ($partIndex)",
                    startLine = startLine,
                    bodyStartLine = startLine,
                    endLineExclusive = line + 1,
                    charCount = accChars
                )
                partIndex++
                startLine = line + 1
                accChars = 0
            }
        }
        if (startLine < totalLines) {
            result += ChapterSpan(
                title = if (partIndex == 1) fallbackTitle else "$fallbackTitle ($partIndex)",
                startLine = startLine,
                bodyStartLine = startLine,
                endLineExclusive = totalLines,
                charCount = accChars
            )
        }
        return result
    }

    private fun isPlausibleHeadingLine(trimmed: String): Boolean {
        if (trimmed.length > MAX_TITLE_LENGTH) return false
        val last = trimmed.last()
        if (last == '。' || last == '，' || last == ',' || last == '；' || last == ';' ||
            last == '、' || last == '”' || last == '’' || last == '"'
        ) {
            return false
        }
        // Reject dialogue lines wrapped in quotes.
        if ((trimmed.startsWith('“') && trimmed.contains('”')) ||
            (trimmed.startsWith('"') && trimmed.indexOf('"', 1) > 0)
        ) {
            return false
        }
        return true
    }

    internal fun stripDecorations(line: String): String {
        var start = 0
        var end = line.length
        while (start < end && line[start] in DECORATION_CHARS) start++
        while (end > start && line[end - 1] in DECORATION_CHARS) end--
        return line.substring(start, end).trim()
    }

    private fun classifyHeading(raw: String, stripped: String): Int {
        val target = stripped.ifBlank { raw }
        if (TIER1_ZH_CHAPTER.matches(target) ||
            TIER1_ZH_VOLUME_CHAPTER.matches(target) ||
            TIER1_ZH_SPECIAL.matches(target) ||
            TIER1_EN_CHAPTER.matches(target) ||
            TIER1_EN_SPECIAL.matches(target)
        ) {
            return if (raw == target) 1 else 2
        }
        if (TIER2_ZH_SHORT.matches(target) || TIER2_BRACKETED_DI.matches(target)) {
            return 2
        }
        if (TIER3_NUMERIC.matches(target) || TIER3_DIARY.matches(target)) {
            return 3
        }
        return 0
    }

    internal fun extractSequenceNumber(title: String): Int? {
        val match = EXTRACT_NUM_REGEX.find(title) ?: return null
        val token = match.groupValues[1].replace(Regex("\\s+"), "")
        return parseFlexibleNumber(token)
    }

    internal fun parseFlexibleNumber(token: String): Int? {
        if (token.isEmpty()) return null
        // Normalize full-width digits.
        val normalized = buildString(token.length) {
            for (ch in token) {
                when (ch) {
                    in '０'..'９' -> append(('0'.code + (ch.code - '０'.code)).toChar())
                    else -> append(ch)
                }
            }
        }
        normalized.toIntOrNull()?.let { return it }
        parseRoman(normalized)?.let { return it }
        return parseChineseNumber(normalized)
    }

    private fun parseRoman(s: String): Int? {
        if (s.isEmpty() || !s.all { it in "IVXLCDMivxlcdm" }) return null
        val map = mapOf('I' to 1, 'V' to 5, 'X' to 10, 'L' to 50, 'C' to 100, 'D' to 500, 'M' to 1000)
        var total = 0
        var prev = 0
        for (i in s.length - 1 downTo 0) {
            val v = map[s[i].uppercaseChar()] ?: return null
            if (v < prev) total -= v else total += v
            prev = v
        }
        return total.takeIf { it > 0 }
    }

    private fun parseChineseNumber(s: String): Int? {
        val digits = mapOf(
            '零' to 0, '〇' to 0, '○' to 0,
            '一' to 1, '壹' to 1,
            '二' to 2, '两' to 2, '兩' to 2, '贰' to 2, '貳' to 2,
            '三' to 3, '叁' to 3, '參' to 3,
            '四' to 4, '肆' to 4,
            '五' to 5, '伍' to 5,
            '六' to 6, '陆' to 6, '陸' to 6,
            '七' to 7, '柒' to 7,
            '八' to 8, '捌' to 8,
            '九' to 9, '玖' to 9
        )
        val units = mapOf(
            '十' to 10, '拾' to 10,
            '百' to 100, '佰' to 100,
            '千' to 1000, '仟' to 1000,
            '万' to 10000, '萬' to 10000
        )
        var total = 0
        var section = 0
        var number = 0
        var hasUnit = false
        for (ch in s) {
            val d = digits[ch]
            if (d != null) {
                number = d
                continue
            }
            val u = units[ch] ?: return null
            hasUnit = true
            if (u == 10000) {
                section = (section + number) * u
                total += section
                section = 0
                number = 0
            } else {
                val factor = if (number == 0 && u == 10 && section == 0) 1 else number
                section += factor * u
                number = 0
            }
        }
        if (!hasUnit) {
            // Pure positional digits like "一二三" -> 123.
            var pos = 0
            for (ch in s) {
                val d = digits[ch] ?: return null
                pos = pos * 10 + d
            }
            return pos
        }
        return total + section + number
    }

    private class IntArrayList(initialCapacity: Int = 1024) {
        private var data = IntArray(initialCapacity)
        var size: Int = 0
            private set

        fun add(value: Int) {
            if (size == data.size) {
                data = data.copyOf(data.size * 2)
            }
            data[size++] = value
        }

        operator fun get(index: Int): Int = data[index]
    }
}
