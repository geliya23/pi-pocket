package io.github.geliya23.pipocket

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.net.URI
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlinx.serialization.json.*

 data class ConnectionConfig(val host: String = "https://pi-pocket.finchina.qzz.io", val token: String = "", val adminToken: String = "")
class SecureSettings(context: Context) {
    private val prefs = context.getSharedPreferences("connection-v1", Context.MODE_PRIVATE)
    private fun key(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey("pi-pocket-connection", null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder("pi-pocket-connection", KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT).setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
        }.generateKey()
    }
    fun load(): ConnectionConfig = loadBundle().config

    /** Loads the current encrypted envelope. Historical formats are deliberately not migrated. */
    fun loadBundle(): LoadedSettings {
        val encrypted = prefs.getString("encrypted", null) ?: return LoadedSettings(ConnectionConfig())
        val parts = encrypted.split(':')
        require(parts.size == 2) { "保存的连接配置损坏，请重新输入" }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, Base64.decode(parts[0], Base64.NO_WRAP)))
        val json = parseObject(String(cipher.doFinal(Base64.decode(parts[1], Base64.NO_WRAP)), Charsets.UTF_8))
        val config = normalize(ConnectionConfig(json.text("host"), json.text("token"), json.text("adminToken")))
        return LoadedSettings(config, readSession(json.obj("activeSession")),
            json.array("drafts").mapNotNull { (it as? JsonObject)?.let(::readSession) })
    }

    private fun readSession(json: JsonObject): PersistedSession = PersistedSession(
        projectId = json.text("projectId"), sessionId = json.text("sessionId"),
        draftText = json.text("draftText").take(256 * 1024),
        draftType = json.text("draftType").takeIf { it in SendPolicy.types } ?: "prompt",
        draftAttachments = json.array("draftAttachments").mapNotNull { item ->
            (item as? JsonObject)?.let { PendingImage(it.text("id"), it.long("size")) }
                ?.takeIf { it.id.length in 1..128 && it.size >= 0 }
        }.take(4).let { images -> if (runCatching { AttachmentBudget.validate(images.map { it.size }) }.isSuccess) images else emptyList() },
        outbox = json.obj("outbox").takeIf { it.isNotEmpty() }?.let { value ->
            OutboxEntry.from(PersistedOutbox(
                id = value.text("id"), type = value.text("type"), text = value.text("text"),
                attachmentIds = value.array("attachmentIds").mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.take(4),
                attachmentSizes = value.array("attachmentSizes").mapNotNull { (it as? JsonPrimitive)?.longOrNull }.take(4),
                status = value.text("status"), reason = value.text("reason"),
                draftType = value.text("draftType").ifBlank { "prompt" }
            ))?.persisted()
        }
    )

    private fun sessionJson(session: PersistedSession): JsonObject = buildJsonObject {
        put("projectId", session.projectId); put("sessionId", session.sessionId)
        put("draftText", session.draftText.take(256 * 1024)); put("draftType", session.draftType)
        put("draftAttachments", JsonArray(session.draftAttachments.take(4).map { image -> buildJsonObject { put("id", image.id); put("size", image.size) } }))
        session.outbox?.let { outbox -> put("outbox", buildJsonObject {
            put("id", outbox.id); put("type", outbox.type); put("text", outbox.text)
            put("attachmentIds", JsonArray(outbox.attachmentIds.take(4).map(::JsonPrimitive)))
            put("attachmentSizes", JsonArray(outbox.attachmentSizes.take(4).map(::JsonPrimitive)))
            put("status", outbox.status); put("reason", outbox.reason.take(240)); put("draftType", outbox.draftType)
        }) }
    }

    fun save(config: ConnectionConfig) = save(config, PersistedSession())

    /** Tokens, active session and all scoped drafts share one atomic encrypted envelope. */
    fun save(config: ConnectionConfig, session: PersistedSession, drafts: List<PersistedSession> = emptyList()) {
        val normalized = normalize(config)
        validateConfig(normalized)
        val json = buildJsonObject {
            put("host", normalized.host); put("token", normalized.token); put("adminToken", normalized.adminToken)
            put("activeSession", sessionJson(session))
            put("drafts", JsonArray(drafts.map(::sessionJson)))
        }.toString().toByteArray()
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key()) }
        val ciphertext = cipher.doFinal(json)
        check(prefs.edit().clear().putString("encrypted", Base64.encodeToString(cipher.iv, Base64.NO_WRAP) + ":" + Base64.encodeToString(ciphertext, Base64.NO_WRAP)).commit()) { "无法保存连接配置" }
    }

    fun clear() { prefs.edit().clear().apply() }
    companion object {
        fun normalize(config: ConnectionConfig): ConnectionConfig = config.copy(
            host = config.host.trim().trimEnd('/'),
            token = config.token.trim(),
            adminToken = config.adminToken.trim()
        )
        fun validateConfig(config: ConnectionConfig) {
            validateHost(config.host)
            require(config.token.isNotBlank() && config.token.all { it.code in 33..126 }) { "Connection token 必须非空且为可打印字符（不要包含 Bearer 前缀）" }
            require(config.adminToken.isBlank() || config.adminToken.all { it.code in 33..126 }) { "Admin token 必须为可打印字符" }
            require(config.adminToken.isBlank() || config.adminToken != config.token) { "Admin token 必须与 connection token 不同" }
        }
        fun validateHost(host: String) {
            val u = URI(host.trim())
            require(u.rawUserInfo == null && u.rawQuery == null && u.rawFragment == null && (u.path.isNullOrBlank() || u.path == "/")) { "Base URL 必须是 origin，不能包含路径、查询参数或凭据" }
            require(u.scheme == "https" || (u.scheme == "http" && u.host in setOf("localhost", "127.0.0.1", "[::1]", "::1"))) { "远程服务器必须使用 HTTPS；HTTP 仅允许 localhost 开发地址" }
            require(!u.host.isNullOrBlank()) { "Base URL 不能为空" }
        }
    }
}
