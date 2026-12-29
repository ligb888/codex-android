package com.hebo.codex.domain

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update

// Another writer can finish the same turn between reads. Never infer completion from its ID.
internal suspend fun MutableStateFlow<ConversationState>.refreshReadOnlyHistory(
    loadPage: suspend (String?) -> Pair<List<ConversationTurn>, String?>,
) {
    val previous = value.history.turns
    val anchors = previous.takeLast(3).map { it.id }
    val newest = linkedMapOf<String, ConversationTurn>()
    val cursors = mutableSetOf<String?>()
    var cursor: String? = null
    do {
        check(cursors.add(cursor))
        val (page, next) = loadPage(cursor)
        page.forEach { newest.putIfAbsent(it.id, it) }
        cursor = next
        // Rollback can remove the old tail. Bound catch-up and leave older pages to normal paging.
    } while (cursor != null && anchors.isNotEmpty() && anchors.none { it in newest } && cursors.size < 4)

    // A temporarily unavailable snapshot must not erase the last readable history.
    check(previous.isEmpty() || newest.isNotEmpty())
    update { state ->
        val history = state.history
        val overlap = history.turns.indexOfFirst { it.id in newest }
        val existing = history.turns.associateBy { it.id }
        val recent = newest.values.reversed().map { summary ->
            val old = existing[summary.id]
            when {
                old == null || old.status != summary.status -> summary
                old.detailsState == TurnDetailsState.Unloaded -> summary
                old.error == summary.error && summary.items.all { it in old.items } -> {
                    if (old.endTime == summary.endTime) old
                    else old.copy(endTime = summary.endTime, detailsState = TurnDetailsState.Unloaded)
                }
                else -> summary
            }
        }
        val prefix = if (overlap >= 0 && cursor != null) history.turns.take(overlap) else emptyList()
        val older = if (prefix.isEmpty()) cursor else history.olderTurnsCursor
        val turns = prefix + recent
        if (turns == history.turns && older == history.olderTurnsCursor) state
        else state.copy(
            history = history.copy(
                turns = turns,
                olderTurnsCursor = older,
                isLoadingOlderTurns = history.isLoadingOlderTurns && history.olderTurnsCursor == older,
                olderTurnsError = history.olderTurnsError.takeIf { history.olderTurnsCursor == older },
            ),
        )
    }
}
