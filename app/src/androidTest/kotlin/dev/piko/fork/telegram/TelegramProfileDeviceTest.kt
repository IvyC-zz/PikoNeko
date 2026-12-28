/* fork:在 Android 测试应用上验证真实 Keystore；只读写本用例创建的随机槽位。 */
package dev.piko.fork.telegram

import androidx.test.core.app.ApplicationProvider
import android.content.Context
import java.io.File
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Test

/** JVM 的内存配置替身不能验证密文和设备密钥，因此单独保留设备用例。 */
class TelegramProfileDeviceTest {
    /** 重新创建设置对象仍可读取，而调换两个槽位的密文必须失败。 */
    @Test fun encryptedProfilesSurviveReopenAndRejectSwaps() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val store = TelegramGatewaySettings(context).profiles
        val secret = UUID.randomUUID().toString()
        val profile = TelegramProfile("-10001", TelegramGatewayConfig("https://gateway.test", secret))
        val first = store.create(profile)
        val file = File(context.noBackupFilesDir, "telegram-profile-$first")
        try {
            val reopened = TelegramGatewaySettings(context).profiles
            assertEquals(secret, reopened.get(first).config.token)
            val sealed = file.readBytes()
            assertFalse(sealed.toString(Charsets.ISO_8859_1).contains(secret))
            val second = reopened.create(profile)
            val other = File(context.noBackupFilesDir, "telegram-profile-$second")
            try {
                other.writeBytes(sealed)
                assertThrows(TelegramGatewayException::class.java) { reopened.get(second) }
            } finally {
                other.delete()
            }
        } finally {
            file.delete()
        }
    }
}
