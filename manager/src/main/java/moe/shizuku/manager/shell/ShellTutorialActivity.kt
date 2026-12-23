@file:OptIn(
    androidx.compose.material3.ExperimentalMaterial3Api::class,
    androidx.compose.material3.ExperimentalMaterial3ExpressiveApi::class
)

package moe.shizuku.manager.shell

import android.content.ClipData
import android.content.Intent
import android.content.ClipboardManager
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import moe.shizuku.manager.Helps
import moe.shizuku.manager.R
import moe.shizuku.manager.app.AppActivity
import moe.shizuku.manager.ui.compose.ShizukuExpressiveTheme
import moe.shizuku.manager.utils.CustomTabsHelper

class ShellTutorialActivity : AppActivity() {

    companion object {

        private const val SH_NAME = RishFileExport.SCRIPT
        private const val DEX_NAME = RishFileExport.DEX
    }

    private val openDocumentsTree =
        registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { tree: Uri? ->
            if (tree == null) return@registerForActivityResult

            lifecycleScope.launch {
                val message = try {
                    val exported = withContext(Dispatchers.IO) { exportRishFiles(contentResolver, assets, tree) }
                    if (exported) R.string.terminal_export_complete else R.string.terminal_export_conflict
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    R.string.terminal_export_failed
                }
                Toast.makeText(this@ShellTutorialActivity, message, Toast.LENGTH_LONG).show()
            }
        }

    private fun copyCommandToClipboard(command: String) {
        getSystemService(ClipboardManager::class.java)
            ?.setPrimaryClip(ClipData.newPlainText(SH_NAME, command))
        Toast.makeText(this, getString(R.string.toast_copied_to_clipboard, command), Toast.LENGTH_SHORT).show()
    }

    private fun openTerminalOrCopy(command: String) {
        copyCommandToClipboard(command)
        val intent = packageManager.getLaunchIntentForPackage("com.termux")?.apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        if (intent == null || runCatching { startActivity(intent) }.isFailure) {
            Toast.makeText(this, R.string.guide_rish_terminal_missing, Toast.LENGTH_LONG).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        setContent {
            val shName = SH_NAME
            val dexName = DEX_NAME

            BackHandler {
                finish()
            }

            if (moe.shizuku.manager.utils.EnvironmentUtils.isTV(this@ShellTutorialActivity)) {
                moe.shizuku.manager.ui.compose.TvShizukuTheme {
                    TvShellTutorialScreen(
                        onNavigateUp = { finish() },
                        shName = shName,
                        dexName = dexName,
                        onExportFiles = {
                            try {
                                openDocumentsTree.launch(null)
                            } catch (_: android.content.ActivityNotFoundException) {
                                Toast.makeText(this@ShellTutorialActivity, R.string.terminal_export_failed, Toast.LENGTH_LONG).show()
                            }
                        },
                        onViewHelp = { CustomTabsHelper.launchUrlOrCopy(this@ShellTutorialActivity, Helps.RISH.get()) }
                    )
                }
            } else {
                ShizukuExpressiveTheme {
                    ShellGuideScreen(
                        shName = shName,
                        dexName = dexName,
                        onNavigateUp = { finish() },
                        onExportFiles = { openDocumentsTree.launch(null) },
                        onCopyCommand = { copyCommandToClipboard(it) },
                        onCopySetup = {
                            copyCommandToClipboard("export RISH_APPLICATION_ID=\"com.termux\"\nsh $shName")
                        },
                        onOpenTerminal = {
                            openTerminalOrCopy("export RISH_APPLICATION_ID=\"com.termux\"\nsh $shName")
                        },
                        onViewHelp = {
                            CustomTabsHelper.launchUrlOrCopy(this@ShellTutorialActivity, Helps.RISH.get())
                        }
                    )
                }
            }
        }
    }
}
