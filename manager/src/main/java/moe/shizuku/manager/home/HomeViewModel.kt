package moe.shizuku.manager.home

import android.content.pm.PackageManager
import androidx.annotation.MainThread
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import moe.shizuku.manager.model.ServiceStatus
import moe.shizuku.manager.utils.Logger.LOGGER
import moe.shizuku.manager.utils.SmartLogManager
import rikka.lifecycle.Resource
import rikka.shizuku.Shizuku

class HomeViewModel : ViewModel() {

    private val _serviceStatus = MutableLiveData<Resource<ServiceStatus>>()
    val serviceStatus = _serviceStatus as LiveData<Resource<ServiceStatus>>

    private var refresh: Job? = null

    private fun load(): ServiceStatus {
        if (!Shizuku.pingBinder()) {
            return ServiceStatus()
        }

        val uid = Shizuku.getUid()
        val apiVersion = Shizuku.getVersion()
        val patchVersion = Shizuku.getServerPatchVersion().let { if (it < 0) 0 else it }
        val seContext = if (apiVersion >= 6) {
            try {
                Shizuku.getSELinuxContext()
            } catch (tr: Throwable) {
                LOGGER.w(tr, "getSELinuxContext")
                null
            }
        } else null
        val permissionTest =
            Shizuku.checkRemotePermission("android.permission.GRANT_RUNTIME_PERMISSIONS") == PackageManager.PERMISSION_GRANTED

        return ServiceStatus(uid, apiVersion, patchVersion, seContext, permissionTest)
    }

    @MainThread
    fun reload() {
        // A dead/received binder callback or a new foreground visit supersedes older reads.
        refresh?.cancel()
        refresh = viewModelScope.launch {
            try {
                val status = withContext(Dispatchers.IO) { load() }
                _serviceStatus.value = Resource.success(status)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                ensureActive()
                SmartLogManager.recordManagerError("HOME_STATUS_RELOAD", "Failed to query service status", e)
                _serviceStatus.value = Resource.error(e, ServiceStatus())
            }
        }
    }
}
