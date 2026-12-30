package com.sangiorgisrl.screenlink.agent

import androidx.annotation.StringRes
import com.sangiorgisrl.screenlink.R
import java.net.URI
import java.time.LocalDate
import java.time.format.DateTimeFormatter

/** A client-side reason an OpenCode form answer cannot be submitted. */
enum class AgentFormError(@StringRes val textRes: Int) {
    REQUIRED(R.string.agent_form_error_required),
    INVALID_NUMBER(R.string.agent_form_error_invalid_number),
    INVALID_INTEGER(R.string.agent_form_error_invalid_integer),
    INVALID_OPTION(R.string.agent_form_error_invalid_option),
    TOO_SHORT(R.string.agent_form_error_too_short),
    TOO_LONG(R.string.agent_form_error_too_long),
    TOO_SMALL(R.string.agent_form_error_too_small),
    TOO_LARGE(R.string.agent_form_error_too_large),
    TOO_FEW(R.string.agent_form_error_too_few),
    TOO_MANY(R.string.agent_form_error_too_many),
    INVALID_TEXT(R.string.agent_form_error_invalid_text),
    INVALID_URL(R.string.agent_form_error_invalid_url),
    EXTERNAL_NOT_CONFIRMED(R.string.agent_form_error_external_not_confirmed),
    WRONG_TYPE(R.string.agent_form_error_wrong_type),
    UNKNOWN_FIELD(R.string.agent_form_error_unknown_field),
    INACTIVE(R.string.agent_form_error_inactive),
}

data class AgentFormProblem(
    val fieldKey: String,
    val error: AgentFormError,
)

/**
 * Pure validation and conditional-visibility rules for OpenCode forms.
 *
 * The server is authoritative and validates the reply again. Doing the same
 * checks here keeps the native form honest and avoids a round-trip that would
 * otherwise park the turn on an obviously invalid answer.
 *
 * `pattern` and `date-time` are deliberately left to the server: OpenCode
 * accepts an arbitrary regular expression (a hostile form could otherwise make
 * the UI thread backtrack catastrophically, ReDoS) and JavaScript's `Date`
 * parser accepts formats that a strict phone-side parser would falsely reject.
 * A rejected reply leaves the form pending so the user can fix it.
 */
object AgentFormValidation {

    /** All fields whose `when` conditions currently hold, in declaration order. */
    fun activeFields(
        form: AgentForm,
        answers: Map<String, AgentFormValue>,
    ): List<AgentFormField> {
        val accepted = LinkedHashMap<String, AgentFormValue>()
        val result = ArrayList<AgentFormField>(form.fields.size)
        for (field in form.fields) {
            if (!isActive(field, accepted)) continue
            // Conditions only see answers for earlier, active fields. A hidden
            // field's default is the answer the user cannot change; a visible
            // field's default is prefilled by the UI, so an explicitly cleared
            // visible field must not fall back to it here.
            val value = answers[field.key] ?: field.defaultValue.takeIf { field.hidden }
            if (value != null) accepted[field.key] = value
            result += field
        }
        return result
    }

    /**
     * Fields the UI should render. Hidden fields are answered with their default
     * unless they are required without one, or their supplied/default value is
     * already invalid; surfacing those is better than disabling Submit with no
     * explanation.
     */
    fun visibleFields(
        form: AgentForm,
        answers: Map<String, AgentFormValue>,
    ): List<AgentFormField> = activeFields(form, answers).filter { field ->
        !field.hidden || (field.required && field.defaultValue == null) ||
            errorFor(field, answers) != null
    }

    fun isActive(
        field: AgentFormField,
        answers: Map<String, AgentFormValue>,
    ): Boolean = field.conditions.all { condition ->
        val current = answers[condition.key] ?: return@all false
        val hit = matches(condition.value, current)
        when (condition.op) {
            AgentFormConditionOp.EQ -> hit
            AgentFormConditionOp.NEQ -> !hit
        }
    }

    /**
     * Defaults for every field, in declaration order. Prefilling inactive
     * fields too means a conditional field carries its default when its
     * condition later becomes true; [completeAnswers] still drops inactive
     * values before a reply is sent.
     */
    fun initialAnswers(form: AgentForm): Map<String, AgentFormValue> {
        val answers = LinkedHashMap<String, AgentFormValue>()
        for (field in form.fields) {
            field.defaultValue?.let { answers[field.key] = it }
        }
        return answers
    }

    /**
     * The exact answer map that should be sent: active fields only, user values
     * first and defaults second, and no stale values for now-inactive fields
     * (OpenCode rejects those).
     */
    fun completeAnswers(
        form: AgentForm,
        answers: Map<String, AgentFormValue>,
    ): Map<String, AgentFormValue> {
        val result = LinkedHashMap<String, AgentFormValue>()
        for (field in activeFields(form, answers)) {
            val value = answers[field.key] ?: field.defaultValue.takeIf { field.hidden } ?: continue
            result[field.key] = value
        }
        return result
    }

    fun validate(
        form: AgentForm,
        answers: Map<String, AgentFormValue>,
    ): AgentFormProblem? {
        val fieldsByKey = form.fields.associateBy { it.key }
        for (key in answers.keys) {
            if (key !in fieldsByKey) return AgentFormProblem(key, AgentFormError.UNKNOWN_FIELD)
        }
        val active = activeFields(form, answers)
        val activeKeys = active.map { it.key }.toSet()
        for (key in answers.keys) {
            if (key !in activeKeys) return AgentFormProblem(key, AgentFormError.INACTIVE)
        }
        for (field in active) {
            // Only hidden fields fall back to their default: a visible field
            // the user cleared must be validated as cleared, not re-defaulted.
            val value = answers[field.key] ?: field.defaultValue.takeIf { field.hidden }
            if (field.type == AgentFormFieldType.EXTERNAL) {
                if (value != AgentFormValue.BooleanValue(true)) {
                    return AgentFormProblem(field.key, AgentFormError.EXTERNAL_NOT_CONFIRMED)
                }
                continue
            }
            if (value == null) {
                if (field.required) return AgentFormProblem(field.key, AgentFormError.REQUIRED)
                continue
            }
            validateField(field, value)?.let { return AgentFormProblem(field.key, it) }
        }
        return null
    }

    /** The first problem with one field, for inline UI errors. */
    fun errorFor(
        field: AgentFormField,
        answers: Map<String, AgentFormValue>,
    ): AgentFormError? {
        val value = answers[field.key] ?: field.defaultValue.takeIf { field.hidden }
        if (field.type == AgentFormFieldType.EXTERNAL) {
            return if (value == AgentFormValue.BooleanValue(true)) {
                null
            } else {
                AgentFormError.EXTERNAL_NOT_CONFIRMED
            }
        }
        if (value == null) return if (field.required) AgentFormError.REQUIRED else null
        return validateField(field, value)
    }

    fun isSafeExternalUrl(url: String?): Boolean {
        val value = url?.trim().orEmpty()
        if (value.isEmpty()) return false
        val uri = runCatching { URI(value) }.getOrNull() ?: return false
        val scheme = uri.scheme?.lowercase() ?: return false
        return scheme in setOf("http", "https") && !uri.host.isNullOrBlank()
    }

    private fun validateField(field: AgentFormField, value: AgentFormValue): AgentFormError? {
        return when (field.type) {
            AgentFormFieldType.STRING -> {
                val text = (value as? AgentFormValue.Text)?.value
                    ?: return AgentFormError.WRONG_TYPE
                if (field.required && text.isEmpty()) return AgentFormError.REQUIRED
                if (field.minLength != null && text.length < field.minLength) {
                    return AgentFormError.TOO_SHORT
                }
                if (field.maxLength != null && text.length > field.maxLength) {
                    return AgentFormError.TOO_LONG
                }
                // `pattern` is validated by OpenCode only (see the class comment).
                when (field.format) {
                    "email" -> if (!EMAIL.matches(text)) return AgentFormError.INVALID_TEXT
                    "uri" -> if (!isParseableUri(text)) return AgentFormError.INVALID_URL
                    "date" -> if (!isDate(text)) return AgentFormError.INVALID_TEXT
                    // date-time is server-authoritative (see the class comment).
                }
                if (!field.custom && field.options.isNotEmpty() &&
                    field.options.none { it.value == text }
                ) {
                    return AgentFormError.INVALID_OPTION
                }
                null
            }

            AgentFormFieldType.NUMBER,
            AgentFormFieldType.INTEGER -> {
                val number = (value as? AgentFormValue.NumberValue)?.value
                    ?: return AgentFormError.WRONG_TYPE
                if (!number.isFinite()) return AgentFormError.INVALID_NUMBER
                if (field.type == AgentFormFieldType.INTEGER &&
                    number != Math.floor(number)
                ) {
                    return AgentFormError.INVALID_INTEGER
                }
                if (field.minimum != null && number < field.minimum) {
                    return AgentFormError.TOO_SMALL
                }
                if (field.maximum != null && number > field.maximum) {
                    return AgentFormError.TOO_LARGE
                }
                null
            }

            AgentFormFieldType.BOOLEAN ->
                if (value !is AgentFormValue.BooleanValue) AgentFormError.WRONG_TYPE else null

            AgentFormFieldType.MULTISELECT -> {
                val values = (value as? AgentFormValue.Selections)?.values
                    ?: return AgentFormError.WRONG_TYPE
                if (field.required && values.isEmpty()) return AgentFormError.REQUIRED
                if (field.minItems != null && values.size < field.minItems) {
                    return AgentFormError.TOO_FEW
                }
                if (field.maxItems != null && values.size > field.maxItems) {
                    return AgentFormError.TOO_MANY
                }
                if (!field.custom && field.options.isNotEmpty()) {
                    val allowed = field.options.map { it.value }.toSet()
                    if (values.any { it !in allowed }) return AgentFormError.INVALID_OPTION
                }
                null
            }

            AgentFormFieldType.EXTERNAL ->
                if (value != AgentFormValue.BooleanValue(true)) {
                    AgentFormError.EXTERNAL_NOT_CONFIRMED
                } else {
                    null
                }
        }
    }

    private fun matches(expected: AgentFormValue, actual: AgentFormValue): Boolean =
        when (actual) {
            is AgentFormValue.Text -> expected is AgentFormValue.Text && expected.value == actual.value
            is AgentFormValue.NumberValue ->
                expected is AgentFormValue.NumberValue && expected.value == actual.value
            is AgentFormValue.BooleanValue ->
                expected is AgentFormValue.BooleanValue && expected.value == actual.value
            is AgentFormValue.Selections ->
                expected is AgentFormValue.Text && actual.values.any { it == expected.value }
        }

    private fun isParseableUri(value: String): Boolean {
        val uri = runCatching { URI(value) }.getOrNull() ?: return false
        return !uri.scheme.isNullOrBlank()
    }

    private fun isDate(value: String): Boolean = runCatching {
        LocalDate.parse(value, DateTimeFormatter.ISO_LOCAL_DATE)
    }.isSuccess

    private val EMAIL = Regex("^[^\\s@]+@[^\\s@]+\\.[^\\s@]+$")
}
