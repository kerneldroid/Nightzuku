package moe.shizuku.manager.management

import android.content.pm.PackageInfo
import android.os.Bundle
import android.widget.Toast
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.livedata.observeAsState
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import java.util.Objects
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import moe.shizuku.manager.app.AppActivity
import moe.shizuku.manager.authorization.AuthorizationManager
import moe.shizuku.manager.ui.compose.ShizukuExpressiveTheme
import moe.shizuku.manager.utils.EnvironmentUtils
import moe.shizuku.manager.utils.SmartLogManager
import rikka.lifecycle.Status
import rikka.shizuku.Shizuku

private const val PERMISSION_POLL_MS = 2500L

class ApplicationManagementActivity : AppActivity() {

    private val viewModel by appsViewModel()
    private val permissionTick = mutableIntStateOf(0)

    private val binderDeadListener = Shizuku.OnBinderDeadListener {
        if (!isFinishing) {
            finish()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        if (!Shizuku.pingBinder()) {
            finish()
            return
        }

        viewModel.packages.observe(this) {
            if (it.status == Status.ERROR) {
                val tr = it.error
                SmartLogManager.recordManagerError("APP_MANAGEMENT_PACKAGES", "Failed to load application list from server", tr)
                finish()
                Toast.makeText(this, Objects.toString(tr, "unknown"), Toast.LENGTH_SHORT).show()
                tr.printStackTrace()
            }
        }
        val isPhone = !EnvironmentUtils.isWatch(this) && !EnvironmentUtils.isTV(this)
        if (viewModel.packages.value == null) {
            viewModel.load(buildRows = isPhone)
        }
        if (isPhone) {
            lifecycleScope.launch {
                repeatOnLifecycle(Lifecycle.State.RESUMED) {
                    while (true) {
                        viewModel.refreshGranted()
                        delay(PERMISSION_POLL_MS)
                    }
                }
            }
        }

        Shizuku.addBinderDeadListener(binderDeadListener)

        setContent {
            val packagesResource by viewModel.packages.observeAsState()
            val packages = packagesResource?.data.orEmpty()
            val tick = permissionTick.intValue
            var showAdbLimitedDialog by remember { mutableStateOf(false) }

            val isWatch = EnvironmentUtils.isWatch(this@ApplicationManagementActivity)
            val isTv = EnvironmentUtils.isTV(this@ApplicationManagementActivity)

            LaunchedEffect(Unit) {
                viewModel.adbLimited.collect { showAdbLimitedDialog = true }
            }

            if (isWatch || isTv) {
                LaunchedEffect(Unit) {
                    this@ApplicationManagementActivity.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                        while (true) {
                            delay(PERMISSION_POLL_MS)
                            permissionTick.intValue++
                        }
                    }
                }
            }
            if (isWatch) {
                moe.shizuku.manager.ui.compose.WearShizukuTheme {
                    val pm = LocalContext.current.packageManager
                    val apps = remember(packages, tick) {
                        packages.mapNotNull { pkg ->
                            val appInfo = pkg.applicationInfo ?: return@mapNotNull null
                            WearAppItem(
                                label = appInfo.loadLabel(pm).toString(),
                                packageName = pkg.packageName,
                                uid = appInfo.uid,
                                granted = AuthorizationManager.granted(pkg.packageName, appInfo.uid)
                            )
                        }
                    }
                    Box(modifier = Modifier.fillMaxSize()) {
                        WearApplicationManagementScreen(
                            apps = apps,
                            onToggle = { app ->
                                try {
                                    if (app.granted) {
                                        AuthorizationManager.revoke(app.packageName, app.uid)
                                    } else {
                                        AuthorizationManager.grant(app.packageName, app.uid)
                                    }
                                    permissionTick.intValue++
                                    viewModel.load(onlyCount = true)
                                } catch (_: SecurityException) {
                                    showAdbLimitedDialog = true
                                }
                            }
                        )

                        if (showAdbLimitedDialog) {
                            moe.shizuku.manager.home.HomeAdbLimitedDialog(
                                onDismiss = { showAdbLimitedDialog = false }
                            )
                        }
                    }
                }
            } else if (isTv) {
                moe.shizuku.manager.ui.compose.TvShizukuTheme {
                    Box(modifier = Modifier.fillMaxSize()) {
                        TvApplicationManagementScreen(
                            packages = packages,
                            tick = tick,
                            onNavigateUp = { finish() },
                            onToggle = { pkg ->
                                val applicationInfo = pkg.applicationInfo ?: return@TvApplicationManagementScreen
                                try {
                                    if (AuthorizationManager.granted(pkg.packageName, applicationInfo.uid)) {
                                        AuthorizationManager.revoke(pkg.packageName, applicationInfo.uid)
                                    } else {
                                        AuthorizationManager.grant(pkg.packageName, applicationInfo.uid)
                                    }
                                    permissionTick.intValue++
                                    viewModel.load(onlyCount = true)
                                } catch (_: SecurityException) {
                                    showAdbLimitedDialog = true
                                }
                            },
                            onSelectAll = { selectAll(packages, it) }
                        )

                        if (showAdbLimitedDialog) {
                            moe.shizuku.manager.home.HomeAdbLimitedDialog(
                                onDismiss = { showAdbLimitedDialog = false }
                            )
                        }
                    }
                }
            } else {
                val rows by viewModel.rows.collectAsStateWithLifecycle()
                val onToggle = remember(viewModel) {
                    { row: AppRow -> viewModel.toggle(row.uid, row.packageName) }
                }

                ShizukuExpressiveTheme {
                    Box(modifier = Modifier.fillMaxSize()) {
                        PhoneApplicationManagementContent(
                            rows = rows,
                            onNavigateUp = { finish() },
                            onToggle = onToggle,
                            onSetAll = { granted -> viewModel.setAll(granted) },
                            onRefreshGranted = { lifecycleScope.launch { viewModel.refreshGranted() } },
                            onAdbLimited = { showAdbLimitedDialog = true }
                        )

                        if (showAdbLimitedDialog) {
                            moe.shizuku.manager.home.HomeAdbLimitedDialog(
                                onDismiss = { showAdbLimitedDialog = false }
                            )
                        }
                    }
                }
            }
        }
    }

    private fun selectAll(packages: List<PackageInfo>, granted: Boolean) {
        val failures = ArrayList<String>(4)
        packages.forEach { packageInfo ->
            val applicationInfo = packageInfo.applicationInfo ?: return@forEach
            val uid = applicationInfo.uid
            val packageName = packageInfo.packageName
            try {
                if (granted) {
                    AuthorizationManager.grant(packageName, uid)
                } else {
                    AuthorizationManager.revoke(packageName, uid)
                }
            } catch (t: SecurityException) {
                failures += "${packageName}: ${t.message ?: "SecurityException"}"
            } catch (t: Throwable) {
                failures += "${packageName}: ${t.message ?: t.javaClass.simpleName}"
            }
        }
        if (failures.isNotEmpty()) {
            Toast.makeText(
                this,
                "Failed for ${failures.size} app(s): ${failures.first()}",
                Toast.LENGTH_LONG
            ).show()
        }
        permissionTick.intValue++
        viewModel.load(onlyCount = true)
    }

    override fun onDestroy() {
        super.onDestroy()

        Shizuku.removeBinderDeadListener(binderDeadListener)
    }

    override fun onResume() {
        super.onResume()
        permissionTick.intValue++
    }
}
