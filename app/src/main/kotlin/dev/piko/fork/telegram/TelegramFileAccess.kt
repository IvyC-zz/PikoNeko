/* fork:Telegram 只读文件访问；节点路径与分页定位均可跨进程还原。 */
package dev.piko.fork.telegram

import dev.piko.shared.data.LocalFileAccess
import dev.piko.shared.data.LocalLocation
import dev.piko.shared.data.LocalMount
import dev.piko.shared.i18n.tr
import io.github.nihildigit.pikpak.FileKind
import io.github.nihildigit.pikpak.FileStat
import kotlin.io.encoding.Base64

class TelegramFileAccess(private val gateway: TelegramGateway) : LocalFileAccess {
    /** 一次 list 恰好请求一页；下一页是同目录中的虚拟入口，而不是真实子项的祖先。 */
    override suspend fun list(mount: LocalMount, location: LocalLocation): List<FileStat> {
        val binding = mount.bindingFor(location)
        require(location.directory)
        val cursor = TelegramPath.cursor(location)
        val folder = if (cursor == null) location else requireNotNull(location.parent)
        val parentId = if (folder.segments.isEmpty()) binding.channelId else TelegramPath.node(folder)
        val page = gateway.children(binding.profileId, binding.channelId, parentId, cursor, PAGE_SIZE)
        require(page.items.size <= PAGE_SIZE && page.items.distinctBy { it.id }.size == page.items.size)
        return buildList {
            val playlistPageId = if (cursor != null) location.id else null
            page.items.forEach { add(it.toStat(folder, playlistPageId)) }
            page.nextCursor?.let { next ->
                require(next != cursor && next.isNotBlank() && next.length <= MAX_CURSOR)
                add(pageStat(folder.child(TelegramPath.pageSegment(next), true)))
            }
        }
    }

    /** 播放或外挂字幕每次打开都换新票据，不保存 URL 或根据历史显示名猜测媒体身份。 */
    override suspend fun playbackPath(mount: LocalMount, location: LocalLocation): String {
        val binding = mount.bindingFor(location)
        require(!location.directory)
        return gateway.playbackUrl(binding.profileId, binding.channelId, TelegramPath.node(location))
    }

    /** 按稳定 ID 重新取元数据（包括缩略图），无需枚举父目录或恢复缓存。 */
    override suspend fun probe(mount: LocalMount, location: LocalLocation): FileStat? {
        val binding = mount.bindingFor(location)
        val parent = location.parent ?: return mount.toFileStat()
        if (TelegramPath.cursor(location) != null) return pageStat(location)
        val id = TelegramPath.node(location)
        val entry = gateway.stat(binding.profileId, binding.channelId, id) ?: return null
        require(entry.id == id)
        return entry.takeIf { it.directory == location.directory }?.toStat(parent)
    }

    /** 文档预览只读取调用方需要的前缀。 */
    override suspend fun readBytes(mount: LocalMount, location: LocalLocation, maxBytes: Int): Pair<ByteArray, Long> {
        val binding = mount.bindingFor(location)
        require(!location.directory && maxBytes > 0)
        return gateway.readBytes(binding.profileId, binding.channelId, TelegramPath.node(location), maxBytes)
    }

    private fun LocalMount.bindingFor(location: LocalLocation): TelegramMountKey.Binding {
        require(mountId == location.mountId)
        return requireNotNull(TelegramMountKey.bindingOf(localRootUriOrPath)) { "请重新绑定 Telegram 挂载" }
    }

    private fun TelegramEntry.toStat(parent: LocalLocation, playlistPageId: String? = null): FileStat = FileStat(
        id = parent.child(TelegramPath.nodeSegment(id), directory).id,
        parentId = parent.id,
        name = name,
        kind = if (directory) FileKind.FOLDER else FileKind.FILE,
        size = size?.toString().orEmpty(),
        mimeType = mimeType.orEmpty(),
        thumbnailLink = thumbnailUrl.orEmpty(),
        params = if (directory) emptyMap() else buildMap {
            put("fork_tg_original", "1")
            playlistPageId?.let { put(TELEGRAM_PLAYLIST_PAGE, it) }
        },
    )

    private fun pageStat(page: LocalLocation): FileStat = FileStat(
        id = page.id,
        parentId = requireNotNull(page.parent).id,
        name = tr("下一页", "Next page", "次のページ", "다음 페이지", "下一頁"),
        kind = FileKind.FOLDER,
    )

    private companion object {
        const val PAGE_SIZE = 100
        const val MAX_CURSOR = 1024
    }
}

/** 文件名从不参与路径生成。类型前缀隔离真实节点与虚拟页，Base64Url 隔离不透明标识中的分隔符。 */
private object TelegramPath {
    private val codec = Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT)

    /** 真实节点使用独立前缀，重名与重命名均不影响身份。 */
    fun nodeSegment(id: String): String = encode("n.", id)
    /** 生成虚拟页入口，不将游标写进子节点的路径。 */
    fun pageSegment(cursor: String): String = encode("p.", cursor)
    /** 从真实节点位置恢复网关 ID。 */
    fun node(location: LocalLocation): String = decode("n.", location.segments.last())
    /** 仅虚拟页目录携带翻页游标。 */
    fun cursor(location: LocalLocation): String? = location.segments.lastOrNull()?.takeIf { it.startsWith("p.") }?.let {
        require(location.directory)
        decode("p.", it)
    }

    private fun encode(prefix: String, value: String): String {
        require(value.isNotBlank())
        return prefix + codec.encode(value.encodeToByteArray(throwOnInvalidSequence = true))
    }

    private fun decode(prefix: String, segment: String): String {
        require(segment.startsWith(prefix))
        val value = codec.decode(segment.removePrefix(prefix)).decodeToString(throwOnInvalidSequence = true)
        require(encode(prefix, value) == segment)
        return value
    }
}
