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
        assertEquals(safe, legacy("""{"kind":"apiKey","label":"hidden","account":{"plan":"hidden"}}"""))
        assertEquals(safe, legacy("""{"kind":"api_key","label":"hidden"}"""))
        assertNull(account("""{"label":"sk-synthetic"}"""))
    }

    @Test
    fun apiKeyInFallbackNameIsAlsoRedacted() {
        assertEquals(CodexAccount("API key", null), account("""{"name":"API key (example)"}"""))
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
