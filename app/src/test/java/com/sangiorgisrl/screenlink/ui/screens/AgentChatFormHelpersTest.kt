package com.sangiorgisrl.screenlink.ui.screens

import com.sangiorgisrl.screenlink.agent.AgentForm
import com.sangiorgisrl.screenlink.agent.AgentFormError
import com.sangiorgisrl.screenlink.agent.AgentFormField
import com.sangiorgisrl.screenlink.agent.AgentFormFieldType
import com.sangiorgisrl.screenlink.agent.AgentFormOption
import com.sangiorgisrl.screenlink.agent.AgentFormValue
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Tier 2: the pure form helpers behind the agent approval form. They turn
 * OpenCode form definitions into draft UI state and back into typed answers;
 * a parsing slip here silently sends the wrong answer to the agent, so the
 * comma-decimal rule, the explicit-clear rule and the multiselect filters are
 * all pinned down.
 */
class AgentChatFormHelpersTest {

    private fun option(value: String) = AgentFormOption(value = value, label = value)

    private fun field(
        key: String,
        type: AgentFormFieldType,
        required: Boolean = false,
        options: List<AgentFormOption> = emptyList(),
        custom: Boolean = false,
    ) = AgentFormField(
        key = key,
        type = type,
        required = required,
        options = options,
        custom = custom,
    )

    private fun form(vararg fields: AgentFormField) =
        AgentForm(id = "f1", title = "Pick things", fields = fields.toList())

    // --- parseFormNumber -------------------------------------------------------

    @Test
    fun `parseFormNumber accepts dot and single comma decimals`() {
        assertEquals(1.5, parseFormNumber("1.5"))
        assertEquals(1.5, parseFormNumber("1,5"))
        assertEquals(42.0, parseFormNumber("  42  "))
        assertEquals(1000.0, parseFormNumber("1e3"))
    }

    @Test
    fun `parseFormNumber rejects ambiguous or broken numbers`() {
        assertNull(parseFormNumber(""))
        assertNull(parseFormNumber("   "))
        assertNull(parseFormNumber("abc"))
        assertNull(parseFormNumber("1.5.5"))
        assertNull(parseFormNumber("1,5,5"))
        // Mixed separators are ambiguous: rejected rather than guessed.
        assertNull(parseFormNumber("1.5,5"))
    }

    @Test
    fun `formatFormNumber drops fractional zeros and non-finite values`() {
        assertEquals("3", formatFormNumber(3.0))
        assertEquals("-2", formatFormNumber(-2.0))
        assertEquals("1.5", formatFormNumber(1.5))
        assertEquals("", formatFormNumber(Double.NaN))
        assertEquals("", formatFormNumber(Double.POSITIVE_INFINITY))
    }

    // --- initialFormText -------------------------------------------------------

    @Test
    fun `initialFormText picks up defaults per field type`() {
        val f = form(
            field("plain", AgentFormFieldType.STRING),
            field("choice", AgentFormFieldType.STRING, options = listOf(option("a"), option("b")), custom = true),
            field("count", AgentFormFieldType.NUMBER),
            field("whole", AgentFormFieldType.INTEGER),
            field("flag", AgentFormFieldType.BOOLEAN),
        )
        val defaults = mapOf(
            "plain" to AgentFormValue.Text("hello"),
            "choice" to AgentFormValue.Text("c"), // custom value outside the options
            "count" to AgentFormValue.NumberValue(2.5),
            "whole" to AgentFormValue.NumberValue(3.0),
            "flag" to AgentFormValue.BooleanValue(true),
        )
        assertEquals(
            mapOf("plain" to "hello", "choice" to "c", "count" to "2.5", "whole" to "3"),
            initialFormText(f, defaults),
        )
    }

    @Test
    fun `initialFormText skips option values that are already listed`() {
        val f = form(
            field("choice", AgentFormFieldType.STRING, options = listOf(option("a")), custom = true),
            field("locked", AgentFormFieldType.STRING, options = listOf(option("a"))),
        )
        val defaults = mapOf(
            "choice" to AgentFormValue.Text("a"),
            "locked" to AgentFormValue.Text("x"),
        )
        assertTrue(initialFormText(f, defaults).isEmpty())
    }

    // --- initialFormSelections / initialFormBooleans ---------------------------

    @Test
    fun `initial selections and booleans come from matching defaults only`() {
        val f = form(
            field("radio", AgentFormFieldType.STRING, options = listOf(option("a"), option("b"))),
            field("multi", AgentFormFieldType.MULTISELECT),
            field("other", AgentFormFieldType.STRING),
            field("flag", AgentFormFieldType.BOOLEAN),
        )
        val defaults = mapOf(
            "radio" to AgentFormValue.Text("b"),
            "multi" to AgentFormValue.Selections(listOf("x", "y")),
            "other" to AgentFormValue.Text("z"),
            "flag" to AgentFormValue.BooleanValue(true),
        )
        assertEquals(
            mapOf("radio" to listOf("b"), "multi" to listOf("x", "y")),
            initialFormSelections(f, defaults),
        )
        assertEquals(mapOf("flag" to true), initialFormBooleans(f, defaults))
    }

    // --- formAnswers -----------------------------------------------------------

    @Test
    fun `formAnswers turns drafts into typed values`() {
        val f = form(
            field("plain", AgentFormFieldType.STRING),
            field("count", AgentFormFieldType.NUMBER),
            field("flag", AgentFormFieldType.BOOLEAN),
            field("multi", AgentFormFieldType.MULTISELECT, required = true),
            field("optMulti", AgentFormFieldType.MULTISELECT),
        )
        val answers = formAnswers(
            form = f,
            textValues = mapOf("plain" to "typed", "count" to "2.5"),
            selectedOptions = mapOf("multi" to listOf("x", "x", " ", "y")),
            booleans = mapOf("flag" to true),
        )
        assertEquals(AgentFormValue.Text("typed"), answers["plain"])
        assertEquals(AgentFormValue.NumberValue(2.5), answers["count"])
        assertEquals(AgentFormValue.BooleanValue(true), answers["flag"])
        // Duplicates and blanks are filtered; required multiselect is always present.
        assertEquals(AgentFormValue.Selections(listOf("x", "y")), answers["multi"])
        // An optional empty multiselect is omitted, not sent as an empty list.
        assertNull(answers["optMulti"])
    }

    @Test
    fun `formAnswers keeps an explicitly cleared text field empty`() {
        val f = form(field("plain", AgentFormFieldType.STRING))
        val answers = formAnswers(
            form = f,
            textValues = mapOf("plain" to ""),
            selectedOptions = emptyMap(),
            booleans = emptyMap(),
        )
        // Present-but-empty means "user cleared it": no fallback to a default.
        assertEquals(AgentFormValue.Text(""), answers["plain"])
    }

    @Test
    fun `formAnswers omits unparseable numbers instead of guessing`() {
        val f = form(field("count", AgentFormFieldType.NUMBER))
        val answers = formAnswers(
            form = f,
            textValues = mapOf("count" to "abc"),
            selectedOptions = emptyMap(),
            booleans = emptyMap(),
        )
        assertTrue(answers.isEmpty())
    }

    // --- formParseErrors -------------------------------------------------------

    @Test
    fun `formParseErrors flags only non-empty unparseable numbers`() {
        val f = form(
            field("count", AgentFormFieldType.NUMBER),
            field("empty", AgentFormFieldType.INTEGER),
            field("text", AgentFormFieldType.STRING),
        )
        val errors = formParseErrors(
            form = f,
            textValues = mapOf("count" to "abc", "empty" to "  ", "text" to "whatever"),
        )
        assertEquals(mapOf("count" to AgentFormError.INVALID_NUMBER), errors)
    }
}