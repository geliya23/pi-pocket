package io.github.geliya23.pipocket

import android.app.Activity
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.os.Build
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.*
import okhttp3.*
import java.io.File
import java.io.IOException
import java.security.MessageDigest

 data class UpdateState(val message: String = "尚未检查更新", val checking: Boolean = false, val downloading: Boolean = false, val progress: Int = 0, val available: String? = null, val ready: Boolean = false)
class UpdateManager(private val context: Context, private val client: OkHttpClient, private val scope: CoroutineScope) {
    private val mutable = MutableStateFlow(UpdateState())
    val state = mutable.asStateFlow()
    var serverVersion = ""
    var piVersion = ""
    private val prefs = context.getSharedPreferences("release-check", Context.MODE_PRIVATE)
    private val cache = File(context.cacheDir, "latest-release.json")
    private val partial = File(context.cacheDir, "release.partial")
    private val apk = File(context.cacheDir, "verified-release.apk")
    private var manifest: ReleaseManifest? = null
    private var asset: ReleaseAsset? = null
    private var download: Job? = null
    @Volatile private var activeCall: Call? = null
    @Suppress("DEPRECATION")
    private fun installed(): PackageInfo = context.packageManager.getPackageInfo(context.packageName, if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES else PackageManager.GET_SIGNATURES)
    private fun code(info: PackageInfo): Long = if (Build.VERSION.SDK_INT >= 28) info.longVersionCode else @Suppress("DEPRECATION") info.versionCode.toLong()
    @Suppress("DEPRECATION")
    private fun certs(info: PackageInfo): Set<String> = (if (Build.VERSION.SDK_INT >= 28) info.signingInfo?.apkContentsSigners else info.signatures)?.map { ReleaseVerifier.sha256(it.toByteArray()) }?.toSet().orEmpty()
    /** Converts internal validation/network errors into safe, user-facing Chinese text.
     * Raw exception messages are intentionally never shown: they may contain URLs,
     * response bodies, or other implementation details that are not suitable for UI.
     */
    private fun friendlyError(e: Throwable): String {
        val detail = e.message.orEmpty().lowercase()
        return when {
            "rate limit" in detail || "http 429" in detail || "http 403" in detail -> "GitHub 暂时限制了请求，请稍后再试。"
            "no published stable release" in detail || "http 404" in detail -> "暂时没有可用的稳定版本。"
            "signature verification" in detail -> "发布清单签名校验失败，已拒绝此次更新。"
            "untrusted" in detail || "redirect" in detail || "manifest" in detail || "asset" in detail || "certificate" in detail || "hash" in detail || "apk content size" in detail || "cached apk" in detail -> "更新来源校验失败，已拒绝此次更新。"
            "incompatible protocol" in detail || "newer server" in detail || "newer android sdk" in detail -> "当前设备或服务端版本不满足更新要求。"
            "connect to server" in detail -> "请先连接服务端，完成兼容性检查后再更新。"
            "allow pi pocket to install unknown apps" in detail -> "请在系统设置中允许 Pi Pocket 安装未知来源应用，然后再试。"
            "storage" in detail -> "设备存储空间不足，请清理空间后再试。"
            "http" in detail || "github" in detail || "download" in detail || "network" in detail -> "网络连接失败，请检查网络后再试。"
            else -> "更新操作失败，请稍后再试。"
        }
    }
    private fun fail(e: Throwable) { mutable.value = mutable.value.copy(checking = false, downloading = false, message = friendlyError(e)) }
    fun check(manual: Boolean = true) {
        if (state.value.checking || state.value.downloading) return
        if (!manual && System.currentTimeMillis() - prefs.getLong("checked", 0) < 30 * 60 * 1000) return
        scope.launch {
            mutable.value = state.value.copy(checking = true, message = "正在检查并验证 GitHub 稳定版本…")
            try {
                withContext(Dispatchers.IO) {
                    val builder = Request.Builder().url("https://api.github.com/repos/${ReleaseVerifier.REPOSITORY}/releases/latest").header("Accept", "application/vnd.github+json").header("User-Agent", "Pi-Pocket/${BuildConfig.VERSION_NAME}")
                    if (cache.isFile && cache.length() <= 1024 * 1024) prefs.getString("etag", null)?.let { builder.header("If-None-Match", it) }
                    val raw = client.newCall(builder.build()).execute().use { response ->
                        when {
                            response.code == 304 && cache.isFile && cache.length() <= 1024 * 1024 -> cache.readBytes()
                            response.isSuccessful -> PocketApi.readBounded(response, 1024 * 1024).also { bytes -> cache.writeBytes(bytes); prefs.edit().putString("etag", response.header("ETag")).apply() }
                            response.code == 403 || response.code == 429 -> throw IOException("GitHub rate limit; try again later")
                            response.code == 404 -> throw IOException("No published stable release yet")
                            else -> throw IOException("GitHub check failed (HTTP ${response.code})")
                        }
                    }
                    val release = parseObject(raw.toString(Charsets.UTF_8))
                    require(!release.flag("draft") && !release.flag("prerelease")) { "Stable releases only" }
                    val version = release.text("tag_name").removePrefix("v")
                    Versions.compare(version, "0.0.0")
                    val assets = release.array("assets").mapNotNull { it as? JsonObject }
                    fun url(name: String): String {
                        val a = assets.single { it.text("name") == name }
                        val expected = ReleaseVerifier.artifactUrl(version, name)
                        require(a.text("browser_download_url") == expected) { "Untrusted release asset URL" }
                        return expected
                    }
                    val bytes = fetch(url("release-manifest.json"), 256 * 1024)
                    val sig = fetch(url("release-manifest.sig"), 1024)
                    val pem = context.resources.openRawResource(R.raw.release_public_key).bufferedReader().use { it.readText() }
                    require(ReleaseVerifier.signature(bytes, sig, pem)) { "Release signature verification failed" }
                    val parsed = wireJson.decodeFromString<ReleaseManifest>(bytes.toString(Charsets.UTF_8))
                    require(parsed.version == version) { "Release tag/manifest mismatch" }
                    val current = installed()
                    require(parsed.versionCode > 0) { "Invalid version code" }
                    if (parsed.versionCode <= code(current)) {
                        manifest = null; asset = null
                        mutable.value = UpdateState(message = "已是最新版本（${BuildConfig.VERSION_NAME}）")
                    } else {
                        val installedCert = certs(current).singleOrNull() ?: error("Ambiguous installed signing certificate")
                        val verifiedAsset = ReleaseVerifier.validate(parsed, code(current), Build.VERSION.SDK_INT, installedCert, serverVersion, piVersion)
                        manifest = parsed; asset = verifiedAsset
                        mutable.value = UpdateState(message = "发现新版本 ${parsed.version}，发布签名已验证", available = parsed.version)
                    }
                    prefs.edit().putLong("checked", System.currentTimeMillis()).apply()
                }
            } catch (e: CancellationException) { throw e } catch (e: Exception) {
                // A partial/corrupt cache must not trap future checks behind repeated 304s.
                prefs.edit().remove("etag").apply()
                fail(e)
            }
            finally { mutable.value = state.value.copy(checking = false); activeCall = null }
        }
    }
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
                    if (!response.isSuccessful) throw IOException("Release download failed (HTTP ${response.code})")
                    return block(response)
                }
            }
        }
        error("Too many release redirects")
    }
    fun download() {
        val m = manifest ?: return
        val a = asset ?: return
        if (download?.isActive == true || state.value.checking) return
        download = scope.launch {
            mutable.value = state.value.copy(downloading = true, ready = false, progress = 0, message = "正在下载 ${m.version}，完成后将校验安装包…")
            try {
                withContext(Dispatchers.IO) {
                    follow(a.url) { response ->
                        val body = response.body ?: error("Missing APK body")
                        require(body.contentLength() == -1L || body.contentLength() == a.size) { "APK content size mismatch" }
                        val digest = MessageDigest.getInstance("SHA-256")
                        var size = 0L
                        body.byteStream().use { input -> partial.outputStream().use { out ->
                            val buffer = ByteArray(64 * 1024)
                            while (true) {
                                ensureActive()
                                val n = input.read(buffer); if (n < 0) break
                                size += n; require(size <= a.size) { "APK exceeds signed size" }
                                out.write(buffer, 0, n); digest.update(buffer, 0, n)
                                mutable.value = state.value.copy(progress = (size * 100 / a.size).toInt())
                            }
                        } }
                        require(size == a.size) { "Truncated APK" }
                        val actual = digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
                        require(actual == a.sha256) { "APK hash verification failed" }
                    }
                    verifyApk(partial, m)
                    check(partial.renameTo(apk)) { "Cannot store verified APK" }
                }
                mutable.value = state.value.copy(downloading = false, ready = true, progress = 100, message = "安装包校验通过，请确认后安装。")
            } catch (e: CancellationException) { mutable.value = state.value.copy(downloading = false, ready = false, message = "已取消下载"); throw e }
            catch (e: Exception) { fail(e) }
            finally { withContext(NonCancellable + Dispatchers.IO) { partial.delete() }; activeCall = null }
        }
    }
    @Suppress("DEPRECATION")
    private fun verifyApk(file: File, m: ReleaseManifest) {
        val info = context.packageManager.getPackageArchiveInfo(file.absolutePath, if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES else PackageManager.GET_SIGNATURES) ?: error("Invalid APK archive")
        val current = installed()
        ReleaseVerifier.verifyArchive(info.packageName, code(info), info.versionName, info.applicationInfo?.minSdkVersion ?: Int.MAX_VALUE, code(current), Build.VERSION.SDK_INT, certs(info), certs(current), m)
    }
    fun cancelDownload() { if (download?.isActive == true) { download?.cancel(); activeCall?.cancel() } }
    fun install(activity: Activity) {
        val m = manifest ?: return
        if (!state.value.ready) return
        scope.launch {
            var sessionId: Int? = null
            try {
                withContext(Dispatchers.IO) {
                    require(context.packageManager.canRequestPackageInstalls()) { "Allow Pi Pocket to install unknown apps, then tap Install again" }
                    verifyApk(apk, m)
                    val digest = MessageDigest.getInstance("SHA-256")
                    apk.inputStream().use { input -> val buffer = ByteArray(64 * 1024); while (true) { val n = input.read(buffer); if (n < 0) break; digest.update(buffer, 0, n) } }
                    val hash = digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
                    require(apk.length() == asset?.size && hash == asset?.sha256) { "Cached APK changed" }
                    val installer = context.packageManager.packageInstaller
                    val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
                        setAppPackageName(ReleaseVerifier.PACKAGE); setSize(apk.length())
                        if (Build.VERSION.SDK_INT >= 31) setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_REQUIRED)
                    }
                    val id = installer.createSession(params); sessionId = id
                    installer.openSession(id).use { session ->
                        session.openWrite("base.apk", 0, apk.length()).use { out -> apk.inputStream().use { it.copyTo(out) }; session.fsync(out) }
                        val callback = Intent(context, InstallResultActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        val flags = PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
                        session.commit(PendingIntent.getActivity(context, id, callback, flags).intentSender)
                    }
                    sessionId = null
                }
                mutable.value = state.value.copy(message = "已交给 Android 安装程序，请按系统提示确认安装。")
            } catch (e: Exception) { sessionId?.let { context.packageManager.packageInstaller.abandonSession(it) }; fail(e) }
        }
    }
    fun close() { cancelDownload() }
}
