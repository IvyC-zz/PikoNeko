/* fork:Telegram 挂载只使用绑定到配置和频道的网关操作。 */
package dev.piko.fork.telegram

import java.net.URI

/** 每个操作均显式传递挂载身份，不存在进程级「当前网关」。 */
interface TelegramGateway {
    /** 按指定游标读取至多 limit 个子项，不隐式翻页。 */
    suspend fun children(profileId: String, channelId: String, nodeId: String, cursor: String?, limit: Int): TelegramPage
    /** 直接读取节点元数据；节点不存在时返回 null。 */
    suspend fun stat(profileId: String, channelId: String, nodeId: String): TelegramEntry?
    /** 为一个媒体签发新的短期只读内容票据。 */
    suspend fun playbackUrl(profileId: String, channelId: String, mediaId: String): String
    /** 读取文件前缀，同时返回文件长度供上层判断是否截断。 */
    suspend fun readBytes(profileId: String, channelId: String, mediaId: String, maxBytes: Int): Pair<ByteArray, Long>
}

/** 游标只标识同一目录的下一页，不标识文件。 */
data class TelegramPage(val items: List<TelegramEntry>, val nextCursor: String? = null)

/** 节点 id 在频道内唯一、稳定；thumbnailUrl 只能来自客户端已校验的缩略图票据。 */
data class TelegramEntry(
    val id: String,
    val name: String,
    val directory: Boolean,
    val size: Long? = null,
    val mimeType: String? = null,
    val thumbnailUrl: String? = null,
)

/** 旧版单频道挂载仍归 Telegram 分流，但必须重新绑定，不能隐式采用最近配置。 */
object TelegramMountKey {
    private const val PREFIX = "tg://telegram/"
    private val profile = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
    private val channel = Regex("-?[0-9]{1,20}")

    data class Binding(val profileId: String, val channelId: String)

    /** 生成可持久化的绑定根，拒绝将配置凭据放入 URI。 */
    fun rootOf(profileId: String, channelId: String): String {
        require(profile.matches(profileId) && channel.matches(channelId)) { "无效的 Telegram 挂载身份" }
        return "$PREFIX$profileId/$channelId"
    }

    /** 包括未绑定的旧格式，以免错误回退到设备文件系统。 */
    fun isTelegram(root: String): Boolean = root.startsWith(PREFIX)

    /** 只解析同时携带配置与频道身份的新根。 */
    fun bindingOf(root: String): Binding? {
        if (!isTelegram(root)) return null
        val parts = root.removePrefix(PREFIX).split('/')
        if (parts.size != 2 || !profile.matches(parts[0]) || !channel.matches(parts[1])) return null
        return Binding(parts[0], parts[1])
    }
}

/** 本机播放路径判定不能放行普通远程地址或旧版带长期令牌的链接。 */
object TelegramStreamUrl {
    private val baseSegment = Regex("[A-Za-z0-9_~-][A-Za-z0-9._~-]*")
    private val content = Regex("/api/v1/channels/-?[0-9]{1,20}/media/[A-Za-z0-9._*%~-]+/content")
    private val ticket = Regex("ticket=[A-Za-z0-9_-]{16,512}")

    /** 识别播放器可接收的内容票据格式；发票时网关客户端另行核对来源、范围与有效期。 */
    fun isStreamUrl(path: String?): Boolean {
        if (path == null || path.length > 8192) return false
        val uri = runCatching { URI(path) }.getOrNull() ?: return false
        if (uri.scheme != "https" || uri.host == null || uri.rawUserInfo != null || uri.rawFragment != null) return false
        if (uri.port != -1 && uri.port !in 1..65535 || !ticket.matches(uri.rawQuery.orEmpty())) return false
        val raw = uri.rawPath.orEmpty()
        val start = raw.lastIndexOf("/api/v1/channels/")
        if (start < 0 || !content.matches(raw.substring(start))) return false
        return start == 0 || raw.substring(1, start).split('/').all(baseSegment::matches)
    }
}
