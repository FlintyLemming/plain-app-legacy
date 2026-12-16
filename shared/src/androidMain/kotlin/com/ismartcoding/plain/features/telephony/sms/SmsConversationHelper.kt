package com.ismartcoding.plain.features.telephony.sms

import com.ismartcoding.plain.lib.JsonHelper
import kotlinx.serialization.Serializable

import android.content.Context
import android.provider.BaseColumns
import android.provider.Telephony
import androidx.core.net.toUri
import com.ismartcoding.plain.helpers.ContentWhere
import com.ismartcoding.plain.lib.extensions.find
import com.ismartcoding.plain.lib.extensions.getIntValue
import com.ismartcoding.plain.lib.extensions.getStringValue
import com.ismartcoding.plain.lib.extensions.getTimeSecondsValue
import com.ismartcoding.plain.lib.extensions.getTimeValue
import com.ismartcoding.plain.lib.extensions.queryCursor
import com.ismartcoding.plain.lib.withIO
import com.ismartcoding.plain.platform.telephony.getSims
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

object SmsConversationHelper {
    private const val ID_BATCH_SIZE = 400

    suspend fun facts(context: Context, params: JsonObject): JsonElement = withIO {
        val request = JsonHelper.jsonDecodeFromElement<SmsConversationsRequest>(params)
        val ids = request.ids?.distinct()
        val beforeDates = request.beforeDates
        val limit = request.limit
        val own = getSims().map { it.number }.filter { it.isNotEmpty() }
        val snippetCandidates = beforeDates.mapValues { (id, value) ->
            getSnippetsBeforeDate(context, id, value)
        }
        if ((ids != null && ids.isEmpty()) || (limit != null && limit <= 0)) {
            return@withIO JsonHelper.jsonEncodeToElement(
                SmsConversationFacts(
                    items = emptyList(),
                    ownNumbers = own,
                    snippetCandidates = snippetCandidates,
                ),
            )
        }

        val providerRows = queryProviderConversations(context, ids)
        val aggregates = queryThreadAggregates(context, ids)
        val candidates = SmsConversationReconciler.planCandidates(
            providerRows = providerRows,
            aggregates = aggregates,
            ids = ids,
            limit = limit,
        )

        val hydratedSms = batchReadSmsSnippets(
            context = context,
            smsIds = SmsConversationReconciler.smsIdsForHydration(candidates),
        )
        val fallbackSmsAddresses = batchReadFallbackSmsAddresses(
            context = context,
            threadIds = SmsConversationReconciler.threadIdsNeedingFallbackSmsAddress(candidates, hydratedSms),
        )

        val hydratedMmsSnippets = mutableMapOf<String, String>()
        val hydratedMmsAddresses = mutableMapOf<String, List<String>>()
        for (candidate in candidates) {
            val aggregate = candidate.aggregate ?: continue
            if (!aggregate.latestIsMms) continue
            if (candidate.needsSnippet && aggregate.latestRowId !in hydratedMmsSnippets) {
                val text = SmsHelper.readMmsParts(context, aggregate.latestRowId)
                    .firstNotNullOfOrNull { part -> part.text.takeIf(String::isNotBlank) }
                    .orEmpty()
                if (text.isNotEmpty()) {
                    hydratedMmsSnippets[aggregate.latestRowId] = text
                }
            }
            val hasSmsAddress = aggregate.latestSmsId?.let { hydratedSms[it]?.address }?.isNotBlank() == true ||
                fallbackSmsAddresses[candidate.threadId]?.any(String::isNotBlank) == true
            if (candidate.needsAddress && !hasSmsAddress && aggregate.latestRowId !in hydratedMmsAddresses) {
                hydratedMmsAddresses[aggregate.latestRowId] = SmsHelper.readMmsAddresses(context, aggregate.latestRowId)
                    .map { it.value }
            }
        }

        val rows = SmsConversationReconciler.applyHydration(
            candidates = candidates,
            hydratedSms = hydratedSms,
            fallbackSmsAddresses = fallbackSmsAddresses,
            hydratedMmsSnippets = hydratedMmsSnippets,
            hydratedMmsAddresses = hydratedMmsAddresses,
        )

        JsonHelper.jsonEncodeToElement(
            SmsConversationFacts(
                items = rows,
                ownNumbers = own,
                snippetCandidates = snippetCandidates,
            ),
        )
    }

    private fun queryProviderConversations(context: Context, ids: List<String>?): List<SmsConversationRowFacts> {
        val items = mutableListOf<SmsConversationRowFacts>()
        val recipientIds = mutableMapOf<String, List<String>>()
        val batches = ids?.chunked(ID_BATCH_SIZE) ?: listOf(emptyList())
        batches.forEach { batch ->
            val where = ContentWhere()
            if (ids != null) where.addIn(BaseColumns._ID, batch)
            context.contentResolver.queryCursor(
                conversationsUri,
                arrayOf(
                    BaseColumns._ID,
                    Telephony.Threads.SNIPPET,
                    Telephony.Threads.DATE,
                    Telephony.Threads.MESSAGE_COUNT,
                    Telephony.Threads.READ,
                    "recipient_ids",
                ),
                if (ids == null) null else where.toSelection(),
                if (ids == null) null else where.args.toTypedArray(),
                "${Telephony.Threads.DATE} DESC",
            )?.use { cursor ->
                val cache = mutableMapOf<String, Int>()
                while (cursor.moveToNext()) {
                    val id = cursor.getStringValue(BaseColumns._ID, cache)
                    items.add(
                        SmsConversationRowFacts(
                            id = id,
                            address = "",
                            snippet = cursor.getStringValue(Telephony.Threads.SNIPPET, cache),
                            date = cursor.getTimeValue(Telephony.Threads.DATE, cache),
                            messageCount = cursor.getIntValue(Telephony.Threads.MESSAGE_COUNT, cache),
                            read = cursor.getIntValue(Telephony.Threads.READ, cache) == 1,
                        ),
                    )
                    val raw = cursor.getStringValue("recipient_ids", cache)
                    if (raw.isNotEmpty()) recipientIds[id] = SmsProviderContract.parseRecipientIds(raw)
                }
            }
        }
        val addressMap = batchGetCanonicalAddresses(context, recipientIds.values.flatten().toSet())
        return items.map { item ->
            val resolved = recipientIds[item.id].orEmpty().mapNotNull(addressMap::get)
            item.copy(address = resolved.firstOrNull().orEmpty(), addresses = resolved)
        }
    }

    private fun queryThreadAggregates(context: Context, ids: List<String>?): Map<String, SmsThreadAggregate> {
        val accumulator = SmsThreadAccumulator()
        val batches = ids?.chunked(ID_BATCH_SIZE) ?: listOf(emptyList())
        batches.forEach { batch ->
            val smsWhere = ContentWhere()
            if (ids != null) smsWhere.addIn(Telephony.Sms.THREAD_ID, batch)
            context.contentResolver.queryCursor(
                smsUri,
                arrayOf(
                    Telephony.Sms._ID,
                    Telephony.Sms.THREAD_ID,
                    Telephony.Sms.DATE,
                    Telephony.Sms.READ,
                ),
                if (ids == null) null else smsWhere.toSelection(),
                if (ids == null) null else smsWhere.args.toTypedArray(),
                null,
            )?.use { cursor ->
                val cache = mutableMapOf<String, Int>()
                while (cursor.moveToNext()) {
                    accumulator.add(
                        id = cursor.getStringValue(Telephony.Sms._ID, cache),
                        threadId = cursor.getStringValue(Telephony.Sms.THREAD_ID, cache),
                        date = cursor.getTimeValue(Telephony.Sms.DATE, cache),
                        read = cursor.getIntValue(Telephony.Sms.READ, cache) == 1,
                        isMms = false,
                    )
                }
            }

            val mmsWhere = ContentWhere()
            mmsWhere.add(SmsProviderContract.MMS_CONTENT_FILTER)
            if (ids != null) mmsWhere.addIn(Telephony.Mms.THREAD_ID, batch)
            context.contentResolver.queryCursor(
                mmsUri,
                arrayOf(
                    Telephony.Mms._ID,
                    Telephony.Mms.THREAD_ID,
                    Telephony.Mms.DATE,
                    Telephony.Mms.READ,
                ),
                mmsWhere.toSelection(),
                mmsWhere.args.toTypedArray(),
                null,
            )?.use { cursor ->
                val cache = mutableMapOf<String, Int>()
                while (cursor.moveToNext()) {
                    accumulator.add(
                        id = cursor.getStringValue(Telephony.Mms._ID, cache),
                        threadId = cursor.getStringValue(Telephony.Mms.THREAD_ID, cache),
                        date = cursor.getTimeSecondsValue(Telephony.Mms.DATE, cache),
                        read = cursor.getIntValue(Telephony.Mms.READ, cache) == 1,
                        isMms = true,
                    )
                }
            }
        }
        return accumulator.build()
    }

    private fun batchReadSmsSnippets(context: Context, smsIds: List<String>): Map<String, SmsHydratedRow> {
        if (smsIds.isEmpty()) return emptyMap()
        val result = mutableMapOf<String, SmsHydratedRow>()
        smsIds.distinct().chunked(ID_BATCH_SIZE).forEach { batch ->
            val where = ContentWhere()
            where.addIn(Telephony.Sms._ID, batch)
            context.contentResolver.queryCursor(
                smsUri,
                arrayOf(
                    Telephony.Sms._ID,
                    Telephony.Sms.ADDRESS,
                    Telephony.Sms.BODY,
                ),
                where.toSelection(),
                where.args.toTypedArray(),
                null,
            )?.use { cursor ->
                val cache = mutableMapOf<String, Int>()
                while (cursor.moveToNext()) {
                    val id = cursor.getStringValue(Telephony.Sms._ID, cache)
                    result[id] = SmsHydratedRow(
                        address = cursor.getStringValue(Telephony.Sms.ADDRESS, cache),
                        body = cursor.getStringValue(Telephony.Sms.BODY, cache),
                    )
                }
            }
        }
        return result
    }

    private fun batchReadFallbackSmsAddresses(context: Context, threadIds: List<String>): Map<String, List<String>> {
        if (threadIds.isEmpty()) return emptyMap()
        val result = linkedMapOf<String, MutableList<String>>()
        threadIds.distinct().chunked(ID_BATCH_SIZE).forEach { batch ->
            val where = ContentWhere()
            where.addIn(Telephony.Sms.THREAD_ID, batch)
            where.add("${Telephony.Sms.ADDRESS} IS NOT NULL AND ${Telephony.Sms.ADDRESS} != ''")
            context.contentResolver.queryCursor(
                smsUri,
                arrayOf(
                    Telephony.Sms.THREAD_ID,
                    Telephony.Sms.ADDRESS,
                ),
                where.toSelection(),
                where.args.toTypedArray(),
                "${Telephony.Sms.DATE} DESC",
            )?.use { cursor ->
                val cache = mutableMapOf<String, Int>()
                while (cursor.moveToNext()) {
                    val threadId = cursor.getStringValue(Telephony.Sms.THREAD_ID, cache)
                    val address = cursor.getStringValue(Telephony.Sms.ADDRESS, cache)
                    if (threadId.isNotEmpty() && address.isNotBlank()) {
                        result.getOrPut(threadId) { mutableListOf() }.add(address)
                    }
                }
            }
        }
        return result.mapValues { (_, addresses) -> addresses.distinct() }
    }

    private val conversationsUri = "content://mms-sms/conversations?simple=true".toUri()
    private val smsUri = Telephony.Sms.CONTENT_URI
    private val mmsUri = Telephony.Mms.CONTENT_URI

    private fun getSnippetsBeforeDate(context: Context, threadId: String, beforeDate: Long): List<SmsSnippetFacts> {
        val smsSnippet = context.contentResolver.queryCursor(
            smsUri,
            arrayOf(Telephony.Sms.BODY, Telephony.Sms.DATE),
            "${Telephony.Sms.THREAD_ID} = ? AND ${Telephony.Sms.DATE} <= ?",
            arrayOf(threadId, beforeDate.toString()),
            "${Telephony.Sms.DATE} DESC LIMIT 1",
        )?.find { cursor, cache ->
            SmsSnippetFacts(
                value = cursor.getStringValue(Telephony.Sms.BODY, cache),
                dateMillis = cursor.getTimeValue(Telephony.Sms.DATE, cache).toEpochMilliseconds(),
            )
        }
        val mmsSnippet = context.contentResolver.queryCursor(
            mmsUri,
            arrayOf(Telephony.Mms._ID, Telephony.Mms.DATE),
            "${Telephony.Mms.THREAD_ID} = ? AND ${Telephony.Mms.DATE} <= ? AND ${SmsProviderContract.MMS_CONTENT_FILTER}",
            arrayOf(threadId, (beforeDate / 1000).toString()),
            "${Telephony.Mms.DATE} DESC LIMIT 1",
        )?.find { cursor, cache ->
            val id = cursor.getStringValue(Telephony.Mms._ID, cache)
            SmsSnippetFacts(
                value = "",
                dateMillis = cursor.getTimeSecondsValue(Telephony.Mms.DATE, cache).toEpochMilliseconds(),
                parts = SmsHelper.readMmsParts(context, id),
            )
        }
        return listOfNotNull(smsSnippet, mmsSnippet)
    }

    private val canonicalAddressesUri = "content://mms-sms/canonical-addresses".toUri()

    private fun batchGetCanonicalAddresses(context: Context, recipientIds: Set<String>): Map<String, String> {
        if (recipientIds.isEmpty()) return emptyMap()

        val predicate = SmsProviderContract.numericIdPredicate(BaseColumns._ID, recipientIds) ?: return emptyMap()
        val result = mutableMapOf<String, String>()

        context.contentResolver.queryCursor(
            canonicalAddressesUri,
            arrayOf(BaseColumns._ID, "address"),
            predicate,
            null,
            null
        )?.use { cursor ->
            val cache = mutableMapOf<String, Int>()
            while (cursor.moveToNext()) {
                val id = cursor.getStringValue(BaseColumns._ID, cache)
                val address = cursor.getStringValue("address", cache)
                if (address.isNotEmpty()) result[id] = address
            }
        }

        return result
    }

}

@Serializable
private data class SmsConversationsRequest(
    val ids: List<String>? = null,
    val beforeDates: Map<String, Long> = emptyMap(),
    val limit: Int? = null,
)
