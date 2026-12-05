package kerneldroid.shizutest

import android.os.Binder
import android.os.Bundle
import android.os.Process
import kerneldroid.nightzuku.api.NightProvider
import kotlinx.coroutines.runBlocking

class NightTestProvider : NightProvider() {

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        if (method == "probe_hidden_apis") {
            val callingUid = Binder.getCallingUid()
            if (callingUid != 0 && callingUid != 2000 && callingUid != Process.myUid()) {
                throw SecurityException("probe_hidden_apis is restricted to shell/root/self")
            }
            return Bundle().apply {
                putBoolean("ok", true)
                putString("probe", kerneldroid.nightzuku.util.HiddenApiIntrospector.runLiveCompatProbe())
            }
        }
        if (method == "run_diagnostics") {
            val callingUid = Binder.getCallingUid()
            if (callingUid != 0 && callingUid != 2000 && callingUid != Process.myUid()) {
                throw SecurityException("run_diagnostics is restricted to shell/root/self")
            }
            val ctx = context ?: return Bundle().apply {
                putBoolean("ok", false)
                putString("error", "Provider context unavailable")
            }
            val results = runBlocking {
                NightTestSuite.runAll(ctx) { _, _ -> }
            }
            val passed = results.count { it.status == TestStatus.GOOD }
            val failed = results.count { it.status == TestStatus.FAILED }
            val reportFile = NightTestSuite.exportReport(ctx, results)
            return Bundle().apply {
                putBoolean("ok", failed == 0)
                putInt("passed", passed)
                putInt("failed", failed)
                putInt("total", results.size)
                putString("report_path", reportFile.absolutePath)
                putString(
                    "summary",
                    results.joinToString("\n") { r ->
                        "${r.id}: ${r.status} (${r.summary}) [${r.executionTimeMs}ms]"
                    }
                )
            }
        }
        return super.call(method, arg, extras)
    }
}
