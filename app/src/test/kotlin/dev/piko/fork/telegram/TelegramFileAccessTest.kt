/* fork:Telegram 挂载与普通 SAF 的路由、身份和分页回归。 */
package dev.piko.fork.telegram

import dev.piko.shared.data.LocalFileAccess
import dev.piko.shared.data.LocalLocation
import dev.piko.shared.data.LocalMount
import dev.piko.shared.data.DriveService
import dev.piko.shared.data.PikoClientProvider
import dev.piko.shared.data.PikoDriveRepository
import dev.piko.shared.data.PikoFileSortOrder
import dev.piko.ui.screens.player.siblingMedia
import io.github.nihildigit.pikpak.PikPakClient
import io.github.nihildigit.pikpak.FileKind
import io.github.nihildigit.pikpak.FileStat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

/** 用受控目录和网关检查跨页、跨挂载和切换账号时的读取行为。 */
class TelegramFileAccessTest {
    private val profile = "50a809b2-4e61-4abc-8577-e20d56857770"
    private val other = "50a809b2-4e61-4abc-8577-e20d56857771"
    private val channel = "-123"
    private val mount = LocalMount("slot", "account", "folder", TelegramMountKey.rootOf(profile, channel), "Channel", 0)
    private val image = TelegramEntry("media:2/彩\\%25", "../同名:01.jpg", false, 50L, "image/jpeg", "https://img.test/thumb")
    private val folder = TelegramEntry("p.1", "同名", true)
    private val gateway = FakeGateway()
    private val access = TelegramFileAccess(gateway)

    private class FakeGateway : TelegramGateway {
        val calls = mutableListOf<List<Any?>>()
        var page = TelegramPage(emptyList())
        var entry: TelegramEntry? = null
        var tickets = 0
        /** 记录实际请求的目录、配置和页边界。 */
        override suspend fun children(profileId: String, channelId: String, nodeId: String, cursor: String?, limit: Int): TelegramPage {
            calls += listOf("list", profileId, channelId, nodeId, cursor, limit)
            return page
        }
        /** 模拟按 ID 恢复或查无此项。 */
        override suspend fun stat(profileId: String, channelId: String, nodeId: String): TelegramEntry? {
            calls += listOf("stat", profileId, channelId, nodeId)
            return entry
        }
        /** 每次领取返回不同的短期票据。 */
        override suspend fun playbackUrl(profileId: String, channelId: String, mediaId: String): String {
            calls += listOf("play", profileId, channelId, mediaId)
            return "https://gw.test/api/v1/channels/$channelId/media/2/content?ticket=opaque_ticket_000${++tickets}"
        }
        /** 记录允许读取的上限和挂载范围。 */
        override suspend fun readBytes(profileId: String, channelId: String, mediaId: String, maxBytes: Int): Pair<ByteArray, Long> {
            calls += listOf("read", profileId, channelId, mediaId, maxBytes)
            return ByteArray(maxBytes) to 50L
        }
    }

    /** 同名、重命名及冷启动之后仍然定位同一个节点。 */
    @Test fun `stable identity survives duplicate names rename and cold access`() = runBlocking {
        gateway.page = TelegramPage(listOf(image, image.copy(id = folder.id)))
        val files = access.list(mount, mount.location)
        assertNotEquals(files[0].id, files[1].id)
        assertEquals(image.name, files[0].name)
        assertEquals(image.thumbnailUrl, files[0].thumbnailLink)
        assertEquals("1", files[0].params["fork_tg_original"])
        assertEquals("50", files[0].size)
        assertEquals("image/jpeg", files[0].mimeType)
        val location = requireNotNull(LocalLocation.of(files[0].id))
        gateway.entry = image.copy(name = "Renamed.jpg")
        val cold = TelegramFileAccess(gateway)
        val stat = requireNotNull(cold.probe(mount, location))
        assertEquals("Renamed.jpg", stat.name)
        assertEquals(files[0].id, stat.id)
        assertEquals(listOf("stat", profile, channel, image.id), gateway.calls.last())
        assertFalse(location.directory)
        gateway.entry = null
        assertNull(cold.probe(mount, location))
    }

    /** 仅显式进入虚拟下一页才读取续页。 */
    @Test fun `page navigation reads only requested page with canonical sibling identities`() = runBlocking {
        gateway.page = TelegramPage(listOf(folder))
        val dir = requireNotNull(LocalLocation.of(access.list(mount, mount.location).single().id))
        gateway.page = TelegramPage(listOf(image), "opaque+/=页")
        val first = access.list(mount, dir)
        assertEquals(2, gateway.calls.size)
        assertEquals(listOf("list", profile, channel, folder.id, null, 100), gateway.calls.last())
        val next = requireNotNull(LocalLocation.of(first.last().id))
        assertEquals(dir, next.parent)
        assertEquals(FileKind.FOLDER, first.last().kind)
        assertEquals(next.id, access.list(mount, dir).last().id)
        gateway.page = TelegramPage(listOf(image.copy(name = "Now on second page")), "third")
        val second = TelegramFileAccess(gateway).list(mount, next)
        assertEquals(listOf("list", profile, channel, folder.id, "opaque+/=页", 100), gateway.calls.last())
        assertEquals(first.first().id, second.first().id)
        assertEquals(dir.id, second.first().parentId)
        assertEquals(dir, LocalLocation.of(second.last().id)?.parent)
    }

    /** 续页视频只重列打开时的那一页，普通网盘视频仍从真实父目录取同级条目。 */
    @Test fun `player lists the opened page only and ordinary files still use their parent`() = runBlocking {
        val video = TelegramEntry("first", "01.mp4", false, 50L, "video/mp4")
        gateway.page = TelegramPage(listOf(video), "page2")
        val first = access.list(mount, mount.location)
        val page = requireNotNull(LocalLocation.of(first.last().id))
        gateway.page = TelegramPage(listOf(video.copy(id = "second", name = "02.mp4"),
            video.copy(id = "third", name = "03.mp4"), TelegramEntry("sub", "02.srt", false)))
        val second = access.list(mount, page)
        val opened = second.first()
        val cloud = FileStat(id = "cloud-video", parentId = "folder", name = "cloud.mp4")
        val requests = mutableListOf<String>()
        val drive = playlistDrive(opened, cloud) { parentId ->
            requests += parentId
            when (parentId) {
                page.id -> access.list(mount, page)
                cloud.parentId -> listOf(cloud)
                else -> first
            }
        }
        val siblings = drive.siblingMedia(opened.id, opened.telegramPlaylistPageId)
        assertEquals(listOf(page.id), requests)
        assertEquals(second.take(2), siblings.videos)
        assertEquals(second.takeLast(1), siblings.subtitles)
        assertNull(first.first().telegramPlaylistPageId)
        assertNull(cloud.telegramPlaylistPageId)
        assertEquals(listOf(cloud), drive.siblingMedia(cloud.id).videos)
        assertEquals(listOf(page.id, cloud.parentId), requests)
    }

    private fun playlistDrive(opened: FileStat, cloud: FileStat, listPage: suspend (String) -> List<FileStat>): DriveService {
        val provider = object : PikoClientProvider {
            override val currentClient = MutableStateFlow<PikPakClient?>(null)
        }
        return object : DriveService by PikoDriveRepository(provider) {
            override fun knownFile(fileId: String) = if (fileId == cloud.id) cloud else opened
            override fun cachedBrowsable(folderId: String, sortOrder: PikoFileSortOrder): List<FileStat>? = null
            override suspend fun listBrowsable(parentId: String, sortOrder: PikoFileSortOrder) = Result.success(listPage(parentId))
        }
    }

    /** 更换挂载与重复播放不能命中旧配置或旧票据。 */
    @Test fun `tickets and byte reads use bound profile and channel without cached urls`() = runBlocking {
        gateway.page = TelegramPage(listOf(image))
        val file = requireNotNull(LocalLocation.of(access.list(mount, mount.location).single().id))
        val a = access.playbackPath(mount, file)
        val b = access.playbackPath(mount, file)
        assertTrue(TelegramStreamUrl.isStreamUrl(a))
        assertNotEquals(a, b)
        assertEquals(listOf("play", profile, channel, image.id), gateway.calls.last())
        val changed = mount.copy(mountId = "other", localRootUriOrPath = TelegramMountKey.rootOf(other, "-123"))
        val otherFile = requireNotNull(LocalLocation.of(access.list(changed, changed.location).single().id))
        assertEquals(8, access.readBytes(changed, otherFile, 8).first.size)
        assertEquals(listOf("read", other, "-123", image.id, 8), gateway.calls.last())
        val count = gateway.calls.size
        assertTrue(runCatching { access.playbackPath(changed, file) }.isFailure)
        assertEquals(count, gateway.calls.size)
    }

    /** 旧挂载安全失效，设备挂载保留全部访问操作。 */
    @Test fun `legacy unbound roots fail closed while SAF uses only the device delegate`() = runBlocking {
        val calls = mutableListOf<String>()
        val device = object : LocalFileAccess {
            override suspend fun list(mount: LocalMount, location: LocalLocation): List<FileStat> { calls += "list"; return emptyList() }
            override suspend fun probe(mount: LocalMount, location: LocalLocation): FileStat? { calls += "probe"; return null }
            override suspend fun playbackPath(mount: LocalMount, location: LocalLocation): String = "device"
            override suspend fun subtitlePath(mount: LocalMount, location: LocalLocation): String = "subtitle"
            override suspend fun readBytes(mount: LocalMount, location: LocalLocation, maxBytes: Int) = byteArrayOf(1) to 1L
            override fun folderCover(mount: LocalMount, location: LocalLocation) = "cover"
            override fun cancelPending() { calls += "cancel" }
        }
        val router = TelegramMountAccess(device, access)
        val legacy = mount.copy(localRootUriOrPath = "tg://telegram/$channel")
        assertTrue(runCatching { router.list(legacy, legacy.location) }.isFailure)
        assertNull(TelegramMountKey.bindingOf(legacy.localRootUriOrPath))
        assertTrue(calls.isEmpty())
        val saf = mount.copy(localRootUriOrPath = "content://provider/tree/root")
        router.list(saf, saf.location)
        router.probe(saf, saf.location)
        assertEquals("device", router.playbackPath(saf, saf.location))
        assertEquals("subtitle", router.subtitlePath(saf, saf.location))
        assertEquals(1L, router.readBytes(saf, saf.location, 1)?.second)
        assertEquals("cover", router.folderCover(saf, saf.location))
        router.cancelPending()
        assertEquals(listOf("list", "probe", "cancel"), calls)
        assertTrue(gateway.calls.isEmpty())
    }

    /** 切号后旧请求应被取消；不能让旧目录结果返回，也不能取消调用者或新请求。 */
    @Test fun accountSwitchCancelsOnlyPendingReads() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val response = CompletableDeferred<TelegramPage>()
        val slow = object : TelegramGateway by gateway {
            override suspend fun children(profileId: String, channelId: String, nodeId: String, cursor: String?, limit: Int): TelegramPage {
                started.complete(Unit)
                return response.await()
            }
        }
        val router = TelegramMountAccess(access, TelegramFileAccess(slow))
        val caller = async {
            try {
                router.list(mount, mount.location)
                fail("切换账号后仍返回旧目录")
            } catch (_: CancellationException) {
                assertTrue("只能取消读取，不能取消调用方", isActive)
            }
        }
        withTimeout(5_000) { started.await() }
        router.cancelPending()
        withTimeout(5_000) { caller.await() }
        response.complete(TelegramPage(listOf(image)))
        assertEquals(image.name, router.list(mount, mount.location).single().name)
    }

    /** 同时列两个同频道号的挂载，网络返回交错后也不能串用槽位或节点。 */
    @Test fun concurrentMountsKeepIndependentIdentities() = runBlocking {
        val bothListed = CompletableDeferred<Unit>()
        val starts = java.util.concurrent.atomic.AtomicInteger()
        val interleaved = object : TelegramGateway by gateway {
            override suspend fun children(profileId: String, channelId: String, nodeId: String, cursor: String?, limit: Int): TelegramPage {
                if (starts.incrementAndGet() == 2) bothListed.complete(Unit)
                bothListed.await()
                return TelegramPage(listOf(image.copy(id = profileId)))
            }
            override suspend fun playbackUrl(profileId: String, channelId: String, mediaId: String): String {
                assertEquals(profileId, mediaId)
                return profileId
            }
        }
        val resolver = TelegramFileAccess(interleaved)
        val second = mount.copy(mountId = "second", localRootUriOrPath = TelegramMountKey.rootOf(other, channel))
        withTimeout(5_000) {
            val requests = listOf(mount, second).map { current ->
                async(kotlinx.coroutines.Dispatchers.Default) {
                    val file = resolver.list(current, current.location).single()
                    resolver.playbackPath(current, requireNotNull(LocalLocation.of(file.id)))
                }
            }
            assertEquals(listOf(profile, other), requests.map { it.await() })
        }
    }

    /** 验证播放器路径分支不会放行历史令牌或非安全地址。 */
    @Test fun `stream hints accept only HTTPS scoped content ticket shape`() {
        val url = "https://gw.test/base/api/v1/channels/-123/media/season%3A2/content?ticket=ABCDabcd_1234-5678"
        assertTrue(TelegramStreamUrl.isStreamUrl(url))
        // 重复短路径段也必须有界处理，不能让正则递归耗尽线程栈。
        assertTrue(TelegramStreamUrl.isStreamUrl(url.replace("/base", "/a".repeat(1000))))
        assertFalse(TelegramStreamUrl.isStreamUrl(url.replace("/base", "/a".repeat(3500))))
        for (bad in listOf(null, "/sdcard/a.mkv", "content://a/tree", url.replace("https:", "http:"),
            url.replace("ticket=", "token="), url.replace("/content?", "/thumbnail?"), "$url&token=secret",
            "$url#part", url.replace("gw.test", "secret@gw.test"), "https://gw.test/video")) {
            assertFalse(TelegramStreamUrl.isStreamUrl(bad))
        }
    }
}
