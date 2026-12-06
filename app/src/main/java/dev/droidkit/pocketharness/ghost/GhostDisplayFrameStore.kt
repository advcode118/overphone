package dev.droidkit.pocketharness.ghost

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

class GhostDisplayFrameStore {
    data class FrameMetadata(
        val timestampMs: Long,
        val frameCount: Long,
        val sizeBytes: Int
    )

    private class DisplayState {
        val frame = MutableStateFlow<ByteArray?>(null)
        val metadata = MutableStateFlow<FrameMetadata?>(null)
        var frameCount: Long = 0L
    }

    private val lock = Any()
    private val states = mutableMapOf<Int, DisplayState>()

    private fun stateFor(displayId: Int): DisplayState = synchronized(lock) {
        states.getOrPut(displayId) { DisplayState() }
    }

    fun frameFlow(displayId: Int): StateFlow<ByteArray?> = stateFor(displayId).frame.asStateFlow()

    fun metadataFlow(displayId: Int): StateFlow<FrameMetadata?> = stateFor(displayId).metadata.asStateFlow()

    fun latestFrame(displayId: Int): ByteArray? = stateFor(displayId).frame.value

    fun metadata(displayId: Int): FrameMetadata? = stateFor(displayId).metadata.value

    fun putFrame(
        displayId: Int,
        pngBytes: ByteArray,
        timestampMs: Long = System.currentTimeMillis()
    ) {
        val state = stateFor(displayId)
        synchronized(state) {
            state.frameCount += 1L
            state.frame.value = pngBytes
            state.metadata.value = FrameMetadata(
                timestampMs = timestampMs,
                frameCount = state.frameCount,
                sizeBytes = pngBytes.size
            )
        }
    }

    fun clear(displayId: Int) {
        val state = stateFor(displayId)
        synchronized(state) {
            state.frameCount = 0L
            state.frame.value = null
            state.metadata.value = null
        }
    }

    fun clearAll() {
        val displayIds = synchronized(lock) { states.keys.toList() }
        displayIds.forEach(::clear)
    }

    companion object {
        val shared: GhostDisplayFrameStore = GhostDisplayFrameStore()
    }
}
