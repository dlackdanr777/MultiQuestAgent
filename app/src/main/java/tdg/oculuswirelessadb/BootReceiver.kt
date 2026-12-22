package tdg.oculuswirelessadb

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.os.UserManager
import android.provider.Settings
import android.util.Log
import tdg.oculuswirelessadb.agent.AgentNameStore
import tdg.oculuswirelessadb.agent.AgentService
import tdg.oculuswirelessadb.agent.AutoCapturePauseStore
import tdg.oculuswirelessadb.capture.CaptureService
import tdg.oculuswirelessadb.capture.CaptureStateStore
import kotlin.math.abs

class BootReceiver : BroadcastReceiver() {

    companion object {
        private const val TAG = "OW-BootReceiver"

        private const val PREFS = "mq_boot_receiver"
        private const val DEVICE_PROTECTED_PREFS =
            "mq_boot_receiver_device_protected"
        private const val KEY_LAST_BOOT_EPOCH = "last_boot_epoch"
        private const val KEY_LAST_BOOT_COUNT = "last_boot_count"
        private const val KEY_PENDING_PACKAGE_REPLACED =
            "pending_package_replaced"
        private const val BOOT_EPOCH_TOLERANCE_MS = 60_000L

        private const val BOOT_AUTO_CAPTURE_DELAY_MS = 7_000L
        private const val AFTER_PACKAGE_REPLACED_DELAY_MS = 2 * 60 * 1000L
    }

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return

        Log.i(TAG, "System event received: $action")

        when (action) {
            Intent.ACTION_MY_PACKAGE_REPLACED ->
                handlePackageReplaced(context)

            Intent.ACTION_LOCKED_BOOT_COMPLETED ->
                handleLockedBootCompleted()

            Intent.ACTION_BOOT_COMPLETED ->
                handleBootCompleted(context)

            Intent.ACTION_USER_UNLOCKED ->
                handleUserUnlocked(context)

            else -> Log.d(TAG, "Ignored action: $action")
        }

    }

    private fun handleLockedBootCompleted() {
        Log.i(
            TAG,
            "Locked boot completed. Defer credential and network startup until BOOT_COMPLETED."
        )
    }

    private fun handlePackageReplaced(context: Context) {
        Log.w(TAG, "App package replaced. Repair identity and pause capture temporarily.")

        val userManager =
            context.getSystemService(Context.USER_SERVICE) as UserManager
        if (
            android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.N &&
            !userManager.isUserUnlocked
        ) {
            deferPackageReplacement(context)
            Log.i(
                TAG,
                "Package replacement received before unlock. Deferred in device-protected storage."
            )
            return
        }

        try {
            val identity = AgentNameStore.repair(context)
            Log.i(
                TAG,
                "Agent name repaired after update. " +
                    "custom=${identity.isCustom} source=${identity.source} " +
                    "name='${identity.name}'"
            )
        } catch (e: Exception) {
            Log.e(TAG, "AgentNameStore repair failed after update", e)
        }

        try {
            CaptureService.stop(context)
        } catch (e: Exception) {
            Log.e(TAG, "CaptureService stop failed after package replaced", e)
        }

        CaptureStateStore.clearToIdle()

        AutoCapturePauseStore.pause(
            context = context,
            durationMs = AFTER_PACKAGE_REPLACED_DELAY_MS,
            reason = "MY_PACKAGE_REPLACED"
        )

        try {
            AgentService.start(context)
            Log.i(TAG, "AgentService started after package replaced")
        } catch (e: Exception) {
            Log.e(TAG, "AgentService start failed after package replaced", e)
        }
    }

    private fun handleUserUnlocked(context: Context) {
        if (consumeDeferredPackageReplacement(context)) {
            Log.i(TAG, "Processing deferred package replacement after unlock")
            handlePackageReplaced(context)
        }
    }

    private fun deferPackageReplacement(context: Context) {
        if (
            android.os.Build.VERSION.SDK_INT <
            android.os.Build.VERSION_CODES.N
        ) {
            return
        }

        context.createDeviceProtectedStorageContext()
            .getSharedPreferences(
                DEVICE_PROTECTED_PREFS,
                Context.MODE_PRIVATE
            )
            .edit()
            .putBoolean(KEY_PENDING_PACKAGE_REPLACED, true)
            .commit()
    }

    private fun consumeDeferredPackageReplacement(
        context: Context
    ): Boolean {
        if (
            android.os.Build.VERSION.SDK_INT <
            android.os.Build.VERSION_CODES.N
        ) {
            return false
        }

        val prefs =
            context.createDeviceProtectedStorageContext()
                .getSharedPreferences(
                    DEVICE_PROTECTED_PREFS,
                    Context.MODE_PRIVATE
                )
        if (!prefs.getBoolean(KEY_PENDING_PACKAGE_REPLACED, false)) {
            return false
        }

        prefs.edit()
            .remove(KEY_PENDING_PACKAGE_REPLACED)
            .commit()
        return true
    }

    private fun handleBootCompleted(context: Context) {
        if (consumeDeferredPackageReplacement(context)) {
            handlePackageReplaced(context)
        }

        try {
            AgentNameStore.repair(context)
        } catch (e: Exception) {
            Log.w(TAG, "Agent name repair failed on boot", e)
        }

        val bootEpoch =
            System.currentTimeMillis() - SystemClock.elapsedRealtime()
        val bootCount = try {
            Settings.Global.getInt(
                context.contentResolver,
                "boot_count",
                -1
            )
        } catch (_: Exception) {
            -1
        }

        val prefs = context.getSharedPreferences(
            PREFS,
            Context.MODE_PRIVATE
        )

        val lastBootEpoch = prefs.getLong(
            KEY_LAST_BOOT_EPOCH,
            -1L
        )
        val lastBootCount = prefs.getInt(
            KEY_LAST_BOOT_COUNT,
            -1
        )

        if (!BootEventPolicy.shouldHandle(
                lastBootEpoch,
                bootEpoch,
                BOOT_EPOCH_TOLERANCE_MS,
                lastBootCount,
                bootCount
            )
        ) {
            Log.i(TAG, "Already handled this boot epoch. Skip duplicate boot event.")
            return
        }

        prefs.edit()
            .putLong(KEY_LAST_BOOT_EPOCH, bootEpoch)
            .putInt(KEY_LAST_BOOT_COUNT, bootCount)
            .apply()

        AutoCapturePauseStore.pause(
            context = context,
            durationMs = BOOT_AUTO_CAPTURE_DELAY_MS,
            reason = "BOOT_GRACE_7_SECONDS"
        )

        try {
            AgentService.start(context)
            Log.i(TAG, "AgentService started on boot after pause was set")
        } catch (e: Exception) {
            Log.e(TAG, "AgentService start failed on boot", e)
        }
    }

}

internal object BootEventPolicy {
    fun shouldHandle(
        lastBootEpoch: Long,
        bootEpoch: Long,
        toleranceMs: Long,
        lastBootCount: Int = -1,
        bootCount: Int = -1
    ): Boolean {
        if (lastBootCount > 0 && bootCount > 0) {
            return lastBootCount != bootCount
        }
        return lastBootEpoch <= 0L ||
            abs(lastBootEpoch - bootEpoch) >= toleranceMs
    }
}
