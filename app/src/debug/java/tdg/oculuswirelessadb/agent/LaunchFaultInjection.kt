package tdg.oculuswirelessadb.agent

import java.util.concurrent.atomic.AtomicReference

object LaunchFaultInjection {
    private val nextPackage =
        AtomicReference("")

    fun armNext(
        packageName: String
    ): Boolean {
        val target =
            packageName.trim()
        if (target.isEmpty()) {
            return false
        }
        nextPackage.set(target)
        return true
    }

    fun consume(
        packageName: String
    ): Boolean {
        val armed =
            nextPackage.get()
        val consumed =
            armed.isNotEmpty() &&
            nextPackage
            .compareAndSet(
                    armed,
                    ""
                ) &&
            armed == packageName
        if (
            armed.isNotEmpty() &&
            armed != packageName
        ) {
            nextPackage.compareAndSet(
                "",
                armed
            )
        }
        return consumed
    }
}
