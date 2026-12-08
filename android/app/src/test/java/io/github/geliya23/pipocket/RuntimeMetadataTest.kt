package io.github.geliya23.pipocket

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import java.util.Locale

class RuntimeMetadataTest {
    private fun objectOf(text: String) = Json.parseToJsonElement(text).jsonObject
    private fun model(input: String = "[\"text\",\"image\"]") = ModelMetadata.parse(objectOf("""
        {"id":"vision","provider":"example","name":"Vision","input":$input,"reasoning":true,
         "contextWindow":200000,"maxTokens":8192,"cost":{"input":0,"output":2.5,"cacheRead":0.1,"cacheWrite":1}}
    """))!!

    @Test fun fullModelMetadataKeepsCapabilitiesAndPricesTyped() {
        val info = model()
        assertTrue(info.supportsImages)
        assertEquals(setOf("text", "image"), info.input)
        assertEquals(200000L, info.contextWindow)
        assertEquals(8192L, info.maxTokens)
        assertEquals(0.0, info.prices!!.input!!, 0.0)
        assertEquals(2.5, info.prices!!.output!!, 0.0)
        assertNull(ModelMetadata.imageBlockReason(info))
        assertTrue(info.summary().contains("支持"))
    }

    @Test fun unknownOrMalformedInputNeverGrantsImages() {
        for (input in listOf("null", "[]", "[\"image\",123]", "[\"image\",\"audio\"]", "\"image\"")) {
            val info = model(input)
            assertNull(info.input)
            assertFalse(info.supportsImages)
            assertTrue(ModelMetadata.imageBlockReason(info)!!.contains("未知"))
        }
        assertTrue(ModelMetadata.imageBlockReason(model("[\"text\"]"))!!.contains("不支持"))
        assertTrue(ModelMetadata.imageBlockReason(null)!!.contains("未知"))
        assertTrue(ModelMetadata.imageBlockReason(model(), changing = true)!!.contains("切换"))
    }

    @Test fun malformedModelsAndUntrustedFieldsAreNotExposed() {
        assertNull(ModelMetadata.parse(objectOf("""{"provider":"x","name":"no id"}""")))
        val parsed = ModelMetadata.parse(objectOf("""{"id":"m","input":["text"],"contextWindow":-1,"maxTokens":"8192","reasoning":"true","cost":{"input":-2,"output":"0"},"baseUrl":"SECRET"}"""))!!
        assertNull(parsed.contextWindow); assertNull(parsed.maxTokens); assertNull(parsed.reasoning)
        assertNull(parsed.prices!!.input); assertNull(parsed.prices!!.output)
        assertFalse(parsed.summary().contains("SECRET"))
    }

    @Test fun levelsAreOnlyServerChoicesIncludingMaxNeverFixedFallback() {
        assertEquals(listOf("off", "max"), ModelMetadata.levels(objectOf("""{"levels":["off","max","max","future",false]}""")))
        assertTrue(ModelMetadata.levels(objectOf("{}" )).isEmpty())
        assertTrue(ModelMetadata.levels(objectOf("""{"levels":null}""")).isEmpty())
    }

    @Test fun statsNullIsNotZeroAndCompactedContextIsExplicitlyUnknown() {
        val usage = StatsMetadata.parse(objectOf("""{"userMessages":0,"tokens":{"input":0,"output":null,"cacheRead":4,"total":4},"cost":0,"contextUsage":{"tokens":null,"contextWindow":200000,"percent":null},"sessionFile":"SECRET_PATH"}"""))
        assertEquals(0L, usage.userMessages)
        assertEquals(0L, usage.tokens!!.input)
        assertNull(usage.tokens!!.output)
        assertEquals(0.0, usage.cost!!, 0.0)
        assertNull(usage.context!!.tokens); assertNull(usage.context!!.percent)
        assertTrue(usage.summary().contains("输入 0 · 输出 未知"))
        assertTrue(usage.summary().contains("压缩后"))
        assertTrue(usage.summary().contains("全会话累计"))
        assertFalse(usage.summary().contains("SECRET_PATH"))
        assertNull(StatsMetadata.parse(objectOf("{}" )).context)
    }

    @Test fun statsRejectsNegativeStringAndNonFiniteValues() {
        val usage = StatsMetadata.parse(objectOf("""{"userMessages":-1,"assistantMessages":"0","tokens":{"total":-1},"cost":"NaN","contextUsage":{"tokens":"3","percent":-1,"contextWindow":0}}"""))
        assertNull(usage.userMessages); assertNull(usage.assistantMessages)
        assertNull(usage.tokens!!.total); assertNull(usage.cost)
        assertNull(usage.context!!.tokens); assertNull(usage.context!!.percent); assertNull(usage.context!!.contextWindow)
    }

    @Test fun searchNormalizesUnicodeIndependentlyOfDeviceLocale() {
        val previous = Locale.getDefault()
        try {
            Locale.setDefault(Locale("tr", "TR"))
            assertEquals("index", SessionSearchPolicy.normalize("  INDEX  "))
            assertEquals("你好😀", SessionSearchPolicy.normalize(" 你好😀 "))
            assertEquals("😀".repeat(128), SessionSearchPolicy.normalize("😀".repeat(128)))
            for (query in listOf("a".repeat(129), "😀".repeat(129), " ".repeat(129), "İ".repeat(128))) {
                try { SessionSearchPolicy.normalize(query); fail("query must be bounded") } catch (_: IllegalArgumentException) { }
            }
        } finally { Locale.setDefault(previous) }
    }

    @Test fun partialReasonsUseSafeLabelsNotRawProviderText() {
        assertEquals(listOf("部分会话名称超过扫描限制", "部分会话记录无法安全读取"), SessionSearchPolicy.partialReasons(objectOf("""{"partialReasons":["nameScanLimit","invalidRecord","raw secret","nameScanLimit"]}""")))
        assertFalse(SessionSearchPolicy.INDEX_LIMIT.contains("HTTP"))
    }

    @Test fun metadataReceiptsRequireExactIdCommandEpochAndModelGeneration() {
        val ticket = RuntimeRequestIdentity("new-id", "get_available_thinking_levels", 2, 3)
        val response = objectOf("""{"id":"new-id","command":"get_available_thinking_levels","success":true,"data":{"levels":["max"]}}""")
        assertTrue(ticket.accepts(response, 2, 3))
        assertFalse(ticket.accepts(response, 1, 3))
        assertFalse(ticket.accepts(response, 2, 4))
        assertFalse(ticket.accepts(JsonObject(response + ("id" to JsonPrimitive("old-id"))), 2, 3))
        assertFalse(ticket.accepts(JsonObject(response + ("command" to JsonPrimitive("get_state"))), 2, 3))
        assertFalse(ticket.accepts(JsonObject(response + ("success" to JsonPrimitive("true"))), 2, 3))
        assertTrue(ticket.accepts(response, 2, 4, modelBound = false))
        assertFalse(ticket.accepts(response, 1, 4, modelBound = false))
    }

    @Test fun statsInflightTriggersCoalesceIntoExactlyOneThrottledTail() {
        val refresh = StatsRefreshCoalescer()
        assertTrue(refresh.request(inFlight = false)) // hello starts the read
        repeat(20) { assertFalse(refresh.request(inFlight = true)) } // settled/manual triggers
        assertTrue(refresh.takePending()) // response, failure, or timeout drains the same flag
        assertFalse(refresh.takePending()) // never one retry per trigger
        assertEquals(1_750L, refresh.remainingDelay(lastStartedAt = 1_000, now = 1_250))
        assertEquals(0L, refresh.remainingDelay(lastStartedAt = 1_000, now = 3_000))
        assertTrue(refresh.request(inFlight = false)) // exactly one trailing read may now start
        assertFalse(refresh.takePending()) // its reply alone must not cause a read loop
    }

    @Test fun statsTimeoutAndRefusalKeepPendingTailButResetDiscardsIt() {
        for (finishAt in listOf(1_010L, 16_000L)) { // local refusal, 15 second timeout
            val refresh = StatsRefreshCoalescer()
            assertTrue(refresh.request(inFlight = false))
            assertFalse(refresh.request(inFlight = true))
            assertTrue(refresh.takePending())
            assertEquals(if (finishAt == 1_010L) 1_990L else 0L,
                refresh.remainingDelay(lastStartedAt = 1_000, now = finishAt))
            assertFalse(refresh.takePending())
        }
        val refresh = StatsRefreshCoalescer()
        assertFalse(refresh.request(inFlight = true))
        refresh.reset()
        assertFalse(refresh.takePending()) // session/config/disconnect reset cannot leak old work
        assertEquals(0L, refresh.remainingDelay(Long.MIN_VALUE, 100))
        assertTrue(refresh.request(inFlight = false))
        assertFalse(refresh.takePending()) // no trigger: no automatic retry after refusal
    }

    @Test fun historyIdentityRejectsEveryStaleDimensionAndBranchMismatch() {
        val page = HistoryPageIdentity("session", 2, 3, "opaque.branch", "opaque.cursor")
        assertTrue(page.matches("session", 2, 3, "opaque.branch", "opaque.cursor"))
        assertFalse(page.matches("other", 2, 3, "opaque.branch", "opaque.cursor"))
        assertFalse(page.matches("session", 4, 3, "opaque.branch", "opaque.cursor"))
        assertFalse(page.matches("session", 2, 4, "opaque.branch", "opaque.cursor"))
        assertFalse(page.matches("session", 2, 3, "other", "opaque.cursor"))
        assertFalse(page.matches("session", 2, 3, "opaque.branch", "other"))
        assertTrue(page.acceptsResponse(objectOf("""{"branchId":"opaque.branch","seq":999}""")))
        assertFalse(page.acceptsResponse(objectOf("""{"branchId":"changed","seq":2}""")))
        assertFalse(page.acceptsResponse(objectOf("""{"seq":3}""")))
        assertFalse(page.acceptsResponse(objectOf("""{"branchId":null}""")))
    }
}
