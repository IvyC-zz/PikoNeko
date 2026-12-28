/* fork:频道挂载能按文件 ID 解析原图，无须提供缩略图。 */
package dev.piko.fork.telegram

import dev.piko.data.repository.isPreviewableImage
import dev.piko.shared.data.isLocal
import dev.piko.ui.components.previewImageCoverUrl
import io.github.nihildigit.pikpak.FileStat

/** 与挂载访问器约定的原图能力；普通网盘条目的同名字段不能启用它。 */
val FileStat.hasTelegramOriginal: Boolean get() = isLocal && params["fork_tg_original"] == "1"

/** 点击、菜单及查看器同页图片列表共用；普通文件沿用原有封面要求。 */
fun FileStat.canOpenImagePreview(): Boolean =
    isPreviewableImage() && (hasTelegramOriginal || previewImageCoverUrl().isNotBlank())
