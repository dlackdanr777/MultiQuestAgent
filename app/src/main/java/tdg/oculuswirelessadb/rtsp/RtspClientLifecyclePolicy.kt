package tdg.oculuswirelessadb.rtsp

internal data class RtspClientLifecycleState(
    val isPlaying: Boolean = false,
    val isClosed: Boolean = false,
    val isConnectNotified: Boolean = false
)

internal enum class RtspClientLifecycleCallback {
    CONNECTED,
    DISCONNECTED
}

internal data class RtspClientLifecycleTransition(
    val state: RtspClientLifecycleState,
    val accepted: Boolean,
    val callback: RtspClientLifecycleCallback? = null
)

internal object RtspClientLifecyclePolicy {
    fun beginPlay(
        state: RtspClientLifecycleState
    ): RtspClientLifecycleTransition {
        if (state.isClosed) {
            return RtspClientLifecycleTransition(
                state = state,
                accepted = false
            )
        }

        return RtspClientLifecycleTransition(
            state = state.copy(isPlaying = true),
            accepted = true
        )
    }

    fun notifyConnected(
        state: RtspClientLifecycleState
    ): RtspClientLifecycleTransition {
        if (
            state.isClosed ||
            !state.isPlaying ||
            state.isConnectNotified
        ) {
            return RtspClientLifecycleTransition(
                state = state,
                accepted = false
            )
        }

        return RtspClientLifecycleTransition(
            state = state.copy(isConnectNotified = true),
            accepted = true,
            callback =
                RtspClientLifecycleCallback.CONNECTED
        )
    }

    fun close(
        state: RtspClientLifecycleState
    ): RtspClientLifecycleTransition {
        if (state.isClosed) {
            return RtspClientLifecycleTransition(
                state = state,
                accepted = false
            )
        }

        return RtspClientLifecycleTransition(
            state = state.copy(
                isPlaying = false,
                isClosed = true,
                isConnectNotified = false
            ),
            accepted = true,
            callback =
                if (state.isConnectNotified) {
                    RtspClientLifecycleCallback.DISCONNECTED
                } else {
                    null
                }
        )
    }
}
