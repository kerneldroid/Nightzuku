package moe.shizuku.manager.management

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.annotation.MainThread
import androidx.compose.ui.graphics.ImageBitmap
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import moe.shizuku.manager.authorization.AuthorizationManager
import moe.shizuku.manager.utils.ShizukuSystemApis
import moe.shizuku.manager.utils.UserHandleCompat
import rikka.lifecycle.Resource
import rikka.lifecycle.viewModels
import rikka.shizuku.Shizuku
import rikka.shizuku.server.ClientRouting

@MainThread
fun ComponentActivity.appsViewModel() = viewModels { AppsViewModel(this) }

class AppsViewModel(context: Context) : ViewModel() {

    private val appContext = context.applicationContext

    private val _grantedCount = MutableLiveData<Resource<Int>>()
    val grantedCount: LiveData<Resource<Int>> = _grantedCount

    private val _updateFailures = MutableSharedFlow<List<String>>(extraBufferCapacity = 1)
    val updateFailures = _updateFailures.asSharedFlow()

    private val _rows = MutableStateFlow<List<AppRow>?>(null)

    /** Null until the first list snapshot arrives. */
    val rows: StateFlow<List<AppRow>?> = _rows.asStateFlow()

    private val _adbLimited = MutableSharedFlow<Unit>(extraBufferCapacity = 1)

    /** Fires when ADB-only Shizuku refused to change a permission. */
    val adbLimited: SharedFlow<Unit> = _adbLimited.asSharedFlow()

    private val loadMutex = Mutex()
    private val mutationMutex = Mutex()

    private val gate = RefreshGate()
    private var mode = AppListMode.COUNT
    private var iconSources: Map<AppIconRevision, ApplicationInfo> = emptyMap()

    internal fun load(mode: AppListMode = AppListMode.COUNT) {
        viewModelScope.launch {
            loadMutex.withLock {
                if (mode != AppListMode.COUNT && mode == this@AppsViewModel.mode && _rows.value != null) {
                    return@withLock
                }
                this@AppsViewModel.mode = mode
                doLoad(mode)
            }
        }
    }

    // Use the legacy defaults only when there is no previous state to preserve.
    private fun AppListMode.status(uid: Int, initial: Boolean = false) = readStatus(
        uid,
        allowed = AuthorizationManager::hasAllowedFlag,
        oneTime = {
            if (initial) AuthorizationManager.isOneTime(it) else AuthorizationManager.isOneTimeOrNull(it)
        },
        remaining = {
            if (initial) AuthorizationManager.getAccessTimerRemaining(it)
            else AuthorizationManager.getAccessTimerRemainingOrNull(it)
        }
    )

    private class Loaded(
        val icons: Map<AppIconRevision, ApplicationInfo>,
        val rows: List<AppRow>?,
        val count: Int
    )

    private suspend fun doLoad(mode: AppListMode) {
        try {
            val pm = appContext.packageManager
            val loaded = withContext(Dispatchers.IO) {
                val packages = AuthorizationManager.getPackages().filter { it.applicationInfo != null }
                val statuses = packages.statusesByUid({ it.applicationInfo!!.uid }) { uid ->
                    mode.status(uid, initial = true)
                }
                val count = packages.count { statuses[it.applicationInfo!!.uid]?.granted == true }
                val profiles = mutableMapOf<Int, String?>()
                val rows = if (mode == AppListMode.COUNT) null else packages.map { pi ->
                    val status = checkNotNull(statuses[pi.applicationInfo!!.uid])
                    buildRow(pm, pi, status, mode, profiles)
                }
                Loaded(if (mode.needsIcons) iconSourcesOf(packages) else emptyMap(), rows, count)
            }
            iconSources = loaded.icons
            _rows.value = loaded.rows
            _grantedCount.value = Resource.success(loaded.count)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            _grantedCount.value = Resource.error(e, 0)
        }
    }

    @MainThread
    internal suspend fun refreshIconSources(changedPackage: String? = null) {
        loadMutex.withLock {
            val current = _rows.value ?: return
            if (!mode.needsIcons) return
            if (changedPackage != null) {
                ManagementIconLoader.invalidatePackage(changedPackage)
                if (current.none { it.packageName == changedPackage }) return
            }

            val refreshed = try {
                withContext(Dispatchers.IO) { iconSourcesOf(AuthorizationManager.getPackages()) }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                return
            }
            val revisions = refreshed.keys.associateBy { AppRow.keyOf(it.uid, it.packageName) }

            // Update icon metadata on the current rows without touching concurrent grant edits.
            iconSources = refreshed
            _rows.update { it?.withIconRevisions(revisions) }
        }
    }

    @MainThread
    internal suspend fun loadIcon(revision: AppIconRevision, configuration: Configuration): ImageBitmap? {
        val application = iconSources[revision] ?: return null
        return ManagementIconLoader.load(appContext, revision, configuration, application)
    }

    private fun iconSourcesOf(packages: List<PackageInfo>): Map<AppIconRevision, ApplicationInfo> =
        buildMap {
            for (info in packages) {
                val application = info.applicationInfo ?: continue
                put(info.iconRevision(application), application)
            }
        }

    @MainThread
    suspend fun refreshGranted() {
        val snapshot = _rows.value ?: return
        val token = gate.startRead() ?: return
        val currentMode = mode
        val fresh = withContext(Dispatchers.IO) {
            snapshot.statusesByUid(AppRow::uid) { uid ->
                try {
                    currentMode.status(uid)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    null
                }
            }
        }

        if (!gate.canPublish(token)) return
        _rows.update { it?.withStatuses(fresh) }
        publishCount()
    }

    @MainThread
    fun toggle(uid: Int, packageName: String) {
        val current = _rows.value?.firstOrNull { it.uid == uid && it.packageName == packageName } ?: return
        updateGrants(listOf(current), !current.granted)
    }

    @MainThread
    fun setAll(granted: Boolean) {
        val targets = _rows.value?.distinctBy(AppRow::uid) ?: return
        updateGrants(targets, granted)
    }

    private fun updateGrants(targets: List<AppRow>, granted: Boolean) {
        val optimistic = gate.beginMutation(targets, granted)
        _rows.update { it?.withStatuses(optimistic) }
        publishCount()
        viewModelScope.launch {
            val succeeded = mutableSetOf<Int>()
            val failures = mutableListOf<String>()
            var restricted = false
            mutationMutex.withLock {
                try {
                    withContext(Dispatchers.IO) {
                        for (row in targets) {
                            try {
                                if (granted) {
                                    AuthorizationManager.grant(row.packageName, row.uid)
                                } else {
                                    AuthorizationManager.revoke(row.packageName, row.uid)
                                }
                                succeeded += row.uid
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                Log.w(TAG, "Failed to update ${row.packageName}", e)
                                if (e is SecurityException) restricted = true
                                failures += row.packageName
                            }
                        }
                    }
                } finally {
                    val confirmed = gate.endMutation(targets, granted, succeeded)
                    _rows.update { it?.withStatuses(confirmed) }
                    publishCount()
                }
            }
            val shown = restricted && targets.size == 1 && notifyAdbLimitedIfNeeded()
            if (!shown && failures.isNotEmpty()) {
                _updateFailures.tryEmit(failures)
            }
            refreshGranted()
        }
    }

    private fun publishCount() {
        val rows = _rows.value ?: return
        val count = rows.count { it.granted }
        if (_grantedCount.value?.data != count) {
            _grantedCount.value = Resource.success(count)
        }
    }

    private suspend fun notifyAdbLimitedIfNeeded(): Boolean {
        val serverUid = withContext(Dispatchers.IO) {
            try {
                Shizuku.getUid()
            } catch (_: Throwable) {
                null
            }
        } ?: return false
        return serverUid != 0 && _adbLimited.tryEmit(Unit)
    }

    private fun buildRow(
        pm: PackageManager,
        pi: PackageInfo,
        status: UidStatus,
        mode: AppListMode,
        profiles: MutableMap<Int, String?>
    ): AppRow {
        val ai = pi.applicationInfo!!
        val label = try {
            ai.loadLabel(pm)
        } catch (_: Exception) {
            null
        }
        val title = appTitle(
            label,
            pi.packageName,
            UserHandleCompat.getUserId(ai.uid),
            UserHandleCompat.myUserId()
        ) { id ->
            if (id !in profiles) {
                profiles[id] = try {
                    ShizukuSystemApis.getUserInfo(id).name
                } catch (_: Exception) {
                    null
                }
            }
            profiles[id]
        }
        val isNativeWire = mode == AppListMode.PHONE && ClientRouting.route(pi) == ClientRouting.Wire.NIGHTZUKU
        return AppRow(
            packageName = pi.packageName,
            uid = ai.uid,
            title = title,
            iconRevision = if (mode.needsIcons) pi.iconRevision(ai) else null,
            requiresRoot = ai.metaData?.getBoolean("moe.shizuku.client.V3_REQUIRES_ROOT") == true,
            granted = status.granted,
            isNativeWire = isNativeWire,
            isOneTime = status.isOneTime,
            timerRemainingMs = status.timerRemainingMs
        )
    }

    private companion object {
        const val TAG = "AppsViewModel"
    }
}
