package dev.xstreamka.ccsessions.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.Instant

class CodexUsageParserTest {
    private fun json(raw: String) = requireNotNull(parseObject(raw))
    private fun account(accounts: String) =
        CodexUsageParser.account(json("""{"state":"authenticated","accounts":[$accounts]}"""))
    private fun legacy(status: String) = CodexUsageParser.legacyAccount(json("""{"authStatus":$status}"""))
    private fun limits(meters: String) =
        CodexUsageParser.limits(json("""{"pools":[{"poolId":"codex","meters":[$meters]}]}"""))

    @Test fun claudeExceededOverridesMissingOrStalePercent() {
        val result = CodexUsageParser.limits(json("""{"pools":[{"poolId":"plan","meters":[
            {"window":"PT5H","status":"exceeded"},{"window":"P7D","status":"exceeded","usedPercent":83}
        ]}]}"""), ChatAgent.CLAUDE)
        assertEquals(listOf(0, 0), result.map { it.remaining })
    }

    @Test
    fun bothFormatsShowTheSamePlanAndEmail() {
        val expected = CodexAccount("a@example.test", "ChatGPT Pro")
        assertEquals(expected, account("""{"label":"ChatGPT Prolite","email":"a@example.test","active":true}"""))
        assertEquals(expected, legacy("""{"kind":"account","label":"ChatGPT Prolite",
            "account":{"email":"a@example.test","plan":"prolite"}}"""))
    }

    @Test
    fun activeAccountWinsAndEmailTakesPrecedenceOverName() {
        assertEquals(CodexAccount("b@example.test", "ChatGPT Plus"), account("""
            {"active":false,"email":"a@example.test"},
            {"active":true,"email":" b@example.test ","name":"Demo","label":"ChatGPT Plus"}
        """))
    }

    @Test
    fun singleAccountCanUseNameAndBarePlan() {
        assertEquals(CodexAccount("Demo", "Pro"), account("""{"email":" ","name":"Demo","label":"ProLite"}"""))
        assertEquals(CodexAccount("Demo", "Pro"), legacy("""{"kind":"account","account":{"name":"Demo","plan":"prolite"}}"""))
    }

    @Test
    fun codexStillUsesStandardFieldsAndRejectsUnknownLegacyKinds() {
        assertEquals(CodexAccount("Demo", "ChatGPT Plus"), account("""
            {"kind":"future","name":"Demo","label":"ChatGPT Plus","_meta":{"claudeCode":{"kind":"api_key"}}}
        """))
        assertNull(legacy("""{"kind":"unknown","label":"API key"}"""))
    }

    @Test
    fun ambiguousAndInactiveAccountsAreNotSelected() {
        assertNull(account("""{"name":"A"},{"name":"B"}"""))
        assertNull(account("""{"name":"A","active":true},{"name":"B","active":true}"""))
        assertNull(account("""{"name":"A","active":false}"""))
        assertNull(account("""{"name":"A","active":"true"}"""))
    }

    @Test
    fun ignoredFieldsAndMalformedValuesNeverSupplyAnAccount() {
        assertNull(account("""{"email":{},"name":false,"label":[],"details":"x","description":"y","_meta":{"email":"z"}}"""))
        assertNull(legacy("""{"kind":"account","account":{"details":"x","description":"y","_meta":{"plan":"z"}}}"""))
        assertNull(legacy("""{"kind":"unknown","label":"ChatGPT Pro"}"""))
        assertNull(CodexUsageParser.account(json("""{"state":"unauthenticated","accounts":[{"name":"Demo"}]}""")))
        assertNull(CodexUsageParser.account(json("""{"state":"unknown","accounts":[{"name":"Demo"}]}""")))
    }

    @Test
    fun apiKeyNeverExposesAccountFieldsOrRawLabel() {
        val safe = CodexAccount("API key", null)
        assertEquals(safe, account("""{"label":"OpenAI API key (example)","name":"hidden","email":"a@example.test"}"""))
        assertEquals(safe, account("""{"label":"API key sk-synthetic","email":"hidden"}"""))
        assertEquals(safe, legacy("""{"kind":"apiKey","label":"hidden","account":{"plan":"hidden"}}"""))
        assertEquals(safe, legacy("""{"kind":"api_key","label":"hidden"}"""))
        assertNull(account("""{"label":"sk-synthetic"}"""))
    }

    @Test
    fun apiKeyInFallbackNameIsAlsoRedacted() {
        assertEquals(CodexAccount("API key", null), account("""{"name":"API key (example)"}"""))
    }

    private fun claude(fields: String) = CodexUsageParser.account(
        json("""{"state":"authenticated","accounts":[{"active":true,$fields}]}"""), ChatAgent.CLAUDE)

    private fun claudeLegacy(fields: String) =
        CodexUsageParser.legacyAccount(json("""{"authStatus":{$fields}}"""), ChatAgent.CLAUDE)

    @Test
    fun claudeKeepsTheTierLabelAndOnlyTheDisplayIdentity() {
        val expected = CodexAccount("a@example.test", "Claude Ultra")
        assertEquals(expected, claude("""
            "email":"a@example.test","label":"Claude Ultra","organization":"hidden","description":"hidden",
            "_meta":{"claudeCode":{"kind":"account","plan":"max","detail":"hidden"}}
        """))
        assertEquals(expected, claudeLegacy("""
            "kind":"account","label":"Claude Ultra","detail":"hidden",
            "account":{"email":"a@example.test","plan":"max","organization":"hidden"}
        """))
        assertEquals(CodexAccount("Demo", "Claude Pro"), claude("""
            "name":"Demo","_meta":{"claudeCode":{"kind":"account","plan":"pro"}}
        """))
        assertEquals(CodexAccount(null, "Claude subscription"), claudeLegacy("""
            "kind":"account","label":"Claude subscription","detail":"OAuth token"
        """))
    }

    @Test
    fun claudeDoesNotExposeCredentialsOrProviderDetails() {
        val key = CodexAccount("API key", null)
        assertEquals(key, claude("""
            "label":"hidden","email":"a@example.test","_meta":{"claudeCode":{"kind":"api_key","detail":"hidden"}}
        """))
        assertEquals(key, claudeLegacy("""
            "kind":"api_key","label":"Anthropic API key","detail":"hidden"
        """))
        assertEquals(CodexAccount("Custom model gateway", null), claude("""
            "label":"Custom model gateway","description":"hidden","name":"hidden",
            "_meta":{"claudeCode":{"kind":"gateway","detail":"hidden","plan":"hidden"}}
        """))
        assertEquals(CodexAccount("AWS Bedrock", null), claudeLegacy("""
            "kind":"external","label":"AWS Bedrock","detail":"hidden","account":{"email":"hidden"}
        """))
        assertNull(claude("""
            "email":"sk-ant-synthetic","name":"Bearer synthetic","description":"hidden","organization":"hidden",
            "_meta":{"claudeCode":{"kind":"account","plan":"sk-ant-synthetic","detail":"hidden","email":"hidden"}}
        """))
        assertNull(claudeLegacy("""
            "kind":"none","label":"Not logged in"
        """))
    }

    @Test
    fun claudeOnlyUsesPlanEvenWhenOtherPoolsHaveWindows() {
        val other = """[{"window":"P7D","usedPercent":90}]"""
        val params = json("""{"pools":[
            {"poolId":"extra_usage","meters":$other},{"poolId":"seven_day_opus","meters":$other},
            {"poolId":"codex","meters":$other},
            {"poolId":"plan","state":"exhausted","meters":[
                {"meterId":"seven_day","window":"P7D","usedPercent":16.7,"resetsAt":"2026-12-26T14:10:00Z"},
                {"meterId":"five_hour","window":"PT5H","usedPercent":100,"status":"exceeded"}
            ]}
        ]}""")
        assertEquals(listOf(CodexLimit(300, 0, null), CodexLimit(10080, 83, Instant.parse("2026-12-26T14:10:00Z"))),
            CodexUsageParser.limits(params, ChatAgent.CLAUDE))
        assertEquals(listOf(CodexLimit(10080, 10, null)), CodexUsageParser.limits(params))
    }

    @Test
    fun claudeWithoutUsageDoesNotInventRemainingPercent() {
        val params = json("""{"pools":[
            {"poolId":"extra_usage","meters":[{"meterId":"monthly_cap","usedPercent":20,"unit":"USD"}]},
            {"poolId":"plan","state":"unavailable","meters":[{"window":"P7D","usedPercent":15}]},
            {"poolId":"plan","meters":[{"window":"PT5H","status":"ok"}]}
        ]}""")
        assertEquals(emptyList<CodexLimit>(), CodexUsageParser.limits(params, ChatAgent.CLAUDE))
    }

    @Test
    fun onlyGeneralPoolContributesAndWindowDeterminesOrder() {
        val meters = """[{"meterId":"primary","window":"P7D","usedPercent":29,"resetsAt":"2026-12-26T14:10:00Z"},
            {"meterId":"secondary","window":"PT5H","usedPercent":0,"resetsAt":"2026-12-26T17:10:00+03:00"}]"""
        val other = """{"poolId":"credits","meters":$meters},{"poolId":"codex-model","meters":$meters}"""
        val reset = Instant.parse("2026-12-26T14:10:00Z")
        assertEquals(emptyList<CodexLimit>(), CodexUsageParser.limits(json("""{"pools":[$other]}""")))
        assertEquals(listOf(CodexLimit(300, 100, reset), CodexLimit(10080, 71, reset)),
            CodexUsageParser.limits(json("""{"pools":[null,$other,{"poolId":"codex","meters":$meters}]}""")))
    }

    @Test
    fun unavailableCodexPoolIgnoresStaleMeters() {
        val params = json("""{"pools":[{"poolId":"codex","state":"unavailable",
            "meters":[{"window":"PT5H","usedPercent":29}]}]}""")
        assertEquals(emptyList<CodexLimit>(), CodexUsageParser.limits(params))
    }

    @Test
    fun nonFinitePercentOnlySkipsTheBrokenMeter() {
        val params = json("""{"pools":[{"poolId":"codex","meters":[
            {"window":"PT5H"},{"window":"P7D","usedPercent":29}]}]}""")
        val meters = params.arr("pools")!![0].asJsonObject.arr("meters")!!
        meters[0].asJsonObject.addProperty("usedPercent", Double.NaN)
        assertEquals(listOf(CodexLimit(10080, 71, null)), CodexUsageParser.limits(params))
    }

    @Test
    fun arbitraryWindowsClampRemainingAndKeepInvalidResetAbsent() {
        assertEquals(listOf(CodexLimit(45, 100, null), CodexLimit(1590, 0, null)), limits("""
            {"window":"P1DT2H30M","usedPercent":120,"resetsAt":"invalid"},
            {"window":"PT45M","usedPercent":-4}
        """))
    }

    @Test
    fun brokenMetersDoNotCreateLimitsOrHideValidOnes() {
        assertEquals(listOf(CodexLimit(1, 58, null)), limits("""
            null, false, {}, {"meterId":"primary","usedPercent":22},
            {"window":"PT5H"}, {"window":"P7D","usedPercent":null},
            {"window":"P7D","usedPercent":"9"}, {"window":"P7D","usedPercent":{}},
            {"window":"P0D","usedPercent":2}, {"window":"-PT5H","usedPercent":3},
            {"window":"P1DT-1H","usedPercent":3}, {"window":"PT1M30S","usedPercent":4},
            {"window":"P999999999999999999999D","usedPercent":4},
            {"window":"PT1M","usedPercent":42,"resetsAt":[]}
        """))
    }
}
