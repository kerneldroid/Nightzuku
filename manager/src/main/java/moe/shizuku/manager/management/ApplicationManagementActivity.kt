package moe.shizuku.manager.management

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Bundle
import android.widget.Toast
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import moe.shizuku.manager.R
import moe.shizuku.manager.app.AppActivity
import moe.shizuku.manager.home.HomeAdbLimitedDialog
import moe.shizuku.manager.ui.compose.ShizukuExpressiveTheme
import moe.shizuku.manager.ui.compose.TvShizukuTheme
import moe.shizuku.manager.ui.compose.WearShizukuTheme
import moe.shizuku.manager.utils.EnvironmentUtils
import moe.shizuku.manager.utils.SmartLogManager
import rikka.lifecycle.Status
import rikka.shizuku.Shizuku

private const val PERMISSION_POLL_MS = 2500L

class ApplicationManagementActivity : AppActivity() {

    private val viewModel by appsViewModel()

    private val binderDeadListener = Shizuku.OnBinderDeadListener {
        if (!isFinishing) finish()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        if (!Shizuku.pingBinder()) {
            finish()
            return
        }
        Shizuku.addBinderDeadListener(binderDeadListener)

        val mode = when {
            EnvironmentUtils.isWatch(this) -> AppListMode.WATCH
            EnvironmentUtils.isTV(this) -> AppListMode.TV
            else -> AppListMode.PHONE
        }
        viewModel.grantedCount.observe(this) {
            if (it.status == Status.ERROR) {
                val error = it.error
                SmartLogManager.recordManagerError(
                    "APP_MANAGEMENT_PACKAGES",
                    "Failed to load application list from server",
                    error
                )
                Toast.makeText(this, error.toString(), Toast.LENGTH_SHORT).show()
                finish()
            }
        }
        viewModel.load(mode)
        if (mode.needsIcons) {
            lifecycleScope.launch {
                repeatOnLifecycle(Lifecycle.State.STARTED) { observeIconPackageChanges() }
            }
        }
        lifecycleScope.launch {
            var refreshOnResume = mode.needsIcons && viewModel.rows.value != null
            repeatOnLifecycle(Lifecycle.State.RESUMED) {
                if (refreshOnResume) viewModel.refreshIconSources()
                refreshOnResume = mode.needsIcons
                while (true) {
                    viewModel.refreshGranted()
                    delay(PERMISSION_POLL_MS)
                }
            }
        }

        setContent {
            val rows by viewModel.rows.collectAsStateWithLifecycle()
            val loadIcon = remember(viewModel) { viewModel::loadIcon }
            var showAdbLimitedDialog by remember { mutableStateOf(false) }
            val onToggle = remember(viewModel) {
                { row: AppRow -> viewModel.toggle(row.uid, row.packageName) }
            }

            LaunchedEffect(viewModel) {
                launch { viewModel.adbLimited.collect { showAdbLimitedDialog = true } }
                viewModel.updateFailures.collect { failures ->
                    Toast.makeText(
                        this@ApplicationManagementActivity,
                        getString(R.string.app_management_update_failed, failures.size, failures.first()),
                        Toast.LENGTH_LONG
                    ).show()
                }
            }

            ManagementTheme(mode) {
                Box(modifier = Modifier.fillMaxSize()) {
                    when (mode) {
                        AppListMode.WATCH -> WearApplicationManagementScreen(
                            apps = rows.orEmpty(),
                            onToggle = onToggle
                        )
                        AppListMode.TV -> TvApplicationManagementScreen(
                            apps = rows.orEmpty(),
                            loadIcon = loadIcon,
                            onNavigateUp = { finish() },
                            onToggle = onToggle,
                            onSelectAll = viewModel::setAll
                        )
                        else -> PhoneApplicationManagementContent(
                            rows = rows,
                            loadIcon = loadIcon,
                            onNavigateUp = { finish() },
                            onToggle = onToggle,
                            onSetAll = viewModel::setAll,
                            onRefreshGranted = { lifecycleScope.launch { viewModel.refreshGranted() } },
                            onAdbLimited = { showAdbLimitedDialog = true }
                        )
                    }
                    if (showAdbLimitedDialog) {
                        HomeAdbLimitedDialog(onDismiss = { showAdbLimitedDialog = false })
                    }
                }
            }
        }
    }

    private suspend fun observeIconPackageChanges(): Unit = coroutineScope {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.action == Intent.ACTION_PACKAGE_REMOVED &&
                    intent.getBooleanExtra(Intent.EXTRA_REPLACING, false)
                ) return
                val name = intent.data?.schemeSpecificPart ?: return
                launch { viewModel.refreshIconSources(name) }
            }
        }
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_PACKAGE_ADDED)
            addAction(Intent.ACTION_PACKAGE_REMOVED)
            addAction(Intent.ACTION_PACKAGE_CHANGED)
            addDataScheme("package")
        }
        ContextCompat.registerReceiver(
            this@ApplicationManagementActivity,
            receiver,
            filter,
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
        try {
            awaitCancellation()
        } finally {
            unregisterReceiver(receiver)
        }
    }

    override fun onDestroy() {
        Shizuku.removeBinderDeadListener(binderDeadListener)
        super.onDestroy()
    }
}

@Composable
private fun ManagementTheme(mode: AppListMode, content: @Composable () -> Unit) {
    ProvideManagementIconVisibility {
        when (mode) {
            AppListMode.WATCH -> WearShizukuTheme { content() }
            AppListMode.TV -> TvShizukuTheme { content() }
            else -> ShizukuExpressiveTheme { content() }
        }
    }
}
