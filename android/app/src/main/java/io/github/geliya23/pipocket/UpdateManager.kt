package io.github.geliya23.pipocket

import android.app.Activity
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageInfo
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.serialization.json.*
import okhttp3.*
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.Base64

/** Owns work, not a View. Leaving the update page or opening Settings never cancels a download. */
class UpdateManager(context: Context, client: OkHttpClient, parentScope: CoroutineScope) {
    private val context = context.applicationContext
    private val client = client.newBuilder().followRedirects(false).followSslRedirects(false).build()
    private val owner = SupervisorJob(parentScope.coroutineContext[Job])
    private val scope = CoroutineScope(parentScope.coroutineContext + owner)
    private val mutable = MutableStateFlow(UpdateState())
    val state = mutable.asStateFlow()
    private val gate = UpdateOperationGate()
    private val prefs = this.context.getSharedPreferences("update-v2", Context.MODE_PRIVATE)
    // Internal durable storage, not cacheDir: a cache eviction must not force a second download.
    private val directory = File(this.context.filesDir, "updates-v2")
    private val partial = File(directory, "release.partial")
    private val apk = File(directory, "verified-release.apk")
    @Volatile private var manifest: ReleaseManifest? = null
    @Volatile private var asset: ReleaseAsset? = null
    @Volatile private var downloadJob: Job? = null
    @Volatile private var activeCall: Call? = null
    @Volatile private var closed = false
    @Volatile private var permissionOpening = false
    private val resultPrefs = InstallResults.preferences(this.context)
    private val resultListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == "status") scope.launch(Dispatchers.Main) { resume() }
    }
    var serverVersion: String = ""
        set(value) { field = value; if (state.value.phase == UpdatePhase.WAITING_CONNECTION) resume() }
    var piVersion: String = ""
        set(value) { field = value; if (state.value.phase == UpdatePhase.WAITING_CONNECTION) resume() }

    init { resultPrefs.registerOnSharedPreferenceChangeListener(resultListener); resume() }

    @Suppress("DEPRECATION")
    private fun installed(): PackageInfo = context.packageManager.getPackageInfo(context.packageName, if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES else PackageManager.GET_SIGNATURES)
    private fun code(info: PackageInfo): Long = if (Build.VERSION.SDK_INT >= 28) info.longVersionCode else @Suppress("DEPRECATION") info.versionCode.toLong()
    @Suppress("DEPRECATION")
    private fun certs(info: PackageInfo): Set<String> = (if (Build.VERSION.SDK_INT >= 28) info.signingInfo?.apkContentsSigners else info.signatures)?.map { ReleaseVerifier.sha256(it.toByteArray()) }?.toSet().orEmpty()
    private class ConnectionRequired : IOException()

    /** Never display raw exceptions, URLs, response bodies or installer EXTRA_STATUS_MESSAGE. */
    private fun friendlyError(e: Throwable): String {
        if (e is ConnectionRequired) return "请先连接服务端，验证服务端和 Pi 的版本后再继续。"
        val detail = e.message.orEmpty().lowercase()
        return when {
            "rate limit" in detail || "http 429" in detail || "http 403" in detail -> "GitHub 暂时限制了请求，请稍后重试。"
            "http 404" in detail -> "暂时没有可用的稳定版本，请稍后检查。"
            "signature verification" in detail -> "发布清单签名校验失败，已拒绝此次更新。"
            "incompatible protocol" in detail || "newer server" in detail || "newer android sdk" in detail -> "当前设备、服务端或 Pi 的版本不满足更新要求。"
            "space" in detail || "storage" in detail || "enospc" in detail -> "设备存储空间不足，请清理空间后重试。"
            e is java.net.SocketTimeoutException -> "网络请求超时，请检查网络后重试。"
            "http" in detail || "network" in detail || e is java.net.UnknownHostException || e is java.net.ConnectException -> "网络连接失败，请检查网络后重试。"
            e is IllegalArgumentException || e is IllegalStateException -> "更新完整性或来源校验失败，已拒绝此次操作。请重新检查更新。"
            else -> "更新操作未完成，请重试；如多次失败，请重新检查更新。"
        }
    }

    private fun run(operation: UpdateOperation, message: String, retry: UpdateAction, block: suspend () -> Unit): Job? {
        if (closed || !gate.acquire(operation)) return null
        val next = UpdateTransitions.begin(state.value, operation)
        if (next == null) { gate.release(); return null }
        mutable.value = next.copy(message = message)
        return scope.launch(Dispatchers.IO) {
            try { block() }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                mutable.update {
                    if (e is ConnectionRequired) it.copy(phase = UpdatePhase.WAITING_CONNECTION, message = friendlyError(e))
                    else UpdateTransitions.failure(it, friendlyError(e), retry)
                }
            } finally {
                activeCall = null
                gate.release()
                // A callback may have arrived while commit/recovery held the gate.
                if (!closed && state.value.phase in setOf(UpdatePhase.INSTALLING, UpdatePhase.AWAITING_CONFIRMATION)) reconcileInstall()
                if (!closed && state.value.phase == UpdatePhase.WAITING_CONNECTION && serverVersion.isNotBlank() && piVersion.isNotBlank()) resume()
            }
        }
    }

    fun check(manual: Boolean = true) {
        if (!manual && (state.value.phase != UpdatePhase.IDLE || System.currentTimeMillis() - prefs.getLong("checked", 0) < 30 * 60 * 1000)) return
        run(UpdateOperation.CHECK, "正在检查 GitHub 稳定版本并验证发布签名…", UpdateAction.CHECK) {
            val request = Request.Builder().url("https://api.github.com/repos/${ReleaseVerifier.REPOSITORY}/releases/latest")
                .header("Accept", "application/vnd.github+json").header("User-Agent", "Pi-Pocket/${BuildConfig.VERSION_NAME}").build()
            val call = client.newCall(request); activeCall = call
            val raw = call.execute().use { response ->
                if (!response.isSuccessful) throw IOException("GitHub check HTTP ${response.code}")
                PocketApi.readBounded(response, 1024 * 1024)
            }
            val release = parseObject(raw.toString(Charsets.UTF_8))
            require(!release.flag("draft") && !release.flag("prerelease")) { "Stable releases only" }
            val version = release.text("tag_name").removePrefix("v")
            Versions.compare(version, "0.0.0")
            val assets = release.array("assets").mapNotNull { it as? JsonObject }
            fun url(name: String): String {
                val expected = ReleaseVerifier.artifactUrl(version, name)
                require(assets.single { it.text("name") == name }.text("browser_download_url") == expected) { "Untrusted release asset URL" }
                return expected
            }
            val bytes = fetch(url("release-manifest.json"), 256 * 1024)
            val signature = fetch(url("release-manifest.sig"), 1024)
            val m = signedManifest(bytes, signature)
            require(m.version == version) { "Release tag/manifest mismatch" }
            if (m.versionCode <= code(installed())) {
                manifest = null; asset = null
                mutable.value = UpdateState(UpdatePhase.CURRENT, "已是最新版本（${BuildConfig.VERSION_NAME}）。", lastInstallResult = lastResult())
            } else {
                // Persist original signed bytes, never a trusted deserialized 'ready' flag.
                // Compatibility may need a server connection after process recreation.
                check(prefs.edit().putString("manifest", Base64.getEncoder().encodeToString(bytes))
                    .putString("signature", Base64.getEncoder().encodeToString(signature))
                    .putString("notes", release.text("body").take(20000)).commit()) { "Cannot persist release manifest" }
                val a = validate(m)
                manifest = m; asset = a
                mutable.value = candidateState(m, a)
                if (apk.isFile) {
                    // Same-version cached APK can be reused, but only after a full verification.
                    try { verifyFile(apk, m, a); ready() }
                    catch (e: CancellationException) { throw e }
                    catch (_: Exception) { apk.delete() }
                }
            }
            prefs.edit().putLong("checked", System.currentTimeMillis()).apply()
        }
    }

    private fun signedManifest(bytes: ByteArray, signature: ByteArray): ReleaseManifest {
        require(bytes.size <= 256 * 1024 && signature.size <= 1024) { "Invalid manifest size" }
        val pem = context.resources.openRawResource(R.raw.release_public_key).bufferedReader().use { it.readText() }
        require(ReleaseVerifier.signature(bytes, signature, pem)) { "Release signature verification failed" }
        return wireJson.decodeFromString<ReleaseManifest>(bytes.toString(Charsets.UTF_8)).also {
            require(it.schemaVersion == 1 && it.channel == "stable" && it.repository == ReleaseVerifier.REPOSITORY && it.versionCode > 0) { "Untrusted manifest scope" }
            Versions.compare(it.version, "0.0.0")
        }
    }

    private fun loadManifest(): ReleaseManifest {
        val raw = prefs.getString("manifest", null) ?: error("Missing signed manifest")
        val sig = prefs.getString("signature", null) ?: error("Missing signature")
        require(raw.length <= 350000 && sig.length <= 1500) { "Invalid cached manifest" }
        return signedManifest(Base64.getDecoder().decode(raw), Base64.getDecoder().decode(sig))
    }
    private fun validate(m: ReleaseManifest): ReleaseAsset {
        if (serverVersion.isBlank() || piVersion.isBlank()) throw ConnectionRequired()
        val current = installed()
        val cert = certs(current).singleOrNull() ?: error("Ambiguous installed certificate")
        return ReleaseVerifier.validate(m, code(current), Build.VERSION.SDK_INT, cert, serverVersion, piVersion)
    }
    private fun candidateState(m: ReleaseManifest, a: ReleaseAsset) = UpdateState(
        phase = UpdatePhase.AVAILABLE, message = "发现新版本，发布签名与兼容性已验证。", available = m.version,
        releaseNotes = prefs.getString("notes", "").orEmpty().take(20000), publishedAt = m.publishedAt,
        totalBytes = a.size, lastInstallResult = lastResult()
    )
    private fun ready() { mutable.update { it.copy(phase = if (context.packageManager.canRequestPackageInstalls()) UpdatePhase.READY else UpdatePhase.PERMISSION_REQUIRED,
        downloadedBytes = it.totalBytes, message = "安装包已通过大小、SHA-256、应用身份、版本和签名证书校验。继续后由 Android 确认安装。") } }

    private fun fetch(url: String, max: Int): ByteArray = follow(url) { response -> PocketApi.readBounded(response, max) }
    private fun <T> follow(initial: String, block: (Response) -> T): T {
        var url = initial
        repeat(6) {
            require(ReleaseVerifier.allowedRedirect(url)) { "Untrusted release redirect" }
            val call = client.newCall(Request.Builder().url(url).header("User-Agent", "Pi-Pocket/${BuildConfig.VERSION_NAME}").build())
            activeCall = call
            call.execute().use { response ->
                if (response.code in setOf(301, 302, 303, 307, 308)) {
                    val location = response.header("Location") ?: error("Missing redirect location")
                    url = response.request.url.resolve(location)?.toString() ?: error("Invalid redirect")
                } else {
                    if (!response.isSuccessful) throw IOException("Release download HTTP ${response.code}")
                    return block(response)
                }
            }
        }
        error("Too many release redirects")
    }

    fun download() {
        downloadJob = run(UpdateOperation.DOWNLOAD, "正在下载；离开此页面不会停止下载。", UpdateAction.DOWNLOAD) {
            val m = loadManifest(); val a = validate(m)
            manifest = m; asset = a
            mutable.update { it.copy(downloadedBytes = 0, totalBytes = a.size) }
            try {
                check(directory.isDirectory || directory.mkdirs()) { "Cannot create update storage" }
                follow(a.url) { response ->
                    val body = response.body ?: error("Missing APK body")
                    require(body.contentLength() == -1L || body.contentLength() == a.size) { "APK content size mismatch" }
                    var size = 0L
                    body.byteStream().use { input -> partial.outputStream().use { out ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            if (!owner.isActive || Thread.currentThread().isInterrupted) throw CancellationException()
                            val n = input.read(buffer); if (n < 0) break
                            size += n; require(size <= a.size) { "APK exceeds signed size" }
                            out.write(buffer, 0, n)
                            mutable.update { it.copy(downloadedBytes = size) }
                        }
                        out.fd.sync()
                    } }
                    require(size == a.size) { "Truncated APK" }
                }
                currentCoroutineContext().ensureActive()
                mutable.update { it.copy(phase = UpdatePhase.VERIFYING, message = "下载完成，正在校验安装包…") }
                verifyFile(partial, m, a)
                check(partial.renameTo(apk)) { "Cannot store verified APK" }
                ready()
            } catch (e: CancellationException) {
                mutable.update { UpdateTransitions.failure(it, "下载已停止，可以重新下载。", UpdateAction.DOWNLOAD) }
                throw e
            } finally { partial.delete() }
        } ?: downloadJob
    }

    private suspend fun verifyFile(file: File, m: ReleaseManifest, a: ReleaseAsset) {
        require(file.isFile && file.length() == a.size) { "Cached APK size mismatch" }
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) { currentCoroutineContext().ensureActive(); val n = input.read(buffer); if (n < 0) break; digest.update(buffer, 0, n) }
        }
        require(digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) } == a.sha256) { "APK hash verification failed" }
        verifyApk(file, m)
    }
    @Suppress("DEPRECATION")
    private fun verifyApk(file: File, m: ReleaseManifest) {
        val info = context.packageManager.getPackageArchiveInfo(file.absolutePath, if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES else PackageManager.GET_SIGNATURES) ?: error("Invalid APK archive")
        val current = installed()
        ReleaseVerifier.verifyArchive(info.packageName, code(info), info.versionName, info.applicationInfo?.minSdkVersion ?: Int.MAX_VALUE, code(current), Build.VERSION.SDK_INT, certs(info), certs(current), m)
    }

    /** Only explicit cancellation; never call on page dismissal/backgrounding. */
    fun cancelDownload() { if (state.value.downloading) { downloadJob?.cancel(); activeCall?.cancel() } }

    fun primaryAction(activity: Activity) {
        when (state.value.action) {
            UpdateAction.CHECK -> check()
            UpdateAction.DOWNLOAD -> download()
            UpdateAction.INSTALL, UpdateAction.PERMISSION, UpdateAction.CONTINUE_INSTALL -> install(activity)
            UpdateAction.RECOVER, UpdateAction.REFRESH -> resume()
            UpdateAction.NONE -> Unit
        }
    }

    fun install(activity: Activity) {
        if (gate.isActive() || state.value.action !in setOf(UpdateAction.INSTALL, UpdateAction.PERMISSION, UpdateAction.CONTINUE_INSTALL)) return
        if (!context.packageManager.canRequestPackageInstalls()) {
            mutable.update { it.copy(phase = UpdatePhase.PERMISSION_REQUIRED, message = "请在系统设置中允许 Pi Pocket 安装应用。已验证的安装包会保留；返回后点击继续安装。") }
            if (permissionOpening) return
            permissionOpening = true
            try { activity.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${context.packageName}"))) }
            catch (_: Exception) { permissionOpening = false; mutable.update { it.copy(message = "无法打开安装来源设置。请到系统设置 → 应用 → 特殊应用权限中允许 Pi Pocket 安装应用。") } }
            return
        }
        run(UpdateOperation.INSTALL, "正在重新验证安装包并准备 Android 安装程序…", UpdateAction.INSTALL) {
            // Restore original signed metadata and revalidate every check before any session writes.
            val m = loadManifest(); val a = validate(m)
            try { verifyFile(apk, m, a) }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                apk.delete()
                mutable.update { UpdateTransitions.failure(it, friendlyError(e), UpdateAction.DOWNLOAD) }
                return@run
            }
            val installer = context.packageManager.packageInstaller
            val previous = InstallResults.read(context)
            if (previous != null && previous.active) {
                if (previous.status != PackageInstaller.STATUS_PENDING_USER_ACTION) {
                    reconcileInstall(); return@run
                }
                // Explicit 'continue' after a lost/cancelled confirmation: abandon the old session,
                // then create a new one. Never commit a sealed session twice.
                runCatching { installer.abandonSession(previous.sessionId) }.getOrElse { throw IOException("Cannot replace installer session") }
                InstallResults.clear(context)
            }
            var id: Int? = null
            var committed = false
            try {
                val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
                    setAppPackageName(ReleaseVerifier.PACKAGE); setSize(a.size)
                    if (Build.VERSION.SDK_INT >= 31) setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_REQUIRED)
                }
                val sessionId = installer.createSession(params); id = sessionId
                val record = InstallResults.begin(context, sessionId, m.version, m.versionCode)
                installer.openSession(sessionId).use { session ->
                    session.openWrite("base.apk", 0, a.size).use { out -> apk.inputStream().use { it.copyTo(out) }; session.fsync(out) }
                    currentCoroutineContext().ensureActive()
                    // Persist before commit: if the process dies immediately afterwards, recovery
                    // consults the actual session instead of accidentally submitting another one.
                    InstallResults.submitted(context, record)
                    val callback = Intent(context, InstallResultActivity::class.java).apply {
                        data = Uri.parse("pipocket-update://install/${record.token}")
                        putExtra(PackageInstaller.EXTRA_SESSION_ID, sessionId)
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    val flags = PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
                    session.commit(PendingIntent.getActivity(context, sessionId, callback, flags).intentSender)
                    committed = true
                }
                reconcileInstall()
            } catch (e: Exception) {
                if (!committed) { id?.let { runCatching { installer.abandonSession(it) } }; InstallResults.preparationFailed(context) }
                throw e
            }
        }
    }

    /** Called by the full-screen page onResume, and by compatibility/result changes. No auto-install. */
    fun resume() {
        permissionOpening = false
        if (closed || gate.isActive()) return
        if (reconcileInstall()) return
        if (state.value.ready && manifest != null) { ready(); return }
        if (!prefs.contains("manifest")) return
        if (state.value.phase !in setOf(UpdatePhase.IDLE, UpdatePhase.WAITING_CONNECTION, UpdatePhase.FAILED, UpdatePhase.INSTALLING, UpdatePhase.AWAITING_CONFIRMATION)) return
        run(UpdateOperation.RECOVER, "正在验证本地更新记录与安装包…", UpdateAction.CHECK) {
            val m = loadManifest()
            if (m.versionCode <= code(installed())) {
                manifest = null; asset = null; apk.delete(); partial.delete()
                mutable.value = UpdateState(UpdatePhase.CURRENT, "当前已安装 ${installed().versionName}。", lastInstallResult = lastResult())
                return@run
            }
            val a = validate(m); manifest = m; asset = a
            partial.delete() // Interrupted, unverified bytes are never treated as a resumable APK.
            mutable.value = candidateState(m, a)
            if (apk.isFile) {
                mutable.update { it.copy(phase = UpdatePhase.VERIFYING, message = "正在重新校验已下载的安装包…") }
                try { verifyFile(apk, m, a); ready() }
                catch (e: CancellationException) { throw e }
                catch (e: Exception) { apk.delete(); mutable.update { UpdateTransitions.failure(it, "本地安装包已损坏或不再适用，请重新下载。", UpdateAction.DOWNLOAD) } }
            }
        }
    }

    private fun lastResult(): String? = InstallResults.read(context)?.let { InstallResults.message(it.status) }

    /** Returns true while the system owns a live session, or after a confirmed successful update. */
    private fun reconcileInstall(): Boolean {
        val result = InstallResults.read(context) ?: return false
        val text = InstallResults.message(result.status)
        if (code(installed()) >= result.versionCode) {
            InstallResults.completeIfNeeded(context, result)
            if (state.value.phase in setOf(UpdatePhase.IDLE, UpdatePhase.INSTALLING, UpdatePhase.AWAITING_CONFIRMATION, UpdatePhase.INSTALLED)) {
                mutable.update { it.copy(phase = UpdatePhase.INSTALLED, available = null, message = "Pi Pocket ${installed().versionName} 已安装。", lastInstallResult = "上次更新已完成。") }
                return true
            }
            mutable.update { it.copy(lastInstallResult = "上次更新已完成。") }
            return false
        }
        mutable.update { it.copy(lastInstallResult = text) }
        if (result.active) {
            val info = context.packageManager.packageInstaller.getSessionInfo(result.sessionId)
            if (info == null || !info.isSealed) {
                if (info != null) runCatching { context.packageManager.packageInstaller.abandonSession(result.sessionId) }
                InstallResults.interrupted(context, result)
                mutable.update { UpdateTransitions.failure(it, "上次安装未完成，安装包已保留，可重试安装。", UpdateAction.INSTALL) }
                return false
            }
            mutable.update { it.copy(phase = if (result.status == PackageInstaller.STATUS_PENDING_USER_ACTION) UpdatePhase.AWAITING_CONFIRMATION else UpdatePhase.INSTALLING,
                available = result.version, message = text) }
            return true
        }
        if (state.value.phase in setOf(UpdatePhase.INSTALLING, UpdatePhase.AWAITING_CONFIRMATION, UpdatePhase.IDLE)) {
            mutable.update { UpdateTransitions.failure(it, text, UpdateAction.INSTALL) }
        }
        return false
    }

    fun close() {
        closed = true
        resultPrefs.unregisterOnSharedPreferenceChangeListener(resultListener)
        activeCall?.cancel(); owner.cancel()
    }
}
