/* fork:Telegram 播放列表的续页定位，不改变媒体节点的稳定身份。 */
package dev.piko.fork.telegram

import dev.piko.shared.data.LocalLocation
import io.github.nihildigit.pikpak.FileStat

/** 仅续页清单中的文件携带此参数，值是虚拟目录 ID 而非媒体链接。 */
const val TELEGRAM_PLAYLIST_PAGE = "fork_tg_playlist_page"

/** 验证续页属于文件的同一挂载、同一真实目录，不将虚拟页当作其父节点。 */
val FileStat.telegramPlaylistPageId: String?
    get() {
        val page = params[TELEGRAM_PLAYLIST_PAGE]?.let(LocalLocation::of) ?: return null
        val file = LocalLocation.of(id) ?: return null
        return page.id.takeIf { !file.directory && page.directory && page.parent == file.parent &&
            page.segments.lastOrNull()?.startsWith("p.") == true }
    }
