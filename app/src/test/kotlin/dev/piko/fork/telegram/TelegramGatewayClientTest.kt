/* fork:Telegram 网关契约回归；MockEngine 不接触真实频道和凭据。 */
package dev.piko.fork.telegram

import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandler
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.encodedPath
import io.ktor.http.headersOf
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

/** 在真实 HTTP 客户端与内存配置之间验证传输契约，不使用设备密钥或在线账号。 */
class TelegramGatewayClientTest {
    private val channel = "-100"
    private val bearer = java.util.UUID.randomUUID().toString()
    private val base = "https://gw.test/gateway"
    private val media = "$base/api/v1/channels/$channel/media/a%2Fb"
    private val opaque = "capability_0123456789"
    private val stream = "$media/content?ticket=$opaque"
    private val config = TelegramGatewayConfig(base, bearer)

    private class Profiles(val profile: TelegramProfile) : TelegramProfiles {
        val saved = mutableListOf<TelegramProfile>()
        /** 测试用的不可变槽位按登记次序分配。 */
        override fun create(profile: TelegramProfile): String { saved += profile; return saved.size.toString() }
        /** 独立断言每个请求仍使用登记时的地址和令牌。 */
        override fun get(profileId: String): TelegramProfile = if (profileId == "id") profile else saved[profileId.toInt() - 1]
    }

    private fun client(profiles: Profiles = Profiles(TelegramProfile(channel, config)), handler: MockRequestHandler) =
        TelegramGatewayClient(profiles, MockEngine(handler)) { 1000L }

    private suspend fun rejected(block: suspend () -> Any?): TelegramGatewayException {
        try { block() } catch (e: TelegramGatewayException) { return e }
        throw AssertionError("expected a safe gateway failure")
    }

    private fun ticket(url: String = stream, scope: String = "read", expires: Long = 1200, id: String = "a/b", ch: String = channel) =
        """{"url":"$url","channelId":"$ch","mediaId":"$id","scope":"$scope","expiresAt":$expires}"""

    /** 地址不安全或鉴权字段非法时不能发送任何请求。 */
    @Test fun rejectsUnsafeInputsBeforeRequest() = runBlocking {
        client { throw AssertionError("unexpected request") }.use { gateway ->
            for (url in listOf("http://gw.test", "https://user@x.test", "$base?", "$base#", "$base/../other", "https://x.test:99999")) {
                rejected { gateway.addMount(TelegramGatewayConfig(url, bearer), channel) }
            }
            rejected { gateway.addMount(TelegramGatewayConfig(base, "a\r\nInjected: b"), channel) }
            rejected { gateway.stat("id", "other", "node") }
        }
        Unit
    }

    /** 数字频道必须原样回传；错误响应即使为 200，也不应创建任何凭据槽位。 */
    @Test fun mismatchedChannelIsRejectedBeforeSavingProfile() = runBlocking {
        val slots = Profiles(TelegramProfile(channel, config))
        client(slots) { respond("""{"channelId":"-200","title":"channel"}""") }.use { gateway ->
            rejected { gateway.addMount(config, " $channel ") }
            assertTrue(slots.saved.isEmpty())
            assertEquals("-200", gateway.addMount(config, "@channel").channelId)
            assertEquals(1, slots.saved.size)
        }
    }

    /** 登记多个网关后旧 profile 仍命中原网关；游标和 Authorization 各在自己的字段。 */
    @Test fun independentProfilesAndPageParameters() = runBlocking {
        val slots = Profiles(TelegramProfile(channel, config))
        client(slots) { req ->
            val first = req.url.host == "gw.test"
            assertEquals("Bearer " + if (first) bearer else "another-fixture", req.headers[HttpHeaders.Authorization])
            assertFalse(req.url.toString().contains(bearer)); assertNull(req.url.parameters["token"])
            if (req.url.encodedPath.endsWith("/mounts")) return@client respond("""{"channelId":"$channel","title":"channel"}""")
            assertTrue(req.url.encodedPath.endsWith("/channels/-100/fs/node/children"))
            assertEquals("x&y", req.url.parameters["cursor"]); assertEquals("2", req.url.parameters["limit"])
            respond("""{"items":[{"id":"node","name":"sample","kind":"file"}],"nextCursor":"next"}""")
        }.use { g ->
            val first = g.addMount(config, channel); val second = g.addMount(TelegramGatewayConfig("https://two.test", "another-fixture"), channel)
            assertNotEquals(first.profileId, second.profileId)
            for (id in listOf(second.profileId, first.profileId)) assertEquals("next", g.children(id, channel, "node", "x&y", 2).nextCursor)
        }
    }

    /** 302 不跟随，错误不回显响应正文或底层异常，只有 404 的 stat 返回空。 */
    @Test fun redirectsAndErrorsAreSafe() = runBlocking {
        for (code in listOf(301, 302, 307, 401, 403, 404, 429, 500)) {
            var calls = 0
            client { calls++; respond(bearer, HttpStatusCode.fromValue(code), headersOf("Location", "https://other.example/")) }.use { g ->
                val error = rejected { g.children("id", channel, "node", null, 1) }
                assertEquals(code, error.status); assertFalse(error.message.orEmpty().contains(bearer)); assertNull(error.cause)
                assertEquals(1, calls)
                if (code == 404) assertNull(g.stat("id", channel, "node"))
            }
        }
    }

    /** 只接收短时、同频道同媒体、同源同路径的单用途能力。 */
    @Test fun validatesTicketBeforeExposingIt() = runBlocking {
        client { r -> assertTrue(r.url.encodedPath.endsWith("/playback-ticket")); respond(ticket()) }.use {
            assertEquals(stream, it.playbackUrl("id", channel, "a/b"))
        }
        val invalid = listOf(ticket(stream.replace("https:", "http:")), ticket(stream.replace("gw.test", "other.example")),
            ticket(stream.replace("gw.test", "gw.test:8443")), ticket(stream.replace("gw.test", "user@gw.test")),
            ticket(stream.replace("/content", "/thumbnail")), ticket("$stream&token=test"), ticket("$stream#x"),
            ticket(stream.replace(opaque, bearer)), ticket(scope = "admin"), ticket(expires = 1000), ticket(expires = 1301),
            ticket(ch = "-200"), ticket(id = "different"))
        for (body in invalid) client { respond(body) }.use { g -> rejected { g.playbackUrl("id", channel, "a/b") } }
    }

    /** 网关提供的未校验图片 URL 不参与投影，缩略图能力须专门限定用途。 */
    @Test fun validatesThumbnailTicketAndPageBounds() = runBlocking {
        val thumb = stream.replace("/content", "/thumbnail")
        fun entry(capability: String) = """{"id":"a/b","name":"image","kind":"file","thumbnailTicket":$capability}"""
        for ((cap, expected) in listOf(ticket(thumb, "thumbnail") to thumb, ticket() to null)) {
            client { respond(entry(cap)) }.use { assertEquals(expected, it.stat("id", channel, "a/b")?.thumbnailUrl) }
        }
        val row = entry(ticket()); val tooMany = """{"items":[$row,$row]}"""
        for (body in listOf(tooMany, """{"items":[],"nextCursor":"${"a".repeat(1025)}"}""", " ".repeat(512 * 1024) + "{\"items\":[]}")) {
            client { respond(body) }.use { g -> rejected { g.children("id", channel, "node", null, 1) } }
        }
    }

    /** 局部响应不应把中途截断的前缀交给预览器；真的短文件可以读到末尾。 */
    @Test fun partialRangeMustCoverRequestedPrefixOrEndOfFile() = runBlocking {
        fun range(total: Long) = headersOf(HttpHeaders.ContentRange, "bytes 0-1/$total")
        client { respond("ab", HttpStatusCode.PartialContent, range(9)) }.use { gateway ->
            rejected { gateway.readBytes("id", channel, "a/b", 3) }
        }
        client { respond("ab", HttpStatusCode.PartialContent, range(2)) }.use { gateway ->
            val (bytes, size) = gateway.readBytes("id", channel, "a/b", 3)
            assertEquals(2L, size)
            assertEquals("ab", bytes.decodeToString())
        }
    }

    /** 非法可选缩略图只能降级该条目，不影响同页其余文件或原图入口。 */
    @Test fun incompleteThumbnailDoesNotInvalidateWholePage() = runBlocking {
        val items = """[{"id":"one","name":"1.jpg","kind":"file","thumbnailTicket":{}},
            {"id":"two","name":"2.jpg","kind":"file"}]"""
        client { respond("""{"items":$items}""") }.use { gateway ->
            val page = gateway.children("id", channel, channel, null, 2)
            assertEquals(listOf("one", "two"), page.items.map { it.id })
            assertTrue(page.items.all { it.thumbnailUrl == null })
        }
        client { respond("{}") }.use { gateway -> rejected { gateway.playbackUrl("id", channel, "a/b") } }
        Unit
    }

    /** 206 验证范围；200 对已知与未知长度均截断；未知长度恰好读满时不误判。 */
    @Test fun rangeAndIgnoredRangeReadBoundedly() = runBlocking {
        client { r ->
            assertEquals("bytes=0-2", r.headers[HttpHeaders.Range]); assertEquals("Bearer $bearer", r.headers[HttpHeaders.Authorization])
            respond("abc", HttpStatusCode.PartialContent, headersOf("Content-Range", "bytes 0-2/9"))
        }.use { assertEquals("abc" to 9L, it.readBytes("id", channel, "a/b", 3).let { (b,n) -> b.decodeToString() to n }) }
        client { respond("abcdef") }.use { g -> rejected { g.readBytes("id", channel, "a/b", 3) } }
        for ((body, total) in listOf("ab" to 2L, "abc" to 3L)) {
            client { respond(body) }.use { g ->
                val (b, n) = g.readBytes("id", channel, "a/b", 3); assertEquals(body.take(3), b.decodeToString()); assertEquals(total, n)
            }
        }
        client { respond("abcdef", headers = headersOf("Content-Length", "6")) }.use { g ->
            val (b,n) = g.readBytes("id", channel, "a/b", 3); assertEquals("abc", b.decodeToString()); assertEquals(6L,n)
        }
        for (range in listOf("bytes 1-2/9", "bytes 0-3/9", "bytes 0-2/2", "bytes 0-1/9", "bytes 0-0/*")) {
            client { respond("abc", HttpStatusCode.PartialContent, headersOf("Content-Range", range)) }.use { g ->
                rejected { g.readBytes("id", channel, "a/b", 3) }
            }
        }
    }
}
