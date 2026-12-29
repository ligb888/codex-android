package com.hebo.codex.domain

import com.hebo.codex.data.remote.RpcException
import com.hebo.codex.ui.screens.chat.buildForkTurns
import com.hebo.codex.util.isActiveWriterConflict
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class ReadOnlyHistoryTest {
    private fun turn(id: String, status: ConversationTurnStatus = ConversationTurnStatus.COMPLETED) =
        ConversationTurn(id, status, detailsState = TurnDetailsState.Unloaded)

    private fun reader(vararg turns: ConversationTurn) = MutableStateFlow(
        ConversationState("server", "host", "thread", "title", "/", ConversationHistory(turns.toList(), "older"),
            externalReadOnly = true),
    )

    @Test fun onlyActiveWriterConflictOpensReader() {
        val message = "Thread already has an active writer"
        assertTrue(RpcException(-32600, message, null).isActiveWriterConflict())
        assertFalse(RpcException(-32600, "other", null).isActiveWriterConflict())
        assertFalse(RpcException(-32601, message, null).isActiveWriterConflict())
        assertFalse(Exception(message).isActiveWriterConflict())
    }

    @Test fun sameTurnFinishesAndBecomesForkable() = runBlocking {
        val state = reader(turn("a", ConversationTurnStatus.INTERRUPTED))
        assertTrue(state.value.isViewOnly)
        assertTrue(buildForkTurns(state.value.history.turns, null, true).isEmpty())
        val answer = turn("a").copy(items = listOf(ConversationItem.AgentMessage("m", "a", "answer")))
        state.refreshReadOnlyHistory { listOf(answer) to null }
        assertEquals(listOf(answer), state.value.history.turns)
        assertEquals("a", buildForkTurns(state.value.history.turns, null, true).single().turnId)
    }

    @Test fun multiplePagesPreserveLoadedHistoryAndDetails() = runBlocking {
        val loaded = turn("2").copy(detailsState = TurnDetailsState.Loaded)
        val state = reader(turn("1"), loaded, turn("3"))
        state.refreshReadOnlyHistory { cursor ->
            if (cursor == null) listOf(turn("7"), turn("6"), turn("5")) to "next"
            else listOf(turn("4"), turn("3"), turn("2")) to "before2"
        }
        assertEquals((1..7).map { it.toString() }, state.value.history.turns.map { it.id })
        assertSame(loaded, state.value.history.turns[1])
        assertEquals("older", state.value.history.olderTurnsCursor)
    }

    @Test fun repeatedCursorNeverCommitsPartialResults() = runBlocking {
        val state = reader(turn("1"))
        val before = state.value
        val result = runCatching { state.refreshReadOnlyHistory { listOf(turn("3")) to "loop" } }
        assertTrue(result.isFailure)
        assertSame(before, state.value)
    }

    @Test fun lateAnswerWithUnchangedStatusIsNotLost() = runBlocking {
        val state = reader(turn("1"))
        val updated = turn("1").copy(items = listOf(ConversationItem.AgentMessage("m", "1", "reply")))
        state.refreshReadOnlyHistory { listOf(updated) to null }
        assertEquals(updated, state.value.history.turns.single())
    }

    @Test fun emptySnapshotDoesNotEraseHistory() = runBlocking {
        val state = reader(turn("1"))
        val before = state.value
        val result = runCatching { state.refreshReadOnlyHistory { emptyList<ConversationTurn>() to null } }
        assertTrue(result.isFailure)
        assertSame(before, state.value)
    }

    @Test fun preservesOlderPageLoadedDuringRefresh() = runBlocking {
        val state = reader(turn("2"), turn("3"))
        state.refreshReadOnlyHistory {
            state.value = state.value.copy(
                history = ConversationHistory(listOf(turn("1"), turn("2"), turn("3")), "before1"),
            )
            listOf(turn("4"), turn("3"), turn("2")) to "before2"
        }
        assertEquals(listOf("1", "2", "3", "4"), state.value.history.turns.map { it.id })
        assertEquals("before1", state.value.history.olderTurnsCursor)
    }

    @Test fun failedRefreshCanRetryWithoutDuplicates() = runBlocking {
        val state = reader(turn("1"))
        val result = runCatching { state.refreshReadOnlyHistory { throw java.io.IOException() } }
        assertTrue(result.isFailure)
        repeat(2) {
            state.refreshReadOnlyHistory { listOf(turn("2"), turn("1")) to null }
        }
        assertEquals(listOf("1", "2"), state.value.history.turns.map { it.id })
    }

    @Test fun incompleteTurnsCannotForkInReader() {
        val turns = ConversationTurnStatus.entries.map { turn(it.name, it) }
        assertEquals(listOf("COMPLETED"), buildForkTurns(turns, null, true).map { it.turnId })
        assertEquals(turns.size, buildForkTurns(turns, null).size)
    }

    @Test fun repeatedNavigationSharesOneReaderUntilLastOwnerLeaves() {
        val sessions = ReadOnlySessions<String>()
        val first = Any()
        val second = Any()
        val flow = sessions.attach("A", first, reader(turn("1")).value)
        assertSame(flow, sessions.attach("A", first))
        sessions.attach("B", Any(), reader(turn("2")).value)
        assertSame(flow, sessions.attach("A", second))
        assertFalse(sessions.detach("A", second))
        assertSame(flow, sessions["A"])
        assertTrue("A" in sessions.keys.value)
        assertTrue(sessions.detach("A", first))
        assertEquals(setOf("B"), sessions.keys.value)
    }

    @Test fun oldOwnerCannotRemoveNewReaderAfterWriteAccessReturns() {
        val sessions = ReadOnlySessions<String>()
        val old = Any()
        val state = reader(turn("1")).value
        sessions.attach("A", old, state)
        sessions.remove("A")
        val fresh = sessions.attach("A", Any(), state)
        assertFalse(sessions.detach("A", old))
        assertSame(fresh, sessions["A"])
    }

    @Test fun reconnectConflictClearsLiveControlsAndRetainsHistory() {
        val active = reader(turn("1")).value.copy(
            externalReadOnly = false, isRunning = true, activeTurnId = "1",
            activeItemKeys = setOf(ConversationItemKey("1", "m")),
        )
        val converted = active.asExternalReader()
        assertTrue(converted.isViewOnly)
        assertFalse(converted.isRunning)
        assertNull(converted.activeTurnId)
        assertTrue(converted.activeItemKeys.isEmpty())
        assertEquals(active.history.turns, converted.history.turns)
    }

    @Test fun manualStopInvalidatesDetailsWithoutClearingVisibleItems() = runBlocking {
        val old = turn("1", ConversationTurnStatus.INTERRUPTED).copy(
            detailsState = TurnDetailsState.Loaded, endTime = TurnEndTime.UNSET,
            items = listOf(ConversationItem.AgentMessage("m", "1", "progress")),
        )
        val state = reader(old)
        state.refreshReadOnlyHistory {
            listOf(old.copy(detailsState = TurnDetailsState.Unloaded, endTime = TurnEndTime.RECORDED)) to null
        }
        assertEquals(old.items, state.value.history.items)
        assertEquals(TurnDetailsState.Unloaded, state.value.history.turns.single().detailsState)
        state.loadCurrentTurnDetails("1") { old.items + ConversationItem.AgentMessage("new", "1", "new") }
        assertEquals(2, state.value.history.items.size)
        state.invalidateUnfinishedDetails("1")
        assertEquals(TurnDetailsState.Loaded, state.value.history.turns.single().detailsState)
    }

    @Test fun reopensLatestUnfinishedDetailsOnly() {
        val old = turn("1", ConversationTurnStatus.INTERRUPTED).copy(detailsState = TurnDetailsState.Loaded)
        val state = reader(old, old.copy(id = "2"))
        state.invalidateUnfinishedDetails("1")
        state.invalidateUnfinishedDetails("2")
        assertEquals(TurnDetailsState.Loaded, state.value.history.turns.first().detailsState)
        assertEquals(TurnDetailsState.Unloaded, state.value.history.turns.last().detailsState)
    }

    @Test fun refreshDuringDetailReadRetriesOnceAndDropsStaleResult() = runBlocking {
        val state = reader(turn("1", ConversationTurnStatus.INTERRUPTED))
        var reads = 0
        state.loadCurrentTurnDetails("1") {
            if (++reads == 1) state.refreshReadOnlyHistory { listOf(turn("1")) to null }
            listOf(ConversationItem.AgentMessage("m", "1", "reply $reads"))
        }
        assertEquals(2, reads)
        assertEquals("reply 2", (state.value.history.items.single() as ConversationItem.AgentMessage).text)
    }

    @Test fun rollbackStopsAtSurvivingTurnAndRemovesRolledBackTail() = runBlocking {
        val state = reader(turn("1"), turn("2"), turn("3"))
        state.refreshReadOnlyHistory { cursor ->
            assertNull(cursor)
            listOf(turn("4"), turn("2")) to "before2"
        }
        assertEquals(listOf("1", "2", "4"), state.value.history.turns.map { it.id })
    }

    @Test fun lostTailHasBoundedCatchUpWithPageCursor() = runBlocking {
        val state = reader(turn("gone"))
        var count = 0
        state.refreshReadOnlyHistory {
            check(++count <= 4)
            listOf(turn("new$count")) to "page$count"
        }
        assertEquals("page4", state.value.history.olderTurnsCursor)
        assertEquals("new1", state.value.history.turns.last().id)
    }

    @Test fun slowDetailReadHasOnlyOneAutomaticRetry() = runBlocking {
        val state = reader(turn("1", ConversationTurnStatus.INTERRUPTED))
        var reads = 0
        state.loadCurrentTurnDetails("1") {
            check(++reads <= 2)
            val next = turn("1", ConversationTurnStatus.INTERRUPTED).copy(
                items = listOf(ConversationItem.AgentMessage("m", "1", "new $reads")),
            )
            state.refreshReadOnlyHistory { listOf(next) to null }
            emptyList()
        }
        assertEquals(2, reads)
        assertEquals(TurnDetailsState.Unloaded, state.value.history.turns.single().detailsState)
    }
}
