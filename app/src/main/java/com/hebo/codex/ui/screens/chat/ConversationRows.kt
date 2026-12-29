package com.hebo.codex.ui.screens.chat

import com.hebo.codex.domain.TurnEndTime
import com.hebo.codex.domain.AgentMessagePhase
import com.hebo.codex.domain.ConversationItem
import com.hebo.codex.domain.ConversationState
import com.hebo.codex.domain.ConversationTurn
import com.hebo.codex.domain.ConversationTurnStatus
import com.hebo.codex.domain.key
import com.hebo.codex.domain.isAsyncQuestion
import com.hebo.codex.domain.TurnDetailsState

internal enum class TurnActivityIndicator { WORKING, ANSWERING }

// Presentation only. An external writer can leave an unfinished record after a crash.
internal fun ConversationState.activityIndicator(
    turnId: String,
    connected: Boolean,
    syncFailed: Boolean,
): TurnActivityIndicator? {
    if (!connected || pendingRequests.isNotEmpty()) return null
    val turn = history.turns.lastOrNull() ?: return null
    if (turn.id != turnId || turn.error != null) return null
    if (externalReadOnly) {
        if (syncFailed) return null
        val unfinished = turn.status == ConversationTurnStatus.IN_PROGRESS ||
            (turn.status == ConversationTurnStatus.INTERRUPTED && turn.endTime == TurnEndTime.UNSET)
        return if (unfinished) TurnActivityIndicator.WORKING else null
    }
    if (!isRunning || activeTurnId != turnId || turn.status != ConversationTurnStatus.IN_PROGRESS) return null
    val answering = turn.items.any {
        it is ConversationItem.AgentMessage && it.key in activeItemKeys && it.startsFinalAnswer()
    }
    return if (answering) TurnActivityIndicator.ANSWERING else TurnActivityIndicator.WORKING
}

internal sealed interface ConversationRow {
    val key: String
    val turnId: String

    data class Item(val item: ConversationItem) : ConversationRow {
        override val key: String = item.rowKey("item")
        override val turnId: String = item.turnId
    }

    data class TurnActivity(override val turnId: String) : ConversationRow {
        override val key: String = "turn-activity:${turnId.length}:$turnId"
    }
}

internal fun buildConversationRows(
    turns: List<ConversationTurn>,
): List<ConversationRow> = turns.flatMap { turn ->
    buildList {
        var activityAdded = false
        turn.items.forEach { item ->
            if (item !is ConversationItem.UserMessage && !activityAdded) {
                add(ConversationRow.TurnActivity(turn.id))
                activityAdded = true
            }
            if (!item.isProcessActivity()) add(ConversationRow.Item(item))
        }
        if (!activityAdded) add(ConversationRow.TurnActivity(turn.id))
    }
}

internal fun finalAnswerRowIndex(rows: List<ConversationRow>, turnId: String): Int? =
    rows.indexOfLast { row ->
        val message = (row as? ConversationRow.Item)?.item as? ConversationItem.AgentMessage
        message != null && message.turnId == turnId && message.text.isNotBlank() && message.startsFinalAnswer()
    }.takeIf { it >= 0 }

internal data class ActivityDetailsContent(
    val items: List<ConversationItem>,
    val isSealed: Boolean,
)

internal fun activityDetailsContent(
    turn: ConversationTurn,
    activeTurnId: String?,
): ActivityDetailsContent {
    val lastActivityIndex = turn.items.indexOfLast {
        it.isProcessActivity() || it is ConversationItem.UserShellCommand
    }
    val lastAnswerIndex = turn.items.indexOfLast {
        it is ConversationItem.AgentMessage && it.startsFinalAnswer()
    }
    return ActivityDetailsContent(
        items = if (turn.detailsState == TurnDetailsState.Loaded) {
            turn.items.filter { it.isProcessActivity() || it is ConversationItem.UserShellCommand }
        } else {
            emptyList()
        },
        isSealed = turn.id != activeTurnId || lastAnswerIndex > lastActivityIndex,
    )
}

private fun ConversationItem.isProcessActivity(): Boolean =
    when (this) {
        is ConversationItem.UserMessage,
        is ConversationItem.UserShellCommand,
        -> false

        is ConversationItem.AgentMessage -> phase == AgentMessagePhase.COMMENTARY && !isAsyncQuestion
        is ConversationItem.Reasoning,
        is ConversationItem.Plan,
        is ConversationItem.CommandExecution,
        is ConversationItem.FileChange,
        is ConversationItem.Activity,
        is ConversationItem.AgentCollaboration,
        is ConversationItem.SubAgentActivity,
        -> true
    }

private fun ConversationItem.AgentMessage.startsFinalAnswer(): Boolean =
    !isAsyncQuestion && (phase == AgentMessagePhase.FINAL_ANSWER || (phase == null && text.isNotBlank()))

private fun ConversationItem.rowKey(prefix: String): String =
    "$prefix:${turnId.length}:$turnId:${id.length}:$id"
