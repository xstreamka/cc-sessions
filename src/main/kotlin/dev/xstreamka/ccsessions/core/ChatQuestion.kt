package dev.xstreamka.ccsessions.core

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject

private const val MAX_FIELDS = 32
private const val MAX_OPTIONS = 64
private const val MAX_KEY = 128
private const val MAX_TEXT = 16_384
private const val MAX_LABEL = 2_048
private const val OTHER = "None of the above"
private val customKey = Regex("""(question_[0-9]+)_custom""")
private val sensitive = Regex(
    """password|passphrase|secret|парол[ьяюеи]|private[ _-]?key|recovery[ _-]?code|""" +
        """(?:access|refresh)[ _-]?token|api[ _-]?key(?![ _-]?rotation)|""" +
        """\b(?:enter|paste|provide)\s+(?:(?:a|the|your)\s+)?token\b(?!\s+(?:count|limit)\b)|""" +
        """(?:введите|вставьте|укажите)\s+(?:ваш\s+)?токен(?!\p{L})""",
    RegexOption.IGNORE_CASE,
)

internal data class QuestionChoice(val value: String, val label: String, val description: String = "")

internal data class QuestionField(
    val key: String,
    val title: String,
    val description: String = "",
    val options: List<QuestionChoice> = emptyList(),
    val multiple: Boolean = false,
    val required: Boolean = false,
    val noteFor: String? = null,
    val secret: Boolean = false,
    val length: IntRange = 0..MAX_TEXT,
    val itemCount: IntRange = 0..MAX_OPTIONS,
    val codexNote: Boolean = noteFor != null && !customKey.matches(key),
)

internal data class ChatQuestion(
    val id: Long,
    val message: String,
    val fields: List<QuestionField>,
    val async: Boolean = false,
) {
    fun content(answers: Map<String, List<String>>): JsonObject? {
        if (answers.size > fields.size) return null
        for (key in answers.keys) {
            if (key.length > MAX_KEY || fields.none { it.key == key }) return null
        }

        val result = JsonObject()
        for (field in fields) {
            if (field.secret) return null
            val values = answers[field.key].orEmpty()
            if (values.isEmpty()) continue
            if (field.multiple) {
                if (values.size !in field.itemCount || values.size > field.options.size) return null
                if (!values.all(field::allows) || values.distinct().size != values.size) return null
                result.add(field.key, JsonArray().apply { values.forEach { add(it) } })
            } else {
                val value = values.singleOrNull() ?: return null
                if (value.length > MAX_TEXT) return null
                if (field.options.isEmpty() && value.isBlank()) continue
                if (value.codePointCount(0, value.length) !in field.length) return null
                if (field.options.isNotEmpty() && !field.allows(value)) return null
                result.addProperty(field.key, value)
            }
        }

        // Codex исключает служебный вариант из текста ответа. У Claude это может быть обычный выбор.
        for (note in fields) {
            if (!note.codexNote) continue
            val parent = fields.firstOrNull { it.key == note.noteFor } ?: return null
            if (parent.options.none { it.value == OTHER }) continue
            if (!result.has(note.key) && result.str(parent.key) == OTHER) return null
            if (result.has(note.key) && parent.required && !result.has(parent.key)) {
                result.addProperty(parent.key, OTHER)
            }
        }
        if (fields.any { it.required && !result.has(it.key) }) return null
        return result.takeIf { it.size() > 0 }
    }

    companion object {
        /** ACP v1. Неподдерживаемое поле делает непригодной всю форму. */
        fun parse(id: Long, params: JsonObject): ChatQuestion? = try {
            require(params.text("mode") == "form" && !params.has("url"))
            val message = requireNotNull(params.text("message"))
            require(message.isNotBlank() && !sensitive.containsMatchIn(message))
            require(!params.flag("secret") && !params.flag("isSecret"))
            val async = params.codexMeta()?.text("delivery") == "async"
            val schema = requireNotNull(params.obj("requestedSchema"))
            schema.only("type", "properties", "required", "title", "description", "_meta", "additionalProperties")
            require(schema.text("type") == "object")
            require(!schema.flag("additionalProperties"))
            require(listOfNotNull(schema.text("title"), schema.text("description")).none { sensitive.containsMatchIn(it) })
            schema.codexMeta()
            val properties = requireNotNull(schema.obj("properties"))
            require(properties.size() in 1..MAX_FIELDS)
            val required = mutableSetOf<String>()
            if (schema.has("required")) {
                val keys = requireNotNull(schema.arr("required"))
                require(keys.size() <= properties.size())
                for (key in keys) {
                    val name = key.stringValue(MAX_KEY)
                    require(properties.has(name) && required.add(name))
                }
            }

            val fields = properties.entrySet().map { (key, value) ->
                require(key.length <= MAX_KEY && key.isNotBlank() && value.isJsonObject)
                value.asJsonObject.field(key, key in required)
            }
            val choices = fields.filter { it.options.isNotEmpty() }.associateBy { it.key }
            val notes = mutableSetOf<String>()
            val linked = fields.map { field ->
                val custom = customKey.matchEntire(field.key)?.groupValues?.get(1)
                val parent = field.noteFor ?: custom?.takeIf { it in choices } ?: return@map field
                val target = requireNotNull(choices[parent])
                require(!field.codexNote || !target.multiple)
                require(notes.add(parent) && field.options.isEmpty() && !field.required)
                field.copy(noteFor = parent)
            }
            ChatQuestion(id, message, linked, async)
        } catch (_: IllegalArgumentException) {
            null
        }
    }
}

private fun QuestionField.allows(value: String) = value.length <= MAX_LABEL && options.any { it.value == value }

private fun JsonObject.field(key: String, required: Boolean): QuestionField {
    val title = text("title")?.takeIf { it.isNotBlank() } ?: key
    val description = text("description").orEmpty()
    require(listOf(key, title, description).none { sensitive.containsMatchIn(it) })
    val codex = codexMeta()
    val noteFor = when (codex?.text("role")) {
        null -> null
        "user_note" -> requireNotNull(codex.text("questionId", MAX_KEY))
        else -> throw IllegalArgumentException()
    }

    return when (text("type")) {
        "string" -> {
            only("type", "title", "description", "_meta", "default", "minLength", "maxLength", "enum", "oneOf")
            text("default") // Проверяем тип, но не подставляем значение в ответ.
            val length = bounds("minLength", "maxLength", MAX_TEXT)
            val options = if (has("enum") || has("oneOf")) choices("oneOf") else emptyList()
            require(options.all { it.value.codePointCount(0, it.value.length) in length })
            QuestionField(key, title, description, options, required = required,
                noteFor = noteFor, length = length, codexNote = noteFor != null)
        }
        "array" -> {
            only("type", "title", "description", "_meta", "default", "minItems", "maxItems", "items", "uniqueItems")
            require(noteFor == null)
            flag("uniqueItems")
            if (has("default")) {
                val defaults = requireNotNull(arr("default"))
                require(defaults.size() <= MAX_OPTIONS)
                defaults.forEach { it.stringValue(MAX_LABEL) }
            }
            val items = requireNotNull(obj("items"))
            items.only("type", "enum", "anyOf", "_meta")
            require(!items.has("type") || items.text("type") == "string")
            items.codexMeta()
            val options = items.choices("anyOf")
            val count = bounds("minItems", "maxItems", options.size)
            QuestionField(key, title, description, options, multiple = true, required = required, itemCount = count)
        }
        else -> throw IllegalArgumentException()
    }
}

private fun JsonObject.choices(titled: String): List<QuestionChoice> {
    require(has("enum") != has(titled))
    val entries = requireNotNull(arr(if (has("enum")) "enum" else titled))
    require(entries.size() in 1..MAX_OPTIONS)
    val seen = mutableSetOf<String>()
    return entries.map { entry ->
        val choice = if (has("enum")) {
            val value = entry.stringValue(MAX_LABEL)
            QuestionChoice(value, value)
        } else {
            require(entry.isJsonObject)
            val option = entry.asJsonObject
            option.only("const", "title", "description", "_meta")
            option.codexMeta()
            val value = requireNotNull(option.text("const", MAX_LABEL))
            QuestionChoice(value, option.text("title", MAX_LABEL) ?: value, option.text("description", MAX_LABEL).orEmpty())
        }
        require(choice.value.isNotBlank() && choice.label.isNotBlank() && seen.add(choice.value))
        require(!sensitive.containsMatchIn(choice.label) && !sensitive.containsMatchIn(choice.description))
        choice
    }
}

private fun JsonObject.bounds(min: String, max: String, limit: Int): IntRange {
    fun bound(name: String, fallback: Int): Int {
        val value = get(name) ?: return fallback
        require(value.isJsonPrimitive && value.asJsonPrimitive.isNumber)
        return requireNotNull(value.asString.toIntOrNull())
    }
    val lower = bound(min, 0)
    val upper = minOf(bound(max, limit), limit)
    require(upper > 0 && lower in 0..upper)
    return lower..upper
}

private fun JsonObject.only(vararg names: String) {
    require(size() <= names.size && keySet().all { it in names })
}

private fun JsonElement.stringValue(limit: Int): String {
    require(isJsonPrimitive && asJsonPrimitive.isString && asString.length <= limit)
    return asString
}

private fun JsonObject.text(name: String, limit: Int = MAX_TEXT) = get(name)?.stringValue(limit)

private fun JsonObject.flag(name: String): Boolean {
    val value = get(name) ?: return false
    require(value.isJsonPrimitive && value.asJsonPrimitive.isBoolean)
    return value.asBoolean
}

private fun JsonObject.codexMeta(): JsonObject? {
    if (!has("_meta")) return null
    val meta = requireNotNull(obj("_meta"))
    val codex = if (meta.has("codex")) requireNotNull(meta.obj("codex")) else null
    for (source in listOfNotNull(meta, codex)) {
        require(!source.flag("isSecret") && !source.flag("secret"))
    }
    return codex
}
