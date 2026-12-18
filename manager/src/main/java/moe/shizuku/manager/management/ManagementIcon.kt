package moe.shizuku.manager.management

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.res.Configuration
import android.graphics.Bitmap
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.key
import androidx.compose.runtime.produceState
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalConfiguration
import androidx.core.content.pm.PackageInfoCompat
import androidx.core.graphics.drawable.toBitmap
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal fun PackageInfo.iconRevision(application: ApplicationInfo) = AppIconRevision(
    application.uid,
    packageName,
    lastUpdateTime,
    PackageInfoCompat.getLongVersionCode(this),
    application.sourceDir,
    application.icon
)

internal object ManagementIconLoader {
    private data class Variant(val revision: AppIconRevision, val configuration: Configuration)

    private const val ICON_PX = 96
    private val cache = AppIconCache<Variant, Bitmap>(4L * 1024 * 1024) { it.allocationByteCount }
    private val decodeMutex = Mutex()

    fun trim() = cache.clear()

    fun invalidatePackage(packageName: String) {
        cache.invalidate { it.revision.packageName == packageName }
    }

    suspend fun load(
        context: Context,
        revision: AppIconRevision,
        configuration: Configuration,
        application: ApplicationInfo
    ): ImageBitmap? {
        val variant = Variant(revision, Configuration(configuration))
        cache.get(variant)?.let { return it.asImageBitmap() }
        return decodeMutex.withLock {
            val cached = cache.get(variant)
            if (cached != null) return@withLock cached.asImageBitmap()

            val generation = cache.generation()
            val bitmap = withContext(Dispatchers.IO) {
                try {
                    val manager = context.createConfigurationContext(variant.configuration).packageManager
                    application.loadIcon(manager).toBitmap(ICON_PX, ICON_PX, Bitmap.Config.ARGB_8888)
                } catch (_: RuntimeException) {
                    null
                }
            } ?: return@withLock null

            // A trim or package change can arrive while decoding.
            cache.putIfCurrent(variant, bitmap, generation)
            bitmap.asImageBitmap()
        }
    }
}

internal typealias LoadManagementIcon = suspend (AppIconRevision, Configuration) -> ImageBitmap?

private val LocalManagementIconVisibility = staticCompositionLocalOf { false }

@Composable
internal fun ProvideManagementIconVisibility(content: @Composable () -> Unit) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val visible = lifecycle.currentStateAsState().value.isAtLeast(Lifecycle.State.STARTED)
    CompositionLocalProvider(LocalManagementIconVisibility provides visible, content = content)
}

@Composable
internal fun managementIcon(row: AppRow, load: LoadManagementIcon): ImageBitmap? {
    val revision = row.iconRevision ?: return null
    if (!LocalManagementIconVisibility.current) return null
    val configuration = LocalConfiguration.current

    // Reset the placeholder before an older revision or theme can paint.
    return key(revision, configuration) {
        produceState<ImageBitmap?>(null, revision, configuration, load) {
            value = load(revision, configuration)
        }.value
    }
}
