package ru.playinspirits.yandexedamcp.voice

/**
 * 100% on-device Russian punctuation and formatting post-processor.
 * Preserves exact wording and meaning of dictated text; never sends text anywhere.
 */
object RussianTextFormatter {

    private val MULTI_SPACE_RE = Regex("\\s+")
    private val COMMA_BEFORE_CONJ_RE = Regex(
        "(?iu)(?<=[а-яёa-z0-9])\\s+(а|но|чтобы|потому\\s+что|который|которая|которое|которые|кроме)\\b"
    )
    private val QUESTION_START_RE = Regex(
        "(?iu)^(сколько|где|когда|почему|зачем|какой|какая|какие|есть\\s+ли|можно\\s+ли|подскажи\\s+где)\\b"
    )
    private val SENTENCE_BREAK_WORDS_RE = Regex(
        "(?iu)(?<=[а-яёa-z0-9])\\s+(не\\s+предлагай|общий\\s+бюджет|бюджет\\s+до|исключи)\\b"
    )

    fun formatFinal(raw: String): String {
        val collapsed = raw.trim().replace(MULTI_SPACE_RE, " ")
        if (collapsed.isEmpty()) return ""

        // Insert sentence breaks before standalone constraint/budget clauses if unpunctuated
        var text = SENTENCE_BREAK_WORDS_RE.replace(collapsed) { m ->
            val clause = m.groupValues[1]
            val cap = clause.replaceFirstChar { it.uppercaseChar() }
            ". $cap"
        }

        // Insert commas before common Russian conjunctions when not already preceded by punctuation
        text = COMMA_BEFORE_CONJ_RE.replace(text) { m ->
            ", ${m.groupValues[1]}"
        }

        // Capitalize first letter
        text = text.replaceFirstChar { it.uppercaseChar() }

        // Add terminal punctuation if missing
        val last = text.last()
        if (last !in charArrayOf('.', '!', '?')) {
            text += if (QUESTION_START_RE.containsMatchIn(text)) "?" else "."
        }
        return text
    }

    fun mergeWithExisting(existing: String, dictated: String, isPartial: Boolean): String {
        val base = existing.trimEnd()
        val piece = if (isPartial) dictated.trim() else formatFinal(dictated)
        if (piece.isEmpty()) return base
        if (base.isEmpty()) return piece
        return "$base $piece"
    }
}
