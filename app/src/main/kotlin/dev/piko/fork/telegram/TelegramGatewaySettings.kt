/* fork:Telegram 设备专属凭据；配置不进日志、普通偏好或 Android 备份。 */
package dev.piko.fork.telegram

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.File
import java.security.KeyStore
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** 避免 data class 的 toString 意外输出长期令牌。 */
@Serializable
class TelegramGatewayConfig(val baseUrl: String, val token: String)

@Serializable
internal class TelegramProfile(val channelId: String, val config: TelegramGatewayConfig)

/** 每个挂载独立保存不可变的加密配置；密钥仅由 Android Keystore 持有。 */
class TelegramGatewaySettings(context: Context) {
    private val app = context.applicationContext
    // Android 同时删除偏好及其 .bak；不读取旧令牌，无法确认归属的旧挂载不迁移。
    private val legacyCleared = synchronized(lock) { app.deleteSharedPreferences("piko_fork_telegram") }
    internal val profiles: TelegramProfiles = object : TelegramProfiles {
        /** 写入新槽位后才发布对应的随机标识。 */
        override fun create(profile: TelegramProfile): String = synchronized(lock) {
            val id = UUID.randomUUID().toString()
            val file = slot(id)
            val cipher = Cipher.getInstance(TRANSFORM).apply {
                init(Cipher.ENCRYPT_MODE, key(create = true)) // Keystore generates a fresh IV.
                updateAAD(id.toByteArray())
            }
            val bytes = Json.encodeToString(TelegramProfile.serializer(), profile).encodeToByteArray()
            try {
                val sealed = cipher.doFinal(bytes)
                check(cipher.iv.size == IV_BYTES && file.createNewFile())
                // A torn write cannot authenticate; no root is returned until persistence succeeds.
                file.outputStream().use { it.write(cipher.iv); it.write(sealed); it.fd.sync() }
            } finally {
                bytes.fill(0)
            }
            id
        }

        /** 槽位标识也作为 GCM 关联数据，不能互换密文。 */
        override fun get(profileId: String): TelegramProfile = try {
            synchronized(lock) {
                val file = slot(profileId)
                require(file.length() in (IV_BYTES + 16L)..32768L)
                val sealed = file.readBytes()
                val cipher = Cipher.getInstance(TRANSFORM).apply {
                    init(Cipher.DECRYPT_MODE, key(create = false), GCMParameterSpec(128, sealed, 0, IV_BYTES))
                    updateAAD(profileId.toByteArray())
                }
                val clear = cipher.doFinal(sealed, IV_BYTES, sealed.size - IV_BYTES)
                try { Json.decodeFromString(TelegramProfile.serializer(), clear.decodeToString()) }
                finally { clear.fill(0) }
            }
        } catch (_: Exception) {
            throw TelegramGatewayException("Telegram 挂载凭据不可用，请重新挂载")
        }
    }

    private fun slot(id: String): File {
        if (!legacyCleared) throw TelegramGatewayException("无法清理旧凭据，请检查存储后重新挂载")
        require(UUID.fromString(id).toString() == id)
        return File(app.noBackupFilesDir, "telegram-profile-$id")
    }

    private fun key(create: Boolean): SecretKey {
        val store = KeyStore.getInstance(KEYSTORE).apply { load(null) }
        (store.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        check(create)
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE).apply {
            init(KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256).build())
        }.generateKey()
    }

    private companion object {
        val lock = Any()
        const val KEYSTORE = "AndroidKeyStore"
        const val ALIAS = "dev.piko.fork.telegram.profiles.v1"
        const val TRANSFORM = "AES/GCM/NoPadding"
        const val IV_BYTES = 12
    }
}

internal interface TelegramProfiles {
    /** 仅创建新槽位，不提供覆盖现有凭据的操作。 */
    fun create(profile: TelegramProfile): String
    /** 解密并验证指定槽位，缺失或失效则要求重新挂载。 */
    fun get(profileId: String): TelegramProfile
}
