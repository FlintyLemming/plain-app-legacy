package com.ismartcoding.plain.features.telephony.sms

import com.ismartcoding.plain.lib.JsonHelper
import kotlin.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SmsConversationReconcilerTest {
    private fun ts(seconds: Long): Instant = Instant.fromEpochSeconds(seconds)

    @Test
    fun `reconciles stale threads_secret message counts to match visible SMS total`() {
        val providerRows = listOf(
            SmsConversationRowFacts("1", "95555", "old 95555 snippet", ts(1000), 7, true, listOf("95555")),
            SmsConversationRowFacts("2", "106818461999978", "sp snippet", ts(900), 1, true, listOf("106818461999978")),
            SmsConversationRowFacts("3", "10086", "carrier snippet", ts(800), 1, true, listOf("10086")),
        )
        val messages = buildList {
            // 9 visible SMS in thread 1 (7 normal + 2 newly-visible OTP)
            for (i in 1..9) {
                add(SmsThreadMessageFact(id = i.toString(), threadId = "1", date = ts(900L + i * 10L), read = true))
            }
            add(SmsThreadMessageFact(id = "10", threadId = "2", date = ts(900), read = true))
            add(SmsThreadMessageFact(id = "11", threadId = "3", date = ts(800), read = true))
        }

        val aggregates = SmsConversationReconciler.aggregate(messages)
        val candidates = SmsConversationReconciler.planCandidates(providerRows, aggregates)

        // Thread 1 count differs (9 != 7) -> needs snippet hydration; threads 2 and 3 are clean -> zero hydration needed.
        assertEquals(listOf("9"), SmsConversationReconciler.smsIdsForHydration(candidates))

        val rows = SmsConversationReconciler.applyHydration(
            candidates = candidates,
            hydratedSms = mapOf("9" to SmsHydratedRow(address = "95555", body = "latest 95555 message")),
        )

        assertEquals(3, rows.size)
        assertEquals(11, rows.sumOf { it.messageCount })
        assertEquals("1", rows[0].id)
        assertEquals(9, rows[0].messageCount)
        assertEquals("latest 95555 message", rows[0].snippet)
        assertEquals(listOf("95555"), rows[0].addresses)
        assertEquals(1, rows[1].messageCount)
        assertEquals("sp snippet", rows[1].snippet)
        assertEquals(1, rows[2].messageCount)
        assertEquals("carrier snippet", rows[2].snippet)
    }

    @Test
    fun `synthesizes missing OTP-only thread omitted by threads_secret`() {
        val providerRows = listOf(
            SmsConversationRowFacts("1", "95555", "bank alert", ts(1000), 1, true, listOf("95555")),
        )
        val messages = listOf(
            SmsThreadMessageFact(id = "10", threadId = "1", date = ts(1000), read = true),
            SmsThreadMessageFact(id = "20", threadId = "42", date = ts(1500), read = true),
            SmsThreadMessageFact(id = "21", threadId = "42", date = ts(2000), read = false),
        )

        val aggregates = SmsConversationReconciler.aggregate(messages)
        val candidates = SmsConversationReconciler.planCandidates(providerRows, aggregates)

        assertEquals(listOf("42", "1"), candidates.map { it.threadId })
        assertEquals(listOf("21"), SmsConversationReconciler.smsIdsForHydration(candidates))

        val rows = SmsConversationReconciler.applyHydration(
            candidates = candidates,
            hydratedSms = mapOf("21" to SmsHydratedRow(address = "10690001", body = "Your code is 123456")),
        )

        assertEquals(2, rows.size)
        val synthesized = rows[0]
        assertEquals("42", synthesized.id)
        assertEquals(2, synthesized.messageCount)
        assertEquals(ts(2000), synthesized.date)
        assertFalse(synthesized.read)
        assertEquals("10690001", synthesized.address)
        assertEquals(listOf("10690001"), synthesized.addresses)
        assertEquals("Your code is 123456", synthesized.snippet)
    }

    @Test
    fun `updates stale snippet and date when aggregate latestDate exceeds provider date`() {
        val providerRows = listOf(
            SmsConversationRowFacts("5", "10086", "stale snippet_secret", ts(1000), 2, true, listOf("10086")),
        )
        val messages = listOf(
            SmsThreadMessageFact(id = "1", threadId = "5", date = ts(1000), read = true),
            SmsThreadMessageFact(id = "2", threadId = "5", date = ts(1800), read = true),
        )

        val aggregates = SmsConversationReconciler.aggregate(messages)
        val candidates = SmsConversationReconciler.planCandidates(providerRows, aggregates)
        assertEquals(listOf("2"), SmsConversationReconciler.smsIdsForHydration(candidates))

        val rows = SmsConversationReconciler.applyHydration(
            candidates = candidates,
            hydratedSms = mapOf("2" to SmsHydratedRow(address = "10086", body = "newer OTP body")),
        )

        assertEquals(1, rows.size)
        assertEquals(ts(1800), rows[0].date)
        assertEquals("newer OTP body", rows[0].snippet)
        assertEquals(2, rows[0].messageCount)
    }

    @Test
    fun `refreshes stale snippet_secret even when provider date equals aggregate latestDate`() {
        // Huawei EMUI threads_secret selects real `date` alongside stale `snippet_secret` and `message_count_secret`.
        val providerRows = listOf(
            SmsConversationRowFacts("7", "95555", "older non-secret snippet", ts(2000), 1, true, listOf("95555")),
        )
        val messages = listOf(
            SmsThreadMessageFact(id = "1", threadId = "7", date = ts(1000), read = true),
            SmsThreadMessageFact(id = "2", threadId = "7", date = ts(2000), read = true),
        )

        val aggregates = SmsConversationReconciler.aggregate(messages)
        val candidates = SmsConversationReconciler.planCandidates(providerRows, aggregates)
        assertTrue(candidates.single().needsSnippet)
        assertEquals(listOf("2"), SmsConversationReconciler.smsIdsForHydration(candidates))

        val rows = SmsConversationReconciler.applyHydration(
            candidates = candidates,
            hydratedSms = mapOf("2" to SmsHydratedRow(address = "95555", body = "actual latest message")),
        )

        assertEquals("actual latest message", rows.single().snippet)
        assertEquals(2, rows.single().messageCount)
    }

    @Test
    fun `falls back to another SMS address in same thread when latest SMS address is blank`() {
        val messages = listOf(
            SmsThreadMessageFact(id = "100", threadId = "9", date = ts(1000), read = true),
            SmsThreadMessageFact(id = "101", threadId = "9", date = ts(2000), read = true),
        )
        val aggregates = SmsConversationReconciler.aggregate(messages)
        val candidates = SmsConversationReconciler.planCandidates(emptyList(), aggregates)

        val hydratedSms = mapOf("101" to SmsHydratedRow(address = "", body = "draft or blank-address msg"))
        assertEquals(listOf("9"), SmsConversationReconciler.threadIdsNeedingFallbackSmsAddress(candidates, hydratedSms))

        val rows = SmsConversationReconciler.applyHydration(
            candidates = candidates,
            hydratedSms = hydratedSms,
            fallbackSmsAddresses = mapOf("9" to listOf("+8613800138000", "+8613800138000")),
        )

        assertEquals(listOf("+8613800138000"), rows.single().addresses)
        assertEquals("+8613800138000", rows.single().address)
        assertEquals("draft or blank-address msg", rows.single().snippet)
    }

    @Test
    fun `preserves group MMS canonical addresses and hydrates omitted MMS threads`() {
        val providerRows = listOf(
            SmsConversationRowFacts(
                id = "10",
                address = "+1111",
                snippet = "group mms",
                date = ts(3000),
                messageCount = 1,
                read = true,
                addresses = listOf("+1111", "+2222"),
            ),
        )
        val messages = listOf(
            SmsThreadMessageFact(id = "50", threadId = "10", date = ts(3000), read = true, isMms = true),
            SmsThreadMessageFact(id = "51", threadId = "11", date = ts(4000), read = false, isMms = true),
        )

        val aggregates = SmsConversationReconciler.aggregate(messages)
        val candidates = SmsConversationReconciler.planCandidates(providerRows, aggregates)
        assertEquals(emptyList<String>(), SmsConversationReconciler.smsIdsForHydration(candidates))

        val rows = SmsConversationReconciler.applyHydration(
            candidates = candidates,
            hydratedSms = emptyMap(),
            hydratedMmsSnippets = mapOf("51" to "photo caption"),
            hydratedMmsAddresses = mapOf("51" to listOf("insert-address-token", "+3333", "+4444")),
        )

        assertEquals(listOf("11", "10"), rows.map { it.id })
        assertEquals(listOf("+3333", "+4444"), rows[0].addresses)
        assertEquals("photo caption", rows[0].snippet)
        assertFalse(rows[0].read)
        assertEquals(listOf("+1111", "+2222"), rows[1].addresses)
        assertEquals("group mms", rows[1].snippet)
        assertTrue(rows[1].read)
    }

    @Test
    fun `honors ids filter, empty ids, date DESC sorting, and limit slicing`() {
        val messages = listOf(
            SmsThreadMessageFact(id = "1", threadId = "1", date = ts(100), read = true),
            SmsThreadMessageFact(id = "2", threadId = "2", date = ts(300), read = true),
            SmsThreadMessageFact(id = "3", threadId = "3", date = ts(200), read = true),
            SmsThreadMessageFact(id = "4", threadId = "4", date = ts(400), read = true),
        )
        val aggregates = SmsConversationReconciler.aggregate(messages)

        // Empty ids -> empty result
        assertEquals(emptyList<SmsConversationCandidate>(), SmsConversationReconciler.planCandidates(emptyList(), aggregates, ids = emptyList()))

        // Zero/negative limit -> empty result
        assertEquals(emptyList<SmsConversationCandidate>(), SmsConversationReconciler.planCandidates(emptyList(), aggregates, limit = 0))

        // Top 2 sorted by date DESC -> threads 4 (400), 2 (300)
        val top2 = SmsConversationReconciler.planCandidates(emptyList(), aggregates, limit = 2)
        assertEquals(listOf("4", "2"), top2.map { it.threadId })

        // Filtered by ids -> only requested threads, sorted date DESC
        val filtered = SmsConversationReconciler.planCandidates(emptyList(), aggregates, ids = listOf("1", "3"))
        assertEquals(listOf("3", "1"), filtered.map { it.threadId })
    }

    @Test
    fun `serialized conversation facts keep RFC3339 date and addresses list`() {
        val facts = SmsConversationFacts(
            items = listOf(
                SmsConversationRowFacts(
                    id = "42",
                    address = "95555",
                    snippet = "OTP",
                    date = Instant.parse("2026-12-15T16:50:00Z"),
                    messageCount = 9,
                    read = false,
                    addresses = listOf("95555"),
                ),
            ),
            ownNumbers = listOf("+8613800138000"),
            snippetCandidates = emptyMap(),
        )
        val encoded = JsonHelper.jsonEncode(facts)
        assertTrue(encoded.contains("\"date\":\"2026-12-15T16:50:00Z\""))
        assertTrue(encoded.contains("\"addresses\":[\"95555\"]"))
        assertTrue(encoded.contains("\"messageCount\":9"))
    }
}
