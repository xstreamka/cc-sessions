package dev.xstreamka.ccsessions.core

import com.google.gson.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatQuestionTest {
    private fun json(raw: String) = requireNotNull(parseObject(raw))

    private fun form(properties: String, required: String = "[]") = json("""
        {"mode":"form","message":"Choose","requestedSchema":{
          "type":"object","properties":{$properties},"required":$required}}
    """)

    private fun parse(params: JsonObject) = requireNotNull(ChatQuestion.parse(42L, params))

    private val codex = """
        "question_0":{"type":"string","title":"Which?","description":"Target",
          "_meta":{"codex":{"isOther":true,"isSecret":false}},
          "oneOf":[{"const":"local","title":"Local","description":"On this machine"},
                   {"const":"None of the above","title":"None of the above"}]},
        "question_0_note":{"type":"string","title":"Additional answer or note",
          "_meta":{"codex":{"role":"user_note","questionId":"question_0","isSecret":false}}}
    """

    @Test fun requiredCodexChoiceAcceptsAnExplicitNoteButNeverTheSentinelAlone() {
        val question = parse(form(codex, """["question_0"]"""))
        assertEquals(42L, question.id)
        assertFalse(question.async)
        val field = question.fields.first()
        assertTrue(field.required)
        assertEquals("Which?", field.title)
        assertEquals("Target", field.description)
        assertEquals(QuestionChoice("local", "Local", "On this machine"), field.options.first())
        assertEquals("question_0", question.fields.last().noteFor)

        val other = mapOf("question_0" to listOf("None of the above"))
        val note = mapOf("question_0_note" to listOf("Remote"))
        assertNull(question.content(emptyMap()))
        assertNull(question.content(other))
        assertNull(question.content(other + ("question_0_note" to listOf("   "))))
        val expected = json("""{"question_0":"None of the above","question_0_note":"Remote"}""")
        assertEquals(expected, question.content(note))
        assertEquals(expected, question.content(other + note))
        assertEquals(json("""{"question_0":"local","question_0_note":"Remote"}"""),
            question.content(note + ("question_0" to listOf("local"))))
    }

    @Test fun directlyConstructedFieldsAlsoAcceptANoteForARequiredCodexPick() {
        val pick = QuestionField("question_0", "Choose", required = true, options = listOf(
            QuestionChoice("local", "Local"), QuestionChoice("None of the above", "None of the above"),
        ))
        val note = QuestionField("question_0_note", "Note", noteFor = pick.key)
        val question = ChatQuestion(1, "Choose", listOf(pick, note))
        assertEquals(json("""{"question_0":"None of the above","question_0_note":"Remote"}"""),
            question.content(mapOf(note.key to listOf("Remote"))))
    }

    @Test fun asyncCodexUsesMetadataAndDoesNotInventOptionalPicks() {
        val request = form(codex.replace("question_0_note", "question_0_note1"))
        request.add("_meta", json("""{"codex":{"delivery":"async"}}"""))
        request.obj("requestedSchema")!!.remove("required")
        val question = parse(request)
        assertTrue(question.async)
        assertEquals("Choose", question.message)
        assertEquals("question_0", question.fields.last().noteFor)
        assertNull(question.content(mapOf("question_0" to listOf("None of the above"))))
        assertEquals(json("""{"question_0_note1":"Other"}"""),
            question.content(mapOf("question_0_note1" to listOf("Other"))))
    }

    @Test fun claudeCustomAnswersStaySeparateFromSingleAndMultiplePicks() {
        val question = parse(form("""
            "question_0":{"type":"string","oneOf":[{"const":"a","title":"A"}]},
            "question_0_custom":{"type":"string","title":"Other"},
            "question_1_custom":{"type":"string","title":"Other"},
            "question_1":{"type":"array","items":{"anyOf":[
              {"const":"x","title":"X","description":"First","_meta":{"_claude/askUserQuestionOption":{"preview":"..."}}},
              {"const":"y","title":"Y"}]}},
            "question_2_custom":{"type":"string"}
        """))
        assertEquals(listOf(null, "question_0", "question_1", null, null), question.fields.map { it.noteFor })
        val multi = question.fields[3]
        assertTrue(multi.multiple)
        assertEquals(QuestionChoice("x", "X", "First"), multi.options.first())
        val custom = mapOf("question_0_custom" to listOf("Other"), "question_1_custom" to listOf("Plus"))
        assertEquals(json("""{"question_0_custom":"Other","question_1_custom":"Plus"}"""), question.content(custom))
        assertEquals(json("""{"question_0":"a","question_0_custom":"Other","question_1":["y"],"question_1_custom":"Plus"}"""),
            question.content(custom + mapOf("question_0" to listOf("a"), "question_1" to listOf("y"))))
    }

    @Test fun aRegularClaudeOptionWithTheSameLabelIsNotACodexSentinel() {
        val question = parse(form("""
            "question_0":{"type":"string","enum":["None of the above","B"]},
            "question_0_custom":{"type":"string","title":"Other"}
        """))
        assertEquals(json("""{"question_0":"None of the above"}"""),
            question.content(mapOf("question_0" to listOf("None of the above"))))
    }

    @Test fun aNoteCannotReplaceAnUnrelatedRequiredAnswer() {
        val question = parse(form("""$codex,"name":{"type":"string"}""", """["question_0","name"]"""))
        assertNull(question.content(mapOf("question_0_note" to listOf("Remote"))))
    }

    @Test fun requiredTextCountsUnicodeCharactersAndSkipsBlankOptionalText() {
        val question = parse(form("""
            "text":{"type":"string","minLength":2,"maxLength":3},
            "extra":{"type":"string","default":"unused"}
        """, """["text"]"""))
        for (invalid in listOf("", "  ", "😀", "abcd")) {
            assertNull(question.content(mapOf("text" to listOf(invalid))))
        }
        assertNull(question.content(mapOf("extra" to listOf("abc"))))
        assertNull(question.content(mapOf("text" to listOf("ab", "cd"))))
        assertEquals(json("""{"text":"😀ab"}"""),
            question.content(mapOf("text" to listOf("😀ab"), "extra" to listOf(" "))))
    }

    @Test fun onlySchemaValuesAndKeysCanBeSubmitted() {
        val question = parse(form("""
            "pick":{"type":"string","enum":["a","b"],"default":"b"},
            "many":{"type":"array","minItems":2,"maxItems":2,"items":{"type":"string","enum":["x","y","z"]}}
        """))
        val pick = mapOf("pick" to listOf("a"))
        assertNull(question.content(emptyMap()))
        assertNull(question.content(mapOf("many" to emptyList())))
        assertNull(question.content(pick + ("injected" to listOf("x"))))
        assertNull(question.content(mapOf("pick" to listOf("c"))))
        assertNull(question.content(mapOf("pick" to listOf("a", "b"))))
        for (invalid in listOf(listOf("x"), listOf("x", "x"), listOf("x", "bad"), listOf("x", "y", "z"))) {
            assertNull(question.content(pick + ("many" to invalid)))
        }
        assertEquals(json("""{"pick":"a","many":["z","x"]}"""),
            question.content(pick + ("many" to listOf("z", "x"))))
    }

    @Test fun credentialIdentifiersAndTokenPromptsRejectTheForm() {
        for (key in listOf("refresh_token", "private_key", "recovery_code", "api_key")) {
            assertNull(key, ChatQuestion.parse(1, form(""""$key":{"type":"string","title":"Value"}""")))
        }
        for (title in listOf("Введите токен", "Please enter a token", "Paste your token")) {
            assertNull(title, ChatQuestion.parse(1, form(""""value":{"type":"string","title":"$title"}""")))
        }
    }

    @Test fun optionsCannotAskForCredentialsInTheCustomAnswer() {
        for (attr in listOf("title", "description")) {
            val request = form("""
                "question_0":{"type":"string","oneOf":[{"const":"ok","$attr":"Введите токен в комментарии"}]},
                "question_0_custom":{"type":"string"}
            """)
            assertNull(ChatQuestion.parse(1, request))
        }
    }

    @Test fun tokenCountsAndApiKeyRotationAreOrdinaryQuestions() {
        val request = form("""
            "token_count":{"type":"string","title":"Enter a token count"},
            "api_key_rotation":{"type":"string","title":"API key rotation","enum":["weekly","monthly"]}
        """)
        request.addProperty("message", "Choose API key rotation and token limits")
        assertEquals(2, parse(request).fields.size)
    }

    @Test fun unsupportedOrSensitiveFieldsRejectTheWholeForm() {
        for (bad in listOf(
            """{"type":"boolean"}""", """{"type":"number"}""", """{"type":"object"}""",
            """{"type":"string","format":"password"}""", """{"type":"string","writeOnly":true}""",
            """{"type":"string","title":"Password"}""", """{"type":"string","_meta":{"codex":{"isSecret":true}}}""",
            """{"type":"string","_meta":{"codex":{"isSecret":"false"}}}""",
            """{"type":"string","default":false}""", """{"type":"array","items":{"enum":["x"]},"minItems":2}""",
            """{"type":"string","pattern":"abc"}""", """{"type":"string","enum":[]}""",
            """{"type":"string","enum":["x",2]}""", """{"type":"string","enum":["x","x"]}""",
            """{"type":"string","oneOf":[{"const":false,"title":"No"}]}""",
            """{"type":"string","enum":["x"],"oneOf":[{"const":"x","title":"X"}]}""",
            """{"type":"array","items":{"type":"string"}}""", """{"type":"array","items":{"anyOf":[{}]}}""",
            """{"type":"string","minLength":-1}""", """{"type":"string","maxLength":"2"}""",
            """{"type":"string","minLength":3,"maxLength":2}""",
            """{"type":"string","_meta":{"codex":{"role":"user_note","questionId":"missing"}}}"""
        )) {
            assertNull(bad, ChatQuestion.parse(1, form(""""ok":{"type":"string"},"bad":$bad""")))
        }
    }

    @Test fun malformedRequestsAndUnknownRequiredFieldsFailClosed() {
        val field = """"answer":{"type":"string"}"""
        for (request in listOf(
            form(""), form(field, """["other"]"""), form(field, """["answer","answer"]"""), form(field, "true"),
            form(field).apply { addProperty("mode", "url") },
            form(field).apply { addProperty("url", "https://example.invalid") },
            form(field).apply { addProperty("message", 1) },
            form(field).apply { addProperty("message", "Enter your password") },
            form(field).apply { add("_meta", json("""{"codex":{"isSecret":true}}""")) },
            form(field).apply { obj("requestedSchema")!!.addProperty("description", "Enter a secret") },
            form(field).apply { obj("requestedSchema")!!.addProperty("type", "array") }
        )) assertNull(ChatQuestion.parse(1, request))
    }

    @Test fun oversizedInputsAreRejectedWithoutTruncation() {
        val fields = (1..100).joinToString { """"q$it":{"type":"string"}""" }
        val choices = (1..1000).joinToString { """"v$it"""" }
        val huge = "x".repeat(100_000)
        assertNull(ChatQuestion.parse(1, form(fields)))
        assertNull(ChatQuestion.parse(1, form(""""q":{"type":"string","enum":[$choices]}""")))
        assertNull(ChatQuestion.parse(1, form(""""q":{"type":"string","title":"$huge"}""")))
        val question = parse(form(""""q":{"type":"string"}"""))
        assertNull(question.content(mapOf("q" to listOf(huge))))
    }
}
