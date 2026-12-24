package tdg.oculuswirelessadb.capture

internal object CaptureOutputPolicy {
    fun shouldAttach(hasClient: Boolean, encodedFrames: Long): Boolean =
        hasClient || encodedFrames == 0L

    fun ownsOutput(owner: Any?, source: Any, lifecycle: Long, expectedLifecycle: Long,
                   stream: Int, expectedStream: Int, stopping: Boolean): Boolean =
        !stopping && owner === source && lifecycle == expectedLifecycle && stream == expectedStream
}
