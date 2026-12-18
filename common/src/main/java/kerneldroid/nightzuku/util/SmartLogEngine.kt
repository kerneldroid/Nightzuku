package kerneldroid.nightzuku.util

import android.os.Build
import android.os.Process
import android.system.Os
import android.system.OsConstants
import android.util.Base64
import java.io.File
import java.io.FileDescriptor
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

/**
 * Cross-layer Smart Log snapshot engine shared between `shizuku_server`, `rust/starter` spool files,
 * and the Nightzuku Manager application.
 *
 * Captures, deduplicates, serializes, and merges diagnostic snapshots across Manager crashes,
 * Rust starter/pairing errors, NightDog recovery events, and Android QPR hidden API changes.
 */
object SmartLogEngine {

    const val BEGIN_MARKER = "===SMART_SNAPSHOT_BEGIN==="
    const val END_MARKER = "===SMART_SNAPSHOT_END==="
    const val BASE64_PREFIX = "base64:"

    const val METHOD_PUSH_SMART_LOG = "pushSmartLog"
    const val EXTRA_SMART_LOG_PAYLOAD = "smartLogPayload"
    const val DEFAULT_MANAGER_PACKAGE = "kerneldroid.nightzuku"
    const val MANAGER_PROVIDER_AUTHORITY = "kerneldroid.nightzuku.shizuku"

    /** Private spool shared by the native starter and the privileged server. */
    const val SPOOL_SHELL_PATH = "/data/user_de/0/com.android.shell/nightzuku_smart.log"
    const val SPOOL_FILE_NAME = "nightzuku_smart.log"

    @Volatile
    private var activeManagerPackage: String = DEFAULT_MANAGER_PACKAGE

    @Volatile
    private var activeManagerUserId = 0

    /**
     * Configures the active manager package name used to derive app-owned spool paths in stealth
     * builds. Defaults to [DEFAULT_MANAGER_PACKAGE].
     */
    @JvmStatic
    @JvmOverloads
    fun setManagerPackage(packageName: String?, userId: Int = 0) {
        val trimmed = packageName?.trim()
        if (!trimmed.isNullOrEmpty()) {
            activeManagerPackage = trimmed
            activeManagerUserId = userId
        }
    }

    @JvmStatic
    fun getManagerPackage(): String = activeManagerPackage

    /**
     * Legacy external cache spool path. The Manager can still import old snapshots from it.
     */
    @JvmStatic
    @JvmOverloads
    fun spoolExtEmulatedPath(managerPackage: String = activeManagerPackage): String =
        "/storage/emulated/$activeManagerUserId/Android/data/$managerPackage/cache/$SPOOL_FILE_NAME"

    /**
     * Legacy device-encrypted Manager cache spool path.
     */
    @JvmStatic
    @JvmOverloads
    fun spoolAppDeCachePath(managerPackage: String = activeManagerPackage): String =
        "/data/user_de/$activeManagerUserId/$managerPackage/cache/$SPOOL_FILE_NAME"

    /**
     * Legacy credential-encrypted Manager cache spool path.
     */
    @JvmStatic
    @JvmOverloads
    fun spoolAppCeCachePath(managerPackage: String = activeManagerPackage): String =
        if (activeManagerUserId == 0) {
            "/data/data/$managerPackage/cache/$SPOOL_FILE_NAME"
        } else {
            "/data/user/$activeManagerUserId/$managerPackage/cache/$SPOOL_FILE_NAME"
        }

    @JvmStatic
    val SPOOL_EXT_EMULATED_PATH: String
        get() = spoolExtEmulatedPath()

    @JvmStatic
    val SPOOL_APP_DE_CACHE_PATH: String
        get() = spoolAppDeCachePath()

    @JvmStatic
    val SPOOL_APP_CE_CACHE_PATH: String
        get() = spoolAppCeCachePath()

    const val MAX_SNAPSHOTS_RETAINED = 25
    private const val MAX_SPOOL_FILE_BYTES = 128 * 1024
    private const val MODE_OWNER_ONLY = 0x180
    private const val SHELL_UID = 2000

    data class SmartLogSnapshot(
        val id: String = UUID.randomUUID().toString().take(8),
        val timestampMs: Long = System.currentTimeMillis(),
        val source: String,
        val category: String,
        val severity: String,
        val summary: String,
        val details: String,
        val occurrences: Int = 1
    ) {
        val fingerprint: String
            get() = "$source|$category|${summary.take(120)}"

        fun formattedTimestamp(): String {
            return try {
                SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(Date(timestampMs))
            } catch (_: Throwable) {
                timestampMs.toString()
            }
        }
    }

    @JvmStatic
    fun stackTraceToString(throwable: Throwable?): String {
        if (throwable == null) return ""
        return try {
            val sw = StringWriter(512)
            PrintWriter(sw).use { pw ->
                throwable.printStackTrace(pw)
            }
            sw.toString().trim()
        } catch (_: Throwable) {
            "${throwable.javaClass.name}: ${throwable.message}"
        }
    }

    @JvmStatic
    fun encodeBase64Payload(raw: String): String {
        return try {
            val encoded = Base64.encodeToString(raw.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
            "$BASE64_PREFIX$encoded"
        } catch (_: Throwable) {
            raw
        }
    }

    @JvmStatic
    fun decodePayloadIfNeeded(payload: String?): String {
        if (payload.isNullOrBlank()) return ""
        val trimmed = payload.trim()
        if (!trimmed.startsWith(BASE64_PREFIX)) {
            return trimmed
        }
        val b64 = trimmed.removePrefix(BASE64_PREFIX).trim()
        return try {
            String(Base64.decode(b64, Base64.DEFAULT), Charsets.UTF_8)
        } catch (_: Throwable) {
            // java.util.Base64 is API 26+; never touch it on older devices.
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return ""
            try {
                String(java.util.Base64.getDecoder().decode(b64), Charsets.UTF_8)
            } catch (_: Throwable) {
                ""
            }
        }
    }

    @JvmStatic
    fun serializeSnapshot(snapshot: SmartLogSnapshot): String {
        val cleanSummary = snapshot.summary.take(2_000).replace('\n', ' ').trim()
        val cleanDetails = snapshot.details
            .take(16_000)
            .replace(BEGIN_MARKER, "[SNAPSHOT_BEGIN]")
            .replace(END_MARKER, "[SNAPSHOT_END]")
            .trim()
        return buildString(cleanDetails.length + 256) {
            appendLine(BEGIN_MARKER)
            appendLine("ID: ${snapshot.id}")
            appendLine("TIMESTAMP_MS: ${snapshot.timestampMs}")
            appendLine("SOURCE: ${snapshot.source}")
            appendLine("CATEGORY: ${snapshot.category}")
            appendLine("SEVERITY: ${snapshot.severity}")
            appendLine("OCCURRENCES: ${snapshot.occurrences}")
            appendLine("SUMMARY: $cleanSummary")
            appendLine("DETAILS:")
            appendLine(cleanDetails)
            appendLine(END_MARKER)
        }
    }

    @JvmStatic
    fun serializeSnapshots(snapshots: List<SmartLogSnapshot>): String {
        if (snapshots.isEmpty()) return ""
        val sb = StringBuilder(snapshots.size * 512)
        for (snap in snapshots) {
            sb.append(serializeSnapshot(snap))
        }
        return sb.toString()
    }

    private val snapshotMarkers = Regex(
        "^(?:${Regex.escape(BEGIN_MARKER)}|${Regex.escape(END_MARKER)})$",
        RegexOption.MULTILINE
    )

    @JvmStatic
    fun parseSnapshots(raw: String): List<SmartLogSnapshot> {
        val decoded = decodePayloadIfNeeded(raw)
        if (decoded.isBlank()) return emptyList()
        val results = ArrayList<SmartLogSnapshot>()
        var bodyStart = -1
        for (marker in snapshotMarkers.findAll(decoded)) {
            if (marker.value == BEGIN_MARKER) {
                // A new frame supersedes an unfinished frame, for example after a partial write.
                bodyStart = marker.range.last + 1
            } else if (bodyStart >= 0) {
                val block = decoded.substring(bodyStart, marker.range.first).trim()
                parseSingleBlock(block)?.let { mergeIntoList(results, it) }
                bodyStart = -1
            }
        }

        return results.takeLast(MAX_SNAPSHOTS_RETAINED)
    }

    private fun parseSingleBlock(block: String): SmartLogSnapshot? {
        val lines = block.lines()
        var id = ""
        var timestampMs = System.currentTimeMillis()
        var source = "UNKNOWN"
        var category = "GENERAL"
        var severity = "ERROR"
        var occurrences = 1
        var summary = ""
        val detailsBuilder = StringBuilder()
        var inDetails = false

        for (line in lines) {
            if (inDetails) {
                detailsBuilder.appendLine(line)
                continue
            }
            when {
                line.startsWith("ID:") -> id = line.substringAfter("ID:").trim()
                line.startsWith("TIMESTAMP_MS:") -> {
                    timestampMs = line.substringAfter("TIMESTAMP_MS:").trim().toLongOrNull()
                        ?: System.currentTimeMillis()
                }
                line.startsWith("SOURCE:") -> source = line.substringAfter("SOURCE:").trim()
                line.startsWith("CATEGORY:") -> category = line.substringAfter("CATEGORY:").trim()
                line.startsWith("SEVERITY:") -> severity = line.substringAfter("SEVERITY:").trim()
                line.startsWith("OCCURRENCES:") -> {
                    occurrences = line.substringAfter("OCCURRENCES:").trim().toIntOrNull()?.coerceAtLeast(1) ?: 1
                }
                line.startsWith("SUMMARY:") -> summary = line.substringAfter("SUMMARY:").trim()
                line.startsWith("DETAILS:") -> inDetails = true
            }
        }

        if (summary.isBlank() && detailsBuilder.isEmpty()) return null
        if (id.isBlank()) {
            id = Integer.toHexString((timestampMs xor summary.hashCode().toLong()).toInt())
        }
        return SmartLogSnapshot(
            id = id,
            timestampMs = timestampMs,
            source = source,
            category = category,
            severity = severity,
            summary = summary.ifBlank { "$source:$category" },
            details = detailsBuilder.toString().trim(),
            occurrences = occurrences
        )
    }

    @JvmStatic
    fun mergeSnapshots(
        existing: List<SmartLogSnapshot>,
        incoming: List<SmartLogSnapshot>
    ): List<SmartLogSnapshot> {
        val merged = ArrayList<SmartLogSnapshot>(existing.size + incoming.size)
        for (item in existing) {
            mergeIntoList(merged, item)
        }
        for (item in incoming) {
            mergeIntoList(merged, item)
        }
        merged.sortBy { it.timestampMs }
        return if (merged.size > MAX_SNAPSHOTS_RETAINED) {
            merged.subList(merged.size - MAX_SNAPSHOTS_RETAINED, merged.size).toList()
        } else {
            merged
        }
    }

    private fun mergeIntoList(target: MutableList<SmartLogSnapshot>, candidate: SmartLogSnapshot) {
        val idx = target.indexOfFirst { it.id == candidate.id || it.fingerprint == candidate.fingerprint }
        if (idx >= 0) {
            val prev = target[idx]
            val combinedOccurrences = if (prev.id == candidate.id) {
                maxOf(prev.occurrences, candidate.occurrences)
            } else {
                (prev.occurrences.toLong() + candidate.occurrences).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
            }
            val latestTs = maxOf(prev.timestampMs, candidate.timestampMs)
            val richerDetails = if (candidate.details.length >= prev.details.length) candidate.details else prev.details
            target[idx] = prev.copy(
                timestampMs = latestTs,
                details = richerDetails,
                occurrences = combinedOccurrences
            )
        } else {
            target.add(candidate)
        }
    }

    @JvmStatic
    fun readSpool(file: File): List<SmartLogSnapshot> = withSpool(file, OsConstants.O_RDONLY) { fd ->
        parseSnapshots(readSpoolText(fd))
    } ?: emptyList()

    @JvmStatic
    fun appendSnapshotToFile(file: File, snapshot: SmartLogSnapshot) {
        val isShellSpool = file.absolutePath == SPOOL_SHELL_PATH
        withSpool(file, OsConstants.O_RDWR or OsConstants.O_CREAT) { fd ->
            val existing = parseSnapshots(readSpoolText(fd))
            writeSpool(fd, mergeSnapshots(existing, listOf(snapshot)), isShellSpool)
        }
    }

    @JvmStatic
    fun writeSpool(file: File, snapshots: List<SmartLogSnapshot>) {
        val isShellSpool = file.absolutePath == SPOOL_SHELL_PATH
        withSpool(file, OsConstants.O_WRONLY or OsConstants.O_CREAT) { fd ->
            writeSpool(fd, snapshots, isShellSpool)
        }
    }

    internal fun shouldChownShellSpool(path: String, effectiveUid: Int): Boolean {
        return effectiveUid == 0 && path == SPOOL_SHELL_PATH
    }

    private fun currentEffectiveUid(): Int {
        return runCatching { Os.geteuid() }.getOrElse {
            runCatching { Process.myUid() }.getOrDefault(-1)
        }
    }

    private fun writeSpool(
        fd: FileDescriptor,
        snapshots: List<SmartLogSnapshot>,
        isShellSpool: Boolean
    ) {
        var start = 0
        var bytes = serializeSnapshots(snapshots).toByteArray(Charsets.UTF_8)
        while (bytes.size > MAX_SPOOL_FILE_BYTES && start < snapshots.lastIndex) {
            start++
            bytes = serializeSnapshots(snapshots.subList(start, snapshots.size)).toByteArray(Charsets.UTF_8)
        }
        // Keep the shared shell spool owned by shell (2000:2000) even when written under root
        // (uid 0), so a later ADB-mode session (uid 2000) does not hit EACCES on mode 0600.
        if (isShellSpool && currentEffectiveUid() == 0) {
            runCatching { Os.fchown(fd, SHELL_UID, SHELL_UID) }
        }
        Os.fchmod(fd, MODE_OWNER_ONLY)
        Os.lseek(fd, 0, OsConstants.SEEK_SET)
        var offset = 0
        while (offset < bytes.size) {
            val written = Os.write(fd, bytes, offset, bytes.size - offset)
            if (written <= 0) break
            offset += written
        }
        Os.ftruncate(fd, offset.toLong())
    }

    private fun <T> withSpool(file: File, access: Int, action: (FileDescriptor) -> T): T? {
        val fd = try {
            Os.open(file.absolutePath, access or OsConstants.O_NOFOLLOW or OsConstants.O_NONBLOCK or
                OsConstants.O_CLOEXEC, MODE_OWNER_ONLY)
        } catch (_: Exception) {
            return null
        }
        try {
            val stat = Os.fstat(fd)
            if (!OsConstants.S_ISREG(stat.st_mode) || stat.st_nlink != 1L) return null
            if (file.absolutePath == SPOOL_SHELL_PATH) {
                if (stat.st_uid != 0 && stat.st_uid != SHELL_UID) {
                    return null
                }
                if (stat.st_uid != SHELL_UID && shouldChownShellSpool(file.absolutePath, currentEffectiveUid())) {
                    runCatching { Os.fchown(fd, SHELL_UID, SHELL_UID) }
                }
            }
            return action(fd)
        } catch (_: Exception) {
            return null
        } finally {
            runCatching { Os.close(fd) }
        }
    }

    private fun readSpoolText(fd: FileDescriptor): String {
        val length = Os.fstat(fd).st_size
        val bytes = ByteArray(length.coerceIn(0, MAX_SPOOL_FILE_BYTES.toLong()).toInt())
        Os.lseek(fd, length - bytes.size, OsConstants.SEEK_SET)
        var used = 0
        while (used < bytes.size) {
            val size = Os.read(fd, bytes, used, bytes.size - used)
            if (size <= 0) break
            used += size
        }
        return String(bytes, 0, used, Charsets.UTF_8)
    }

    @JvmStatic
    fun appendServerSnapshot(snapshot: SmartLogSnapshot) {
        val uid = runCatching { Process.myUid() }.getOrDefault(-1)
        if (uid == 0 || uid == 2000) {
            appendSnapshotToFile(File(SPOOL_SHELL_PATH), snapshot)
        }
    }


    const val DEFAULT_FILTERED_LOGCAT_LINES = 80

    private val LOGCAT_TIME_REGEX = Regex(
        """^\d{2}-\d{2}\s+\d{2}:\d{2}:\d{2}\.\d{3}\s+([VDIWEFA])/([^(:]+?)\s*\(\s*\d+\):\s?(.*)$"""
    )
    private val LOGCAT_THREADTIME_REGEX = Regex(
        """^\d{2}-\d{2}\s+\d{2}:\d{2}:\d{2}\.\d{3}\s+\d+\s+\d+\s+([VDIWEFA])\s+([^:]+?):\s?(.*)$"""
    )

    private val ALLOWED_TAG_PREFIXES = listOf(
        "Shizuku",
        "Nightzuku",
        "NightDog",
        "BinderSender",
        "SmartLog",
        "ServerSmartLog",
        "AdbClient",
        "AdbPairing",
        "AdbMdns",
        "AdbKey",
        "Starter",
        "starter",
        "rish",
        "libadb",
        "libshizuku",
        "HiddenApi",
        "Android17Compat",
        "UsersCompat",
        "TransactGuard",
        "ClientRouting",
        "NightService",
        "UserService",
        "ConfigManager",
        "AuthorizationManager",
        "UserAccessPolicy",
        "Module",
        "AndroidRuntime",
        "DEBUG",
        "tombstoned",
        "System.err"
    )

    private val DENIED_TAG_PREFIXES = listOf(
        "OpenGLRenderer",
        "Adreno",
        "Mali",
        "Vulkan",
        "HWUI",
        "ThreadedRenderer",
        "RenderThread",
        "BLASTBufferQueue",
        "BufferQueue",
        "SurfaceComposerClient",
        "SurfaceControl",
        "SurfaceSyncGroup",
        "VRI[",
        "ViewRootImpl",
        "Choreographer",
        "InsetsController",
        "InsetsSourceConsumer",
        "ImeTracker",
        "InputMethodManager",
        "InputTransport",
        "InputEventReceiver",
        "WindowOnBackDispatcher",
        "WindowManager",
        "DisplayManager",
        "FrameTracker",
        "InteractionJankMonitor",
        "GraphicBuffer",
        "gralloc",
        "libEGL",
        "libGLES",
        "libvulkan",
        "Skia",
        "skia",
        "CompatChangeReporter",
        "ActivityThread",
        "LoadedApk",
        "ResourcesManager",
        "AssetManager",
        "ApplicationLoaders",
        "nativeloader",
        "ziparchive",
        "ProfileInstaller",
        "AutofillManager",
        "ContentCapture",
        "TextView",
        "AppCompatDelegate",
        "TrafficStats",
        "ConnectivityManager",
        "NetworkSecurityConfig",
        "StrictMode",
        "SystemSensorManager",
        "AudioManager",
        "MediaRouter",
        "Phenotype",
        "DynamiteModule",
        "GmsClient",
        "Firebase",
        "PlayCore",
        "SemDesktopMode",
        "SemDvfs",
        "SemWifi",
        "SecContentProvider",
        "Samsung",
        "DecorView",
        "ScrollIdentify",
        "MultiWindow",
        "Miui",
        "MIUI",
        "HyperOS",
        "Oplus",
        "OnePlus",
        "ColorOS",
        "Flyme",
        "Emui",
        "HwFramework",
        "Vivo",
        "Transsion",
        "MTK",
        "MediaTek",
        "Qti",
        "Qualcomm",
        "vendor.",
        "chatty",
        "libc-netbsd",
        "libc++",
        "Parcel",
        "Binder"
    )

    private val RELEVANT_MESSAGE_KEYWORDS = listOf(
        "kerneldroid.nightzuku",
        "moe.shizuku",
        "rikka.shizuku",
        "shizuku_server",
        "nightdog",
        "libadb.so",
        "libshizuku.so",
        "SecurityException",
        "NoSuchMethodError",
        "NoSuchFieldError",
        "UnsatisfiedLinkError",
        "DeadObjectException",
        "RemoteException",
        "SIGSEGV",
        "SIGABRT",
        "SIGBUS",
        "Fatal signal",
        "FATAL EXCEPTION",
        "ANR in",
        "avc: denied"
    )

    private val ART_NOISE_PATTERNS = listOf(
        "Background concurrent",
        "Background young concurrent",
        "Explicit concurrent",
        "Compiler allocated",
        "Clamp target GC heap",
        "WaitForGcToComplete",
        "Accessing hidden method",
        "Accessing hidden field",
        "Relocating",
        "Starting profile saver"
    )

    private fun isStackContinuation(message: String): Boolean {
        val trimmed = message.trimStart()
        return trimmed.startsWith("at ") ||
            trimmed.startsWith("Caused by:") ||
            trimmed.startsWith("Suppressed:") ||
            (trimmed.startsWith("... ") && trimmed.endsWith(" more"))
    }

    private fun containsRelevantKeyword(text: String): Boolean {
        val pkg = activeManagerPackage
        if (pkg != DEFAULT_MANAGER_PACKAGE && text.contains(pkg, ignoreCase = true)) {
            return true
        }
        return RELEVANT_MESSAGE_KEYWORDS.any { text.contains(it, ignoreCase = true) }
    }

    private fun isAllowedTag(tag: String): Boolean {
        return ALLOWED_TAG_PREFIXES.any { prefix ->
            tag.equals(prefix, ignoreCase = true) || tag.startsWith(prefix, ignoreCase = true)
        }
    }

    private fun isDeniedTag(tag: String): Boolean {
        return DENIED_TAG_PREFIXES.any { prefix ->
            tag.equals(prefix, ignoreCase = true) || tag.startsWith(prefix, ignoreCase = true)
        }
    }

    /**
     * Filters process logcat lines to retain Nightzuku/Shizuku, IPC, Rust native, and crash
     * diagnostics while stripping Android OS, GPU/HWUI, input, ART GC, and OEM framework noise.
     */
    @JvmStatic
    fun filterProcessLogcat(
        rawLines: List<String>,
        maxLines: Int = DEFAULT_FILTERED_LOGCAT_LINES
    ): String {
        if (rawLines.isEmpty() || maxLines <= 0) return ""
        val kept = ArrayList<Pair<String, String>>() // (dedupKey, fullLine)
        var lastKeptWasCrashOrException = false

        for (raw in rawLines) {
            val line = raw.trimEnd()
            if (line.isBlank() || line.startsWith("--------- beginning of")) {
                continue
            }

            val match = LOGCAT_TIME_REGEX.matchEntire(line) ?: LOGCAT_THREADTIME_REGEX.matchEntire(line)
            if (match == null) {
                if (lastKeptWasCrashOrException && isStackContinuation(line)) {
                    kept.add(line to line)
                } else if (containsRelevantKeyword(line)) {
                    kept.add(line to line)
                    lastKeptWasCrashOrException = true
                } else {
                    lastKeptWasCrashOrException = false
                }
                continue
            }

            val level = match.groupValues[1][0]
            val tag = match.groupValues[2].trim()
            val message = match.groupValues[3]
            val hasKeyword = containsRelevantKeyword(message)

            if (lastKeptWasCrashOrException && isStackContinuation(message)) {
                kept.add("$level/$tag:$message" to line)
                continue
            }

            if (tag.equals("art", ignoreCase = true) || tag.equals("zygote", ignoreCase = true) || tag.equals("zygote64", ignoreCase = true)) {
                val isArtNoise = ART_NOISE_PATTERNS.any { message.contains(it, ignoreCase = true) }
                if (isArtNoise && !hasKeyword) {
                    lastKeptWasCrashOrException = false
                    continue
                }
                if (level != 'E' && level != 'F' && level != 'A' && !hasKeyword) {
                    lastKeptWasCrashOrException = false
                    continue
                }
            }

            val isFatal = level == 'F' || level == 'A'
            val isError = level == 'E' || isFatal

            val keep = when {
                isAllowedTag(tag) -> {
                    // For Nightzuku/Shizuku/crash tags, keep W/E/F or any line with relevant info; drop noisy V/D unless relevant
                    level != 'V' && (level != 'D' || hasKeyword || tag.contains("Shizuku", true) || tag.contains("Night", true) || tag.contains("SmartLog", true))
                }
                isDeniedTag(tag) -> {
                    // Strictly drop OS/OEM/HWUI noise. Info/warning lines from denied tags are
                    // discarded even when they mention our package name (ImeTracker, ActivityThread,
                    // Choreographer, etc. routinely log `kerneldroid.nightzuku:...`), otherwise the
                    // deny list would never suppress anything. Only real errors/fatals survive.
                    isFatal || (isError && hasKeyword)
                }
                else -> {
                    // Unknown third-party or OS subsystem tag: keep only errors/fatals mentioning Nightzuku/Shizuku/crash signals
                    isError && hasKeyword
                }
            }

            if (keep) {
                kept.add("$level/$tag:$message" to line)
                lastKeptWasCrashOrException = isError ||
                    tag.equals("AndroidRuntime", ignoreCase = true) ||
                    tag.equals("System.err", ignoreCase = true) ||
                    tag.equals("DEBUG", ignoreCase = true)
            } else {
                lastKeptWasCrashOrException = false
            }
        }

        if (kept.isEmpty()) return ""

        // Collapse consecutive identical messages to avoid flooding GitHub issues
        val collapsed = ArrayList<String>(kept.size)
        var i = 0
        while (i < kept.size) {
            val (key, line) = kept[i]
            var count = 1
            while (i + count < kept.size && kept[i + count].first == key) {
                count++
            }
            if (count > 1) {
                collapsed.add("$line [x$count]")
            } else {
                collapsed.add(line)
            }
            i += count
        }

        return collapsed.takeLast(maxLines).joinToString("\n")
    }

    /**
     * Formats one or multiple [SmartLogSnapshot]s into a unified human- and machine-readable
     * report separated by visual symbols and snapshot timestamps for GitHub Issues / PRs.
     */
    @JvmStatic
    fun formatMergedReport(
        headerDiagnostics: String,
        snapshots: List<SmartLogSnapshot>,
        qprCompatAudit: String? = null,
        logcatTail: String? = null
    ): String {
        val sb = StringBuilder(2048)
        val nowFormatted = try {
            SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS Z", Locale.US).format(Date())
        } catch (_: Throwable) {
            System.currentTimeMillis().toString()
        }

        sb.appendLine("Generated: $nowFormatted")
        sb.appendLine()
        sb.appendLine("ENVIRONMENT")
        sb.appendLine(headerDiagnostics.trim())

        if (!qprCompatAudit.isNullOrBlank()) {
            sb.appendLine()
            sb.appendLine("HIDDEN API COMPAT")
            sb.appendLine(qprCompatAudit.trim())
        }

        if (snapshots.isNotEmpty()) {
            sb.appendLine()
            sb.appendLine("SNAPSHOTS (${snapshots.size})")
            snapshots.forEachIndexed { index, snap ->
                if (index > 0) sb.appendLine()
                val repeatBadge = if (snap.occurrences > 1) " (x${snap.occurrences})" else ""
                sb.appendLine("[${index + 1}/${snapshots.size}] ${snap.formattedTimestamp()}$repeatBadge")
                sb.appendLine("${snap.source} | ${snap.category} | ${snap.severity} | ${snap.id}")
                sb.appendLine("Summary: ${snap.summary}")
                sb.appendLine(snap.details.ifBlank { "(no additional stack/details)" })
            }
        }

        if (!logcatTail.isNullOrBlank()) {
            sb.appendLine()
            sb.appendLine("LOGCAT TAIL")
            sb.appendLine(logcatTail.trim())
        }

        return sb.toString().trim()
    }
}
