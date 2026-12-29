package com.hebo.codex.domain

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

// One snapshot per thread. A navigation entry keeps its lease while on the back stack.
internal class ReadOnlySessions<K> {
    private class Session(initial: ConversationState) {
        val state = MutableStateFlow(initial)
        val owners = mutableSetOf<Any>()
    }

    private val sessions = mutableMapOf<K, Session>()
    private val targets = MutableStateFlow<Set<K>>(emptySet())
    val keys: StateFlow<Set<K>> = targets

    @Synchronized
    operator fun get(key: K): MutableStateFlow<ConversationState>? = sessions[key]?.state

    @Synchronized
    fun attach(key: K, owner: Any, initial: ConversationState? = null): StateFlow<ConversationState>? {
        val session = sessions[key] ?: initial?.let { state ->
            require(state.externalReadOnly)
            Session(state).also {
                sessions[key] = it
                targets.value = sessions.keys.toSet()
            }
        } ?: return null
        session.owners.add(owner)
        return session.state
    }

    @Synchronized
    fun detach(key: K, owner: Any): Boolean {
        val session = sessions[key] ?: return false
        if (!session.owners.remove(owner) || session.owners.isNotEmpty()) return false
        remove(key)
        return true
    }

    @Synchronized
    fun remove(key: K) {
        if (sessions.remove(key) != null) targets.value = sessions.keys.toSet()
    }
}

internal fun ConversationState.asExternalReader(): ConversationState = copy(
    externalReadOnly = true,
    activeTurnId = null,
    isRunning = false,
    activeItemKeys = emptySet(),
    pendingRequests = emptyList(),
    backgroundTerminals = emptyList(),
    errorMessage = null,
    plan = null,
    history = history.copy(
        isLoadingOlderTurns = false,
        turns = history.turns.map { turn ->
            if (turn.detailsState is TurnDetailsState.Loading) turn.copy(detailsState = TurnDetailsState.Unloaded)
            else turn
        },
    ),
)
