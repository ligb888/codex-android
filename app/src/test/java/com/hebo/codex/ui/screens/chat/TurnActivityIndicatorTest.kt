package com.hebo.codex.ui.screens.chat

import com.hebo.codex.data.remote.ProtocolMapper
import com.hebo.codex.domain.TurnEndTime
import com.hebo.codex.domain.AgentMessagePhase
import com.hebo.codex.domain.ConversationHistory
import com.hebo.codex.domain.ConversationItem
import com.hebo.codex.domain.ConversationState
import com.hebo.codex.domain.ConversationTurn
import com.hebo.codex.domain.ConversationTurnStatus
import com.hebo.codex.domain.TurnDetailsState
import com.hebo.codex.domain.key
import com.hebo.codex.domain.refreshReadOnlyHistory
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TurnActivityIndicatorTest {
    private val running = ConversationTurn("current", ConversationTurnStatus.IN_PROGRESS)
    private val local = ConversationState(
        "server", "host", "thread", "title", "/",
        history = ConversationHistory(listOf(running)),
        activeTurnId = running.id,
        isRunning = true,
    )

    private fun remote(vararg turns: ConversationTurn) = local.copy(
        externalReadOnly = true,
        activeTurnId = null,
        isRunning = false,
        history = ConversationHistory(turns.toList()),
    )

    private fun interrupted(end: String = ""): ConversationTurn {
        val json = """{"data":[{"id":"current","status":"interrupted","itemsView":"summary","items":[]$end}]}"""
        return ProtocolMapper.threadTurnPage(Json.parseToJsonElement(json).jsonObject).data.single()
    }

    private fun ConversationState.indicator() = activityIndicator("current", connected = true, syncFailed = false)

    @Test fun localNeedsAnActiveConnectedTurn() {
        assertEquals(TurnActivityIndicator.WORKING, local.indicator())
        assertNull(local.copy(isRunning = false).indicator())
        assertNull(local.copy(activeTurnId = "different").indicator())
        assertNull(local.activityIndicator("current", false, false))
    }

    @Test fun onlyActiveAnswerShowsAnswering() {
        val answer = ConversationItem.AgentMessage("m", "current", "hello", AgentMessagePhase.FINAL_ANSWER)
        fun state(item: ConversationItem) = local.copy(
            history = ConversationHistory(listOf(running.copy(items = listOf(item)))),
            activeItemKeys = setOf(item.key),
        )
        assertEquals(TurnActivityIndicator.ANSWERING, state(answer).indicator())
        assertEquals(TurnActivityIndicator.WORKING, state(answer.copy(phase = AgentMessagePhase.COMMENTARY)).indicator())
        assertEquals(TurnActivityIndicator.WORKING, state(answer).copy(activeItemKeys = emptySet()).indicator())
    }

    @Test fun remoteRequiresExplicitNullOrInProgress() {
        assertEquals(TurnActivityIndicator.WORKING, remote(running).indicator())
        assertEquals(TurnActivityIndicator.WORKING, remote(interrupted(""","completedAt":null""")).indicator())
        assertEquals(TurnEndTime.UNKNOWN, interrupted().endTime)
        assertEquals(TurnEndTime.UNSET, interrupted(""","completedAt":null""").endTime)
        assertEquals(TurnEndTime.RECORDED, interrupted(""","completedAt":123""").endTime)
        assertNull(remote(interrupted()).indicator())
        assertNull(remote(interrupted(""","completedAt":123""")).indicator())
    }

    @Test fun historyAndOfflineReadersStayStatic() {
        val reader = remote(running.copy(id = "old"), running)
        assertNull(reader.activityIndicator("old", true, false))
        assertNull(reader.activityIndicator("current", true, true))
        assertNull(reader.activityIndicator("current", false, false))
        for (status in listOf(ConversationTurnStatus.COMPLETED, ConversationTurnStatus.FAILED)) {
            assertNull(remote(running.copy(status = status, endTime = TurnEndTime.UNSET)).indicator())
        }
    }

    @Test fun stopWithSameStatusRetainsExpandedDetailsAndStopsSpinner() = runBlocking {
        val item = ConversationItem.AgentMessage("m", "current", "hello")
        val turn = interrupted(""","completedAt":null""").copy(
            items = listOf(item), detailsState = TurnDetailsState.Loaded,
        )
        val reader = MutableStateFlow(remote(turn))
        assertEquals(TurnActivityIndicator.WORKING, reader.value.indicator())
        reader.refreshReadOnlyHistory { listOf(interrupted(""","completedAt":123""")) to null }
        assertNull(reader.value.indicator())
        assertEquals(listOf(item), reader.value.history.turns.single().items)
    }
}
