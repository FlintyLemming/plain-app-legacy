package com.ismartcoding.plain.features.telephony.sms

import kotlin.time.Instant

internal data class SmsThreadMessageFact(
    val id: String,
    val threadId: String,
    val date: Instant,
    val read: Boolean,
    val isMms: Boolean = false,
)

internal data class SmsThreadAggregate(
    val threadId: String,
    val messageCount: Int,
    val latestDate: Instant,
    val latestRowId: String,
    val latestIsMms: Boolean,
    val latestSmsId: String?,
    val allRead: Boolean,
)

internal data class SmsHydratedRow(
    val address: String,
    val body: String,
)

internal data class SmsConversationCandidate(
    val threadId: String,
    val providerRow: SmsConversationRowFacts?,
    val aggregate: SmsThreadAggregate?,
    val date: Instant,
    val messageCount: Int,
    val read: Boolean,
    val needsSnippet: Boolean,
    val needsAddress: Boolean,
)

internal class SmsThreadAccumulator {
    private class MutableAggregate(
        val threadId: String,
        var messageCount: Int,
        var latestDate: Instant,
        var latestRowId: String,
        var latestIsMms: Boolean,
        var latestSmsId: String?,
        var latestSmsDate: Instant?,
        var allRead: Boolean,
    )

    private val byThread = linkedMapOf<String, MutableAggregate>()

    fun add(id: String, threadId: String, date: Instant, read: Boolean, isMms: Boolean) {
        if (threadId.isBlank()) return
        val current = byThread[threadId]
        if (current == null) {
            byThread[threadId] = MutableAggregate(
                threadId = threadId,
                messageCount = 1,
                latestDate = date,
                latestRowId = id,
                latestIsMms = isMms,
                latestSmsId = if (isMms) null else id,
                latestSmsDate = if (isMms) null else date,
                allRead = read,
            )
            return
        }
        current.messageCount += 1
        current.allRead = current.allRead && read
        if (isNewer(date, id, isMms, current.latestDate, current.latestRowId, current.latestIsMms)) {
            current.latestDate = date
            current.latestRowId = id
            current.latestIsMms = isMms
        }
        if (!isMms) {
            val prevSmsId = current.latestSmsId
            val prevSmsDate = current.latestSmsDate
            if (prevSmsId == null || prevSmsDate == null || isNewer(date, id, false, prevSmsDate, prevSmsId, false)) {
                current.latestSmsId = id
                current.latestSmsDate = date
            }
        }
    }

    fun build(): Map<String, SmsThreadAggregate> = byThread.mapValues { (_, acc) ->
        SmsThreadAggregate(
            threadId = acc.threadId,
            messageCount = acc.messageCount,
            latestDate = acc.latestDate,
            latestRowId = acc.latestRowId,
            latestIsMms = acc.latestIsMms,
            latestSmsId = acc.latestSmsId,
            allRead = acc.allRead,
        )
    }

    private fun isNewer(
        candidateDate: Instant,
        candidateId: String,
        candidateIsMms: Boolean,
        currentDate: Instant,
        currentId: String,
        currentIsMms: Boolean,
    ): Boolean {
        if (candidateDate != currentDate) return candidateDate > currentDate
        if (candidateIsMms != currentIsMms) return !candidateIsMms
        val candidateNum = candidateId.toLongOrNull() ?: Long.MIN_VALUE
        val currentNum = currentId.toLongOrNull() ?: Long.MIN_VALUE
        if (candidateNum != currentNum) return candidateNum > currentNum
        return candidateId > currentId
    }
}

internal object SmsConversationReconciler {
    private const val MMS_INSERT_ADDRESS_TOKEN = "insert-address-token"

    fun aggregate(messages: Iterable<SmsThreadMessageFact>): Map<String, SmsThreadAggregate> {
        val accumulator = SmsThreadAccumulator()
        for (message in messages) {
            accumulator.add(
                id = message.id,
                threadId = message.threadId,
                date = message.date,
                read = message.read,
                isMms = message.isMms,
            )
        }
        return accumulator.build()
    }

    fun planCandidates(
        providerRows: List<SmsConversationRowFacts>,
        aggregates: Map<String, SmsThreadAggregate>,
        ids: List<String>? = null,
        limit: Int? = null,
    ): List<SmsConversationCandidate> {
        if (ids != null && ids.isEmpty()) return emptyList()
        if (limit != null && limit <= 0) return emptyList()

        val idFilter = ids?.toSet()
        val providerById = linkedMapOf<String, SmsConversationRowFacts>()
        for (row in providerRows) {
            if (idFilter != null && row.id !in idFilter) continue
            providerById[row.id] = row
        }

        val candidateIds = linkedSetOf<String>()
        for (threadId in aggregates.keys) {
            if (idFilter == null || threadId in idFilter) {
                candidateIds.add(threadId)
            }
        }
        for ((threadId, row) in providerById) {
            if (threadId !in candidateIds && row.messageCount > 0) {
                candidateIds.add(threadId)
            }
        }

        val candidates = candidateIds.mapNotNull { threadId ->
            val providerRow = providerById[threadId]
            val aggregate = aggregates[threadId]
            if (aggregate != null) {
                val date = if (providerRow != null && providerRow.date > aggregate.latestDate) {
                    providerRow.date
                } else {
                    aggregate.latestDate
                }
                val hasAddresses = providerRow?.addresses?.any(String::isNotBlank) == true
                val staleProvider = providerRow == null ||
                    aggregate.latestDate > providerRow.date ||
                    aggregate.messageCount != providerRow.messageCount
                SmsConversationCandidate(
                    threadId = threadId,
                    providerRow = providerRow,
                    aggregate = aggregate,
                    date = date,
                    messageCount = aggregate.messageCount,
                    read = aggregate.allRead,
                    needsSnippet = staleProvider || providerRow.snippet.isBlank(),
                    needsAddress = !hasAddresses,
                )
            } else if (providerRow != null) {
                SmsConversationCandidate(
                    threadId = threadId,
                    providerRow = providerRow,
                    aggregate = null,
                    date = providerRow.date,
                    messageCount = providerRow.messageCount,
                    read = providerRow.read,
                    needsSnippet = false,
                    needsAddress = false,
                )
            } else {
                null
            }
        }

        val sorted = candidates.sortedWith(
            compareByDescending<SmsConversationCandidate> { it.date }
                .thenByDescending { it.threadId.toLongOrNull() ?: Long.MIN_VALUE }
                .thenByDescending { it.threadId },
        )

        return if (limit != null) sorted.take(limit) else sorted
    }

    fun smsIdsForHydration(candidates: List<SmsConversationCandidate>): List<String> {
        val result = linkedSetOf<String>()
        for (candidate in candidates) {
            val aggregate = candidate.aggregate ?: continue
            if (!candidate.needsSnippet && !candidate.needsAddress) continue
            if (!aggregate.latestIsMms) {
                if (aggregate.latestRowId.isNotEmpty()) result.add(aggregate.latestRowId)
            } else if (candidate.needsAddress && !aggregate.latestSmsId.isNullOrEmpty()) {
                result.add(aggregate.latestSmsId)
            }
        }
        return result.toList()
    }

    fun threadIdsNeedingFallbackSmsAddress(
        candidates: List<SmsConversationCandidate>,
        hydratedSms: Map<String, SmsHydratedRow>,
    ): List<String> {
        val result = linkedSetOf<String>()
        for (candidate in candidates) {
            if (!candidate.needsAddress) continue
            val aggregate = candidate.aggregate ?: continue
            val smsId = aggregate.latestSmsId ?: continue
            if (hydratedSms[smsId]?.address.isNullOrBlank()) {
                result.add(candidate.threadId)
            }
        }
        return result.toList()
    }

    fun applyHydration(
        candidates: List<SmsConversationCandidate>,
        hydratedSms: Map<String, SmsHydratedRow>,
        fallbackSmsAddresses: Map<String, List<String>> = emptyMap(),
        hydratedMmsSnippets: Map<String, String> = emptyMap(),
        hydratedMmsAddresses: Map<String, List<String>> = emptyMap(),
    ): List<SmsConversationRowFacts> {
        return candidates.map { candidate ->
            val providerRow = candidate.providerRow
            val aggregate = candidate.aggregate
            if (aggregate == null && providerRow != null) {
                val existingAddresses = providerRow.addresses.filter(String::isNotBlank).distinct()
                return@map providerRow.copy(
                    address = existingAddresses.firstOrNull().orEmpty(),
                    addresses = existingAddresses,
                )
            }

            requireNotNull(aggregate)

            val addresses = if (!candidate.needsAddress && providerRow != null) {
                providerRow.addresses.filter(String::isNotBlank).distinct()
            } else {
                val fromLatestSms = aggregate.latestSmsId
                    ?.let { hydratedSms[it]?.address }
                    ?.takeIf(String::isNotBlank)
                    ?.let(::listOf)
                val fromFallbackSms = fallbackSmsAddresses[candidate.threadId]
                    ?.filter(String::isNotBlank)
                    ?.distinct()
                    ?.takeIf(List<String>::isNotEmpty)
                val fromMms = hydratedMmsAddresses[aggregate.latestRowId]
                    ?.filter { it.isNotBlank() && !it.equals(MMS_INSERT_ADDRESS_TOKEN, ignoreCase = true) }
                    ?.distinct()
                    ?.takeIf(List<String>::isNotEmpty)
                fromLatestSms ?: fromFallbackSms ?: fromMms ?: emptyList()
            }

            val snippet = if (!candidate.needsSnippet && providerRow != null) {
                providerRow.snippet
            } else if (!aggregate.latestIsMms) {
                val hydrated = hydratedSms[aggregate.latestRowId]
                val staleProvider = providerRow == null ||
                    aggregate.latestDate > providerRow.date ||
                    aggregate.messageCount != providerRow.messageCount
                when {
                    hydrated != null && hydrated.body.isNotEmpty() -> hydrated.body
                    hydrated != null && staleProvider -> ""
                    else -> providerRow?.snippet.orEmpty()
                }
            } else {
                hydratedMmsSnippets[aggregate.latestRowId]
                    ?.takeIf(String::isNotEmpty)
                    ?: providerRow?.snippet.orEmpty()
            }

            SmsConversationRowFacts(
                id = candidate.threadId,
                address = addresses.firstOrNull().orEmpty(),
                snippet = snippet,
                date = candidate.date,
                messageCount = candidate.messageCount,
                read = candidate.read,
                addresses = addresses,
            )
        }
    }
}
