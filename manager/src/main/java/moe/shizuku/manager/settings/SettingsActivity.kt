@file:OptIn(androidx.compose.material3.ExperimentalMaterial3ExpressiveApi::class)

package moe.shizuku.manager.settings

import android.content.Intent
import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringArrayResource
import androidx.compose.ui.res.stringResource
import kotlinx.coroutines.delay
import moe.shizuku.manager.R
import moe.shizuku.manager.admin.DeviceAdminRecovery
import moe.shizuku.manager.app.AppActivity
import moe.shizuku.manager.ui.compose.TvShizukuTheme
import moe.shizuku.manager.ui.compose.WearShizukuTheme
import moe.shizuku.manager.ui.compose.htmlToPlainText
import moe.shizuku.manager.utils.CustomTabsHelper
import moe.shizuku.manager.utils.EnvironmentUtils

class SettingsActivity : AppActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val initialRoute: PhoneSettingsRoute = intent
            ?.getStringExtra(EXTRA_CATEGORY)
            ?.let { name -> SettingsCategory.entries.firstOrNull { it.name == name } }
            ?.let { PhoneSettingsRoute.Category(it) }
            ?: PhoneSettingsRoute.Root

        setContent {
            val state = rememberSettingsUiState(this)
            var phoneRoute by rememberSaveable(stateSaver = PhoneSettingsRouteSaver) {
                mutableStateOf(initialRoute)
            }
            val localeOptions = remember(state.languageTag) {
                buildLocaleOptions(this@SettingsActivity, state.languageTag)
            }
            val languageSummary = localeOptions.firstOrNull { it.tag == state.languageTag }?.title
                ?: stringResource(R.string.follow_system)
            val nightValues = resources.getIntArray(R.array.night_mode_value).toList()
            val nightLabels = stringArrayResource(R.array.night_mode).toList()
            val nightSummary = nightLabels.getOrElse(nightValues.indexOf(state.nightMode)) {
                stringResource(R.string.follow_system)
            }
            val contributors = htmlToPlainText(getString(R.string.translation_contributors))

            LaunchedEffect(state.recreateTick) {
                if (state.recreateTick > 0) {
                    delay(260)
                    recreate()
                }
            }

            val isWatch = EnvironmentUtils.isWatch(this@SettingsActivity)
            val isTv = EnvironmentUtils.isTV(this@SettingsActivity)

            val initialPage = (initialRoute as? PhoneSettingsRoute.Category)?.let { DevicePage.from(it.category) }
            val openLab = { startActivity(Intent(this@SettingsActivity, LabFeaturesActivity::class.java)) }

            Box(modifier = Modifier.fillMaxSize()) {
                if (isWatch) {
                    WearShizukuTheme {
                        WearSettingsScreen(state, initialPage, languageSummary, nightSummary, openLab)
                    }
                } else if (isTv) {
                    TvShizukuTheme {
                        TvSettingsScreen(state, initialPage, languageSummary, nightSummary, openLab) { finish() }
                    }
                } else {
                    PhoneSettingsContent(
                        state = state,
                        phoneRoute = phoneRoute,
                        onPhoneRouteChange = { phoneRoute = it },
                        nightSummary = nightSummary,
                        languageSummary = languageSummary,
                        contributors = contributors,
                        onNavigateUp = { finish() },
                        onOpenLabFeatures = openLab,
                        onOpenTranslationUrl = { state.showTranslationDialog = true }
                    )
                }

                SettingsDialogsHost(
                    state = state,
                    isWatch = isWatch,
                    isTv = isTv,
                    localeOptions = localeOptions,
                    nightValues = nightValues,
                    nightLabels = nightLabels,
                    onRecreate = { recreate() },
                    onOpenTranslationUrl = {
                        CustomTabsHelper.launchUrlOrCopy(
                            this@SettingsActivity,
                            getString(R.string.translation_url)
                        )
                    }
                )
            }
        }
    }

    override fun onResume() {
        super.onResume()
        DeviceAdminRecovery.refreshStatus(this)
    }

    companion object {
        const val EXTRA_CATEGORY = "extra_category"
    }
}
