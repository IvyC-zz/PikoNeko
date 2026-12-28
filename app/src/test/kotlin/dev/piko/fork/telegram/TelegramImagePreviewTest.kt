/* fork:频道原图与普通文件的查看入口回归。 */
package dev.piko.fork.telegram

import dev.piko.shared.data.LocalLocation
import io.github.nihildigit.pikpak.FileKind
import io.github.nihildigit.pikpak.FileStat
import org.junit.Assert.assertEquals
import org.junit.Test

class TelegramImagePreviewTest {
    /** 只放行具备原图解析能力的挂载图片，保留当前页顺序与网盘封面规则。 */
    @Test fun `thumbnail-less channel JPG remains in viewer peers without admitting ordinary coverless files`() {
        val original = FileStat(id = LocalLocation("slot").child("node", false).id, name = "Photo.JPG",
            kind = FileKind.FILE, params = mapOf("fork_tg_original" to "1"))
        val cloud = original.copy(id = "cloud", params = emptyMap())
        val covered = cloud.copy(thumbnailLink = "https://img.test/thumb")
        val hashed = cloud.copy(id = "indexed", hash = "0123456789ABCDEF0123456789ABCDEF01234567")
        val page = listOf(covered, original.copy(kind = FileKind.FOLDER), original, original.copy(name = "Notes.txt"),
            cloud, cloud.copy(params = original.params), original.copy(params = emptyMap()), hashed)
        assertEquals(listOf(covered, original, hashed), page.filter(FileStat::canOpenImagePreview))
    }
}
