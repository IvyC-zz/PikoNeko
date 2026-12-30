/* fork:Telegram 网关传输边界，集中校验鉴权、响应大小和播放票据。 */
package dev.piko.fork.telegram

import io.ktor.client.HttpClient
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.client.request.prepareGet
import io.ktor.client.request.preparePost
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.HttpStatement
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.contentType
import io.ktor.utils.io.readAvailable
import java.io.ByteArrayOutputStream
import java.net.URI
import java.net.URLEncoder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.decodeFromJsonElement

/** 登记成功后绑定本机配置的频道标识与显示名。 */
data class TelegramMountInfo(val profileId: String, val channelId: String, val title: String)

/** 仅公开本地消息与状态码，不携带可能含凭据的响应或底层异常。 */
class TelegramGatewayException(message: String, val status: Int? = null) : RuntimeException(message)

/** 只对已验证的 HTTPS 网关发送凭据，不跟随重定向。 */
class TelegramGatewayClient private constructor(
    private val profiles: TelegramProfiles,
    private val http: HttpClient,
    private val nowSeconds: () -> Long,
) : TelegramGateway, AutoCloseable {
    /** 生产客户端不跟随重定向或自动重试，避免向其他来源转发长期凭据。 */
    constructor(settings: TelegramGatewaySettings) : this(settings.profiles, HttpClient(OkHttp) {
        followRedirects = false
        engine { config { followRedirects(false); followSslRedirects(false); retryOnConnectionFailure(false) } }
        install(HttpTimeout) { requestTimeoutMillis = 15_000; connectTimeoutMillis = 10_000; socketTimeoutMillis = 15_000 }
    }, { System.currentTimeMillis() / 1000 })

    internal constructor(profiles: TelegramProfiles, engine: HttpClientEngine, nowSeconds: () -> Long) :
        this(profiles, HttpClient(engine) { followRedirects = false }, nowSeconds)

    /** 验证连接并登记频道，只有成功才持久化新的独立配置。 */
    suspend fun addMount(config: TelegramGatewayConfig, channel: String): TelegramMountInfo = call {
        val base = base(config.baseUrl)
        if (!BEARER.matches(config.token)) throw TelegramGatewayException("请填写有效的 Telegram 网关访问令牌")
        val requested = channel.trim()
        require(requested.isNotEmpty() && requested.length <= 2048)
        val result = http.preparePost("$base/api/v1/mounts") {
            auth(config)
            contentType(ContentType.Application.Json)
            setBody(json.encodeToString(MountRequest.serializer(), MountRequest(requested)))
        }.json<MountResponse>(16 * 1024)
        require(CHANNEL.matches(result.channelId) && result.title.isNotBlank() && result.title.length <= 512)
        // 只有用户名需要网关解析，数字 ID 不允许被替换后写入 Keystore 槽位。
        require(requested.startsWith('@') || result.channelId == requested)
        val profile = TelegramProfile(result.channelId, TelegramGatewayConfig(base, config.token))
        val id = withContext(Dispatchers.IO) { profiles.create(profile) }
        TelegramMountInfo(id, result.channelId, result.title)
    }

    /** 只读取所请求的一页；丢弃超量的条目和响应。 */
    override suspend fun children(profileId: String, channelId: String, nodeId: String, cursor: String?, limit: Int): TelegramPage = call {
        val config = config(profileId, channelId)
        require(limit in 1..100 && (cursor == null || validCursor(cursor)))
        val page = http.prepareGet("${channelBase(config, channelId)}/fs/${segment(nodeId)}/children") {
            auth(config)
            parameter("limit", limit)
            cursor?.let { parameter("cursor", it) }
        }.json<PageDto>(512 * 1024)
        require(page.items.size <= limit && (page.nextCursor == null || validCursor(page.nextCursor)))
        TelegramPage(page.items.map { it.entry(config, channelId) }, page.nextCursor)
    }

    /** 直接查询单个节点；仅服务端明确返回 404 时视为不存在。 */
    override suspend fun stat(profileId: String, channelId: String, nodeId: String): TelegramEntry? = call {
        val config = config(profileId, channelId)
        try {
            val dto = http.prepareGet("${channelBase(config, channelId)}/fs/${segment(nodeId)}") { auth(config) }.json<EntryDto>(16 * 1024)
            require(dto.id == nodeId)
            dto.entry(config, channelId)
        } catch (error: TelegramGatewayException) {
            if (error.status == 404) null else throw error
        }
    }

    /** 为当前媒体交换仅用于播放的短期能力，不让播放器接触长期凭据。 */
    override suspend fun playbackUrl(profileId: String, channelId: String, mediaId: String): String = call {
        val config = config(profileId, channelId)
        val ticket = http.preparePost("${mediaBase(config, channelId, mediaId)}/playback-ticket") { auth(config) }.json<Ticket>(16 * 1024)
        ticketUrl(ticket, config, channelId, mediaId, thumbnail = false)
    }

    /** 即使网关忽略 Range 也只读取有界前缀；无法判断真实总长时拒绝响应。 */
    override suspend fun readBytes(profileId: String, channelId: String, mediaId: String, maxBytes: Int): Pair<ByteArray, Long> = call {
        require(maxBytes > 0)
        val config = config(profileId, channelId)
        val limit = minOf(maxBytes, MAX_PREFIX_BYTES)
        http.prepareGet("${mediaBase(config, channelId, mediaId)}/content") {
            auth(config)
            header(HttpHeaders.Range, "bytes=0-${limit - 1}")
            header(HttpHeaders.AcceptEncoding, "identity")
        }.execute { it.rangeBytes(limit) }
    }

    private suspend fun HttpResponse.rangeBytes(limit: Int): Pair<ByteArray, Long> {
        if (status.value == 416 && headers[HttpHeaders.ContentRange] == "bytes */0") return byteArrayOf() to 0L
        if (status.value !in setOf(200, 206)) failStatus(status.value)
        require(headers[HttpHeaders.ContentEncoding]?.equals("identity", ignoreCase = true) != false)
        val length = headers[HttpHeaders.ContentLength]?.let { it.toLong().also { n -> require(n >= 0) } }
        if (status.value == 206) {
            val range = RANGE.matchEntire(headers[HttpHeaders.ContentRange].orEmpty()) ?: invalid()
            val end = range.groupValues[1].toLong()
            val total = range.groupValues[2].toLong()
            val expected = minOf(limit.toLong(), total)
            require(end == expected - 1 && (length == null || length == expected))
            val bytes = prefix(expected.toInt() + 1)
            require(bytes.size.toLong() == expected)
            return bytes to total
        }
        // 网关忽略 Range 且未给出长度时多读一字节；若已截断则无法返回真实总长。
        require(headers[HttpHeaders.ContentRange] == null)
        val bytes = prefix(if (length == null) limit + 1 else minOf(length, limit.toLong()).toInt())
        require(length == null || bytes.size.toLong() == minOf(length, limit.toLong()))
        if (bytes.size > limit) throw TelegramGatewayException("Telegram 网关未提供文件总长度")
        return bytes to (length ?: bytes.size.toLong())
    }

    private suspend inline fun <reified T> HttpStatement.json(cap: Int): T = execute { response ->
        if (response.status.value != 200) failStatus(response.status.value)
        response.headers[HttpHeaders.ContentLength]?.let { require(it.toLong() in 0..cap.toLong()) }
        val bytes = response.prefix(cap + 1)
        require(bytes.size <= cap)
        json.decodeFromString<T>(bytes.decodeToString(throwOnInvalidSequence = true))
    }

    private suspend fun HttpResponse.prefix(n: Int): ByteArray {
        val channel = bodyAsChannel()
        val buffer = ByteArray(minOf(8192, n))
        val out = ByteArrayOutputStream(buffer.size)
        while (out.size() < n) {
            val read = channel.readAvailable(buffer, 0, minOf(buffer.size, n - out.size()))
            if (read < 0) break
            out.write(buffer, 0, read)
        }
        return out.toByteArray()
    }

    private fun EntryDto.entry(config: TelegramGatewayConfig, channelId: String): TelegramEntry {
        segment(id)
        require(name.isNotBlank() && name.length <= 2048 && kind in setOf("folder", "file") && (size == null || size >= 0))
        // 缩略图非必需，单独解码。损坏或过期时仍允许按稳定 ID 打开原图。
        val thumbnail = try {
            thumbnailTicket?.let { ticketUrl(json.decodeFromJsonElement<Ticket>(it), config, channelId, id, thumbnail = true) }
        } catch (_: IllegalArgumentException) { null }
        return TelegramEntry(id, name, kind == "folder", size, mimeType, thumbnail)
    }

    private fun ticketUrl(ticket: Ticket, config: TelegramGatewayConfig, channelId: String, id: String, thumbnail: Boolean): String {
        val now = nowSeconds()
        require(ticket.expiresAt > now && ticket.expiresAt <= now + 300 && ticket.channelId == channelId && ticket.mediaId == id)
        require(ticket.scope == if (thumbnail) "thumbnail" else "read")
        val expected = URI(mediaBase(config, channelId, id) + if (thumbnail) "/thumbnail" else "/content")
        val uri = TelegramStreamUrl.parseTicket(ticket.url)
        require(expected.host.equals(uri.host, true) && port(uri) == port(expected) && uri.rawPath == expected.rawPath)
        require(!uri.rawQuery.substringAfter('=').contains(config.token))
        // 只取已校验的票据，地址和路径始终从本地绑定重建。
        return "$expected?${uri.rawQuery}"
    }

    private suspend fun config(profileId: String, channelId: String): TelegramGatewayConfig {
        val profile = withContext(Dispatchers.IO) { profiles.get(profileId) }
        if (profile.channelId != channelId) throw TelegramGatewayException("Telegram 频道与挂载凭据不匹配，请重新挂载")
        return profile.config
    }

    private fun base(value: String): String = try {
        val uri = URI(value.trim())
        val path = uri.rawPath.orEmpty().trimEnd('/')
        require(value.length <= 2048 && uri.scheme.equals("https", true) && !uri.host.isNullOrEmpty() && port(uri) in 1..65535)
        require(uri.rawUserInfo == null && uri.rawQuery == null && uri.rawFragment == null && TelegramStreamUrl.validBasePath(path))
        URI("https", null, uri.host, uri.port, path, null, null).toASCIIString()
    } catch (_: Exception) { throw TelegramGatewayException("网关地址必须为不含用户信息、查询参数和片段的 HTTPS 地址") }

    private fun port(uri: URI) = if (uri.port == -1) 443 else uri.port
    private fun channelBase(config: TelegramGatewayConfig, channelId: String) = "${config.baseUrl}/api/v1/channels/${segment(channelId)}"
    private fun mediaBase(config: TelegramGatewayConfig, channelId: String, id: String) = "${channelBase(config, channelId)}/media/${segment(id)}"
    private fun segment(id: String): String {
        require(id.isNotBlank() && id.length <= 512 && id != "." && id != ".." && id.none { it.isISOControl() })
        return URLEncoder.encode(id, "UTF-8").replace("+", "%20").replace("*", "%2A").replace("%7E", "~")
    }
    private fun validCursor(value: String) = value.length in 1..1024 && value.none { it.isISOControl() }
    private fun HttpRequestBuilder.auth(config: TelegramGatewayConfig) = header(HttpHeaders.Authorization, "Bearer ${config.token}")
    private fun invalid(): Nothing = throw TelegramGatewayException("Telegram 网关响应无效")
    private fun failStatus(code: Int): Nothing = throw TelegramGatewayException(when (code) {
        401, 403 -> "Telegram 网关拒绝访问，请检查挂载凭据"
        404 -> "Telegram 频道或文件不存在"
        429 -> "Telegram 网关限流，请稍后重试"
        in 300..399 -> "Telegram 网关不允许重定向"
        else -> "Telegram 网关服务异常"
    }, code)
    private suspend fun <T> call(block: suspend () -> T): T = try { block() }
    catch (e: CancellationException) { throw e }
    catch (e: TelegramGatewayException) { throw e }
    catch (_: Exception) { currentCoroutineContext().ensureActive(); throw TelegramGatewayException("无法读取 Telegram 网关响应") }

    /** 释放本实例拥有的 HTTP 客户端。 */
    override fun close() = http.close()

    private companion object {
        val json = Json { ignoreUnknownKeys = true }
        const val MAX_PREFIX_BYTES = 16 * 1024 * 1024
        val CHANNEL = Regex("-?[0-9]{1,19}")
        val BEARER = Regex("[A-Za-z0-9._~+/-]{1,4096}={0,2}")
        val RANGE = Regex("bytes 0-([0-9]{1,19})/([0-9]{1,19})")
    }
}

@Serializable private data class MountRequest(val channel: String)
@Serializable private data class MountResponse(val channelId: String, val title: String)
@Serializable private data class PageDto(val items: List<EntryDto>, val nextCursor: String? = null)
@Serializable private class EntryDto(val id: String, val name: String, val kind: String, val size: Long? = null,
    val mimeType: String? = null, val thumbnailTicket: JsonElement? = null)
@Serializable private class Ticket(val url: String, val channelId: String, val mediaId: String, val scope: String, val expiresAt: Long)
