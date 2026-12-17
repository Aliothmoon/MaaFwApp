package com.aliothmoon.maafw.external

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import com.aliothmoon.maafw.di.AppCoroutineScope
import com.aliothmoon.maafw.runner.RunLauncher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import org.koin.android.ext.android.get
import org.koin.core.qualifier.named

/** Explicit android.permission.DUMP entry. No UI, permission prompts, scheduling or automatic retry. */
class ExternalRunActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        try {
            // Recreation must not reissue an execution whose acceptance may be unknown.
            if (savedInstanceState != null) return
            val raw = runCatching { intent.getStringExtra(ExternalRunRequest.EXTRA_REQUEST) }.getOrNull() ?: return
            val json = runCatching { ExternalRunRequest.readObject(raw) }.getOrNull() ?: return
            val route = runCatching { ExternalRunRequest.readRoute(json) }.getOrNull() ?: return
            val app = applicationContext
            val scope: CoroutineScope = get(named<AppCoroutineScope>())
            val launcher: RunLauncher = get()
            scope.launch {
                val result = try {
                    val request = runCatching { ExternalRunRequest.parse(json) }.getOrNull()
                    if (request == null) ExternalRunResult(false, false, "invalid_request")
                    else launcher.launchExternal(request)
                } catch (_: Throwable) {
                    ExternalRunResult(false, false, "execution_failed")
                }
                if (result != null) {
                    // The fixed action and package-scoped broadcast reach the bridge's manifest receiver.
                    // Nonce binds integrity to this run; it is not protection from a malicious shell client.
                    app.sendBroadcast(Intent(ExternalRunRequest.RESULT_ACTION)
                        .setPackage(route.resultPackage)
                        .addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES or Intent.FLAG_RECEIVER_FOREGROUND)
                        .putExtra("run_id", route.runId)
                        .putExtra("nonce", route.nonce)
                        .putExtra("success", result.success)
                        .putExtra("drained", result.drained)
                        .putExtra("error", result.error))
                }
            }
        } finally {
            finish() // Theme.NoDisplay requires finishing before onResume.
        }
    }
}
