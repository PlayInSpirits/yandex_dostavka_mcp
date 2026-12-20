package ru.playinspirits.yandexedamcp

import org.junit.Assert.assertEquals
import org.junit.Test
import ru.playinspirits.yandexedamcp.voice.RussianTextFormatter

class RussianTextFormatterTest {

    @Test
    fun formatsStatementWithConjunctionAndBudgetClause() {
        val raw = "подбери два стейка но без индейки общий бюджет 1000 рублей"
        val formatted = RussianTextFormatter.formatFinal(raw)
        assertEquals("Подбери два стейка, но без индейки. Общий бюджет 1000 рублей.", formatted)
    }

    @Test
    fun formatsQuestionWithQuestionMark() {
        val formatted = RussianTextFormatter.formatFinal("сколько стоит лимонад без кофеина")
        assertEquals("Сколько стоит лимонад без кофеина?", formatted)
    }

    @Test
    fun mergesPartialAndFinalWithoutOverwritingExistingText() {
        val partial = RussianTextFormatter.mergeWithExisting("Два стейка.", "и огурцы", isPartial = true)
        assertEquals("Два стейка. и огурцы", partial)

        val committed = RussianTextFormatter.mergeWithExisting("Два стейка.", "и огурцы", isPartial = false)
        assertEquals("Два стейка. И огурцы.", committed)
    }
}
