package com.sangiorgisrl.screenlink.agent

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class AgentFormValidationTest {

    private fun form(vararg fields: AgentFormField): AgentForm =
        AgentForm(id = "frm_1", title = "Questions", fields = fields.toList())

    private fun string(
        key: String = "text",
        required: Boolean = false,
        options: List<AgentFormOption> = emptyList(),
        custom: Boolean = false,
        defaultValue: AgentFormValue? = null,
        minLength: Int? = null,
        maxLength: Int? = null,
        format: String? = null,
        pattern: String? = null,
        hidden: Boolean = false,
        conditions: List<AgentFormCondition> = emptyList(),
    ) = AgentFormField(
        key = key,
        type = AgentFormFieldType.STRING,
        required = required,
        hidden = hidden,
        options = options,
        custom = custom,
        defaultValue = defaultValue,
        minLength = minLength,
        maxLength = maxLength,
        format = format,
        pattern = pattern,
        conditions = conditions,
    )

    @Test
    fun `conditional fields follow the current answers`() {
        val detail = string(
            key = "detail",
            required = true,
            conditions = listOf(
                AgentFormCondition(
                    key = "enabled",
                    op = AgentFormConditionOp.EQ,
                    value = AgentFormValue.BooleanValue(true),
                )
            ),
        )
        val form = form(
            AgentFormField(key = "enabled", type = AgentFormFieldType.BOOLEAN),
            detail,
        )
        assertFalse(AgentFormValidation.isActive(detail, emptyMap()))
        assertFalse(
            AgentFormValidation.isActive(
                detail,
                mapOf("enabled" to AgentFormValue.BooleanValue(false)),
            )
        )
        assertTrue(
            AgentFormValidation.isActive(
                detail,
                mapOf("enabled" to AgentFormValue.BooleanValue(true)),
            )
        )
        assertEquals(
            listOf("enabled"),
            AgentFormValidation.activeFields(form, emptyMap()).map { it.key },
        )
    }

    @Test
    fun `a multiselect condition matches when the selection contains the value`() {
        val field = string(
            key = "detail",
            conditions = listOf(
                AgentFormCondition(
                    key = "tags",
                    op = AgentFormConditionOp.EQ,
                    value = AgentFormValue.Text("billing"),
                )
            ),
        )
        val answers = mapOf(
            "tags" to AgentFormValue.Selections(listOf("billing", "ops")),
        )
        assertTrue(AgentFormValidation.isActive(field, answers))
        val neq = field.copy(
            conditions = listOf(
                AgentFormCondition(
                    key = "tags",
                    op = AgentFormConditionOp.NEQ,
                    value = AgentFormValue.Text("billing"),
                )
            ),
        )
        assertFalse(AgentFormValidation.isActive(neq, answers))
    }

    @Test
    fun `an optional form accepts an empty answer map`() {
        val form = form(string(key = "note"))
        assertNull(AgentFormValidation.validate(form, emptyMap()))
        assertEquals(emptyMap<String, AgentFormValue>(), AgentFormValidation.completeAnswers(form, emptyMap()))
    }

    @Test
    fun `required fields report a required problem`() {
        val form = form(
            string(key = "text", required = true),
            AgentFormField(key = "number", type = AgentFormFieldType.NUMBER, required = true),
            AgentFormField(key = "integer", type = AgentFormFieldType.INTEGER, required = true),
            AgentFormField(key = "boolean", type = AgentFormFieldType.BOOLEAN, required = true),
            AgentFormField(key = "multi", type = AgentFormFieldType.MULTISELECT, required = true),
        )
        for (field in form.fields) {
            assertEquals(
                AgentFormError.REQUIRED,
                AgentFormValidation.errorFor(field, emptyMap()),
                "field ${field.key}",
            )
        }
        assertEquals(
            AgentFormProblem("text", AgentFormError.REQUIRED),
            AgentFormValidation.validate(form, emptyMap()),
        )
    }

    @Test
    fun `numbers enforce integer and range constraints`() {
        val integer = AgentFormField(
            key = "count",
            type = AgentFormFieldType.INTEGER,
            minimum = 1.0,
            maximum = 10.0,
        )
        assertEquals(
            AgentFormError.INVALID_INTEGER,
            AgentFormValidation.errorFor(
                integer,
                mapOf("count" to AgentFormValue.NumberValue(1.5)),
            ),
        )
        assertEquals(
            AgentFormError.TOO_SMALL,
            AgentFormValidation.errorFor(
                integer,
                mapOf("count" to AgentFormValue.NumberValue(0.0)),
            ),
        )
        assertEquals(
            AgentFormError.TOO_LARGE,
            AgentFormValidation.errorFor(
                integer,
                mapOf("count" to AgentFormValue.NumberValue(11.0)),
            ),
        )
        assertNull(
            AgentFormValidation.errorFor(
                integer,
                mapOf("count" to AgentFormValue.NumberValue(4.0)),
            )
        )
        assertEquals(
            AgentFormError.INVALID_NUMBER,
            AgentFormValidation.errorFor(
                AgentFormField(key = "value", type = AgentFormFieldType.NUMBER),
                mapOf("value" to AgentFormValue.NumberValue(Double.NaN)),
            ),
        )
    }

    @Test
    fun `strings enforce lengths options and formats`() {
        val bounded = string(minLength = 3, maxLength = 5)
        assertEquals(
            AgentFormError.TOO_SHORT,
            AgentFormValidation.errorFor(bounded, mapOf("text" to AgentFormValue.Text("ab"))),
        )
        assertEquals(
            AgentFormError.TOO_LONG,
            AgentFormValidation.errorFor(bounded, mapOf("text" to AgentFormValue.Text("abcdef"))),
        )

        val closed = string(options = listOf(AgentFormOption("a", "A")))
        assertEquals(
            AgentFormError.INVALID_OPTION,
            AgentFormValidation.errorFor(closed, mapOf("text" to AgentFormValue.Text("b"))),
        )
        assertNull(
            AgentFormValidation.errorFor(closed, mapOf("text" to AgentFormValue.Text("a"))),
        )
        val custom = closed.copy(custom = true)
        assertNull(
            AgentFormValidation.errorFor(custom, mapOf("text" to AgentFormValue.Text("b"))),
        )

        assertEquals(
            AgentFormError.INVALID_TEXT,
            AgentFormValidation.errorFor(
                string(format = "email"),
                mapOf("text" to AgentFormValue.Text("not-an-email")),
            ),
        )
        assertEquals(
            AgentFormError.INVALID_URL,
            AgentFormValidation.errorFor(
                string(format = "uri"),
                mapOf("text" to AgentFormValue.Text("not a uri")),
            ),
        )
        assertEquals(
            AgentFormError.INVALID_TEXT,
            AgentFormValidation.errorFor(
                string(format = "date"),
                mapOf("text" to AgentFormValue.Text("2024-1-1")),
            ),
        )
        assertNull(
            AgentFormValidation.errorFor(
                string(format = "date-time"),
                mapOf("text" to AgentFormValue.Text("2024-01-01T00:00:00Z")),
            )
        )
        // JavaScript's Date parser accepts more shapes than java.time; do not
        // disable Submit for a value the server would accept.
        assertNull(
            AgentFormValidation.errorFor(
                string(format = "date-time"),
                mapOf("text" to AgentFormValue.Text("January 1, 2024")),
            )
        )
    }

    @Test
    fun `the client never evaluates a remote regular expression`() {
        // OpenCode validates `pattern` server-side. Running an arbitrary remote
        // regex on the UI thread would expose the app to ReDoS.
        val field = string(pattern = "(a+)+$")
        assertNull(
            AgentFormValidation.errorFor(field, mapOf("text" to AgentFormValue.Text("b"))),
        )
    }

    @Test
    fun `multiselect enforces item bounds and closed options`() {
        val field = AgentFormField(
            key = "tags",
            type = AgentFormFieldType.MULTISELECT,
            options = listOf(AgentFormOption("a", "A"), AgentFormOption("b", "B")),
            minItems = 1,
            maxItems = 2,
        )
        assertEquals(
            AgentFormError.TOO_FEW,
            AgentFormValidation.errorFor(
                field,
                mapOf("tags" to AgentFormValue.Selections(emptyList())),
            ),
        )
        assertEquals(
            AgentFormError.TOO_MANY,
            AgentFormValidation.errorFor(
                field,
                mapOf("tags" to AgentFormValue.Selections(listOf("a", "b", "c"))),
            ),
        )
        assertEquals(
            AgentFormError.INVALID_OPTION,
            AgentFormValidation.errorFor(
                field,
                mapOf("tags" to AgentFormValue.Selections(listOf("c"))),
            ),
        )
        val custom = field.copy(custom = true)
        assertNull(
            AgentFormValidation.errorFor(
                custom,
                mapOf("tags" to AgentFormValue.Selections(listOf("c"))),
            ),
        )
    }

    @Test
    fun `external fields require a safe URL and an explicit confirmation`() {
        assertTrue(AgentFormValidation.isSafeExternalUrl("https://example.com/login"))
        assertTrue(AgentFormValidation.isSafeExternalUrl("http://localhost:3000/auth"))
        assertFalse(AgentFormValidation.isSafeExternalUrl("file:///etc/passwd"))
        assertFalse(AgentFormValidation.isSafeExternalUrl("javascript:alert(1)"))
        assertFalse(AgentFormValidation.isSafeExternalUrl("https://"))
        assertFalse(AgentFormValidation.isSafeExternalUrl("not a url"))

        val external = AgentFormField(
            key = "auth",
            type = AgentFormFieldType.EXTERNAL,
            url = "https://example.com/login",
        )
        val form = form(external)
        assertEquals(
            AgentFormError.EXTERNAL_NOT_CONFIRMED,
            AgentFormValidation.validate(form, emptyMap())?.error,
        )
        assertEquals(
            AgentFormError.EXTERNAL_NOT_CONFIRMED,
            AgentFormValidation.validate(
                form,
                mapOf("auth" to AgentFormValue.BooleanValue(false)),
            )?.error,
        )
        assertNull(
            AgentFormValidation.validate(
                form,
                mapOf("auth" to AgentFormValue.BooleanValue(true)),
            )
        )
    }

    @Test
    fun `hidden defaults are completed without being rendered`() {
        val hiddenDefault = string(
            key = "server",
            hidden = true,
            defaultValue = AgentFormValue.Text("https://example.com"),
        )
        val hiddenOptional = string(key = "optional", hidden = true)
        val visible = string(key = "name", required = true)
        val form = form(hiddenDefault, hiddenOptional, visible)

        assertEquals(
            mapOf("server" to AgentFormValue.Text("https://example.com")),
            AgentFormValidation.initialAnswers(form),
        )
        assertEquals(
            listOf("name"),
            AgentFormValidation.visibleFields(form, emptyMap()).map { it.key },
        )
        assertEquals(
            mapOf("server" to AgentFormValue.Text("https://example.com")),
            AgentFormValidation.completeAnswers(form, emptyMap()),
        )
        assertNull(
            AgentFormValidation.validate(
                form,
                AgentFormValidation.completeAnswers(
                    form,
                    mapOf("name" to AgentFormValue.Text("ScreenLink")),
                ),
            )
        )
    }

    @Test
    fun `initial answers prefill defaults for fields that may become active`() {
        val form = form(
            AgentFormField(key = "flag", type = AgentFormFieldType.BOOLEAN),
            string(
                key = "detail",
                defaultValue = AgentFormValue.Text("ready"),
                conditions = listOf(
                    AgentFormCondition(
                        key = "flag",
                        op = AgentFormConditionOp.EQ,
                        value = AgentFormValue.BooleanValue(true),
                    )
                ),
            ),
        )
        assertEquals(
            mapOf("detail" to AgentFormValue.Text("ready")),
            AgentFormValidation.initialAnswers(form),
        )
        // Inactive values are still dropped from the actual reply.
        assertEquals(
            emptyMap<String, AgentFormValue>(),
            AgentFormValidation.completeAnswers(form, emptyMap()),
        )
    }

    @Test
    fun `a cleared visible default is not resurrected`() {
        val field = string(
            key = "name",
            defaultValue = AgentFormValue.Text("alice"),
        )
        val form = form(field)
        val cleared = mapOf("name" to AgentFormValue.Text(""))
        assertEquals(cleared, AgentFormValidation.completeAnswers(form, cleared))
        assertNull(AgentFormValidation.validate(form, cleared))
        // An unanswered visible field with a default is omitted, not defaulted.
        assertEquals(
            emptyMap<String, AgentFormValue>(),
            AgentFormValidation.completeAnswers(form, emptyMap()),
        )
        // A hidden field has no UI, so its default is still the answer.
        val hidden = form(field.copy(hidden = true))
        assertEquals(
            mapOf("name" to AgentFormValue.Text("alice")),
            AgentFormValidation.completeAnswers(hidden, emptyMap()),
        )
        val required = form(field.copy(required = true))
        assertEquals(
            AgentFormError.REQUIRED,
            AgentFormValidation.validate(required, cleared)?.error,
        )
    }

    @Test
    fun `a hidden required field without a default is surfaced`() {
        val field = string(key = "token", required = true, hidden = true)
        val form = form(field)
        assertTrue(AgentFormValidation.visibleFields(form, emptyMap()).contains(field))
        assertEquals(AgentFormError.REQUIRED, AgentFormValidation.errorFor(field, emptyMap()))
    }

    @Test
    fun `a hidden invalid default is surfaced so submit is not silently blocked`() {
        val field = string(
            key = "mode",
            hidden = true,
            options = listOf(AgentFormOption("safe", "Safe")),
            defaultValue = AgentFormValue.Text("unknown"),
        )
        val form = form(field)
        assertTrue(AgentFormValidation.visibleFields(form, emptyMap()).contains(field))
        assertEquals(
            AgentFormError.INVALID_OPTION,
            AgentFormValidation.errorFor(field, emptyMap()),
        )
    }

    @Test
    fun `unknown and inactive supplied answers are rejected`() {
        val detail = string(
            key = "detail",
            conditions = listOf(
                AgentFormCondition(
                    key = "enabled",
                    op = AgentFormConditionOp.EQ,
                    value = AgentFormValue.BooleanValue(true),
                )
            ),
        )
        val form = form(
            AgentFormField(key = "enabled", type = AgentFormFieldType.BOOLEAN),
            detail,
        )
        assertEquals(
            AgentFormError.UNKNOWN_FIELD,
            AgentFormValidation.validate(
                form,
                mapOf("missing" to AgentFormValue.Text("x")),
            )?.error,
        )
        assertEquals(
            AgentFormError.INACTIVE,
            AgentFormValidation.validate(
                form,
                mapOf("detail" to AgentFormValue.Text("stale")),
            )?.error,
        )
    }

    @Test
    fun `complete answers drops stale conditional values`() {
        val detail = string(
            key = "detail",
            conditions = listOf(
                AgentFormCondition(
                    key = "enabled",
                    op = AgentFormConditionOp.EQ,
                    value = AgentFormValue.BooleanValue(true),
                )
            ),
        )
        val form = form(
            AgentFormField(key = "enabled", type = AgentFormFieldType.BOOLEAN),
            detail,
        )
        val answers = mapOf(
            "enabled" to AgentFormValue.BooleanValue(false),
            "detail" to AgentFormValue.Text("stale"),
        )
        assertEquals(
            mapOf("enabled" to AgentFormValue.BooleanValue(false)),
            AgentFormValidation.completeAnswers(form, answers),
        )
    }

    @Test
    fun `wrong value types are reported`() {
        val field = AgentFormField(key = "count", type = AgentFormFieldType.INTEGER)
        assertEquals(
            AgentFormError.WRONG_TYPE,
            AgentFormValidation.errorFor(
                field,
                mapOf("count" to AgentFormValue.Text("3")),
            ),
        )
        val form = form(field)
        assertNotNull(
            AgentFormValidation.validate(
                form,
                mapOf("count" to AgentFormValue.Text("3")),
            )
        )
    }
}
