package tdg.oculuswirelessadb.agent

import android.content.Context
import android.os.Build
import android.os.SystemClock
import org.json.JSONObject

// No package enumeration, new permission or screen control.
internal object PerfPackage {
    private var key = ""
    private var expires = 0L
    private var cached: JSONObject? = null

    @Suppress("DEPRECATION")
    @Synchronized fun info(context: Context, pkg: String): JSONObject? {
        if (pkg.isBlank() || pkg.length > 180) return null
        val now = SystemClock.elapsedRealtime()
        if (pkg == key && now < expires) return cached
        key = pkg
        expires = now + 30_000
        cached = try {
            val p = context.packageManager.getPackageInfo(pkg, 0)
            val code = if (Build.VERSION.SDK_INT >= 28) p.longVersionCode else p.versionCode.toLong()
            JSONObject().put("pkg", pkg).put("version", p.versionName ?: "")
                .put("code", code).put("updated", p.lastUpdateTime)
        } catch (_: Exception) { null }
        return cached
    }
}
