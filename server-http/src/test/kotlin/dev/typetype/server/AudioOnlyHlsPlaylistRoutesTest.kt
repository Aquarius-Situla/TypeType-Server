package dev.typetype.server

import dev.typetype.server.models.ExtractionResult
import dev.typetype.server.models.ProxyResponse
import dev.typetype.server.routes.audioOnlyContractRoutes
import dev.typetype.server.routes.audioOnlySourceRoutes
import dev.typetype.server.routes.buildAudioOnlyHlsPlaylist
import dev.typetype.server.services.AudioOnlyMediaTokenService
import dev.typetype.server.services.Mp4Segment
import dev.typetype.server.services.ProxyService
import dev.typetype.server.services.StreamService
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.install
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import io.mockk.coEvery
import io.mockk.mockk
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream
import java.nio.ByteBuffer

class AudioOnlyHlsPlaylistRoutesTest {
    private val streamService: StreamService = mockk()
    private val proxyService: ProxyService = mockk()
    private val tokenService = AudioOnlyMediaTokenService("test-secret")

    @Test
    fun `buildAudioOnlyHlsPlaylist formats fMP4 byte-range VOD playlist`() {
        val playlist = buildAudioOnlyHlsPlaylist(
            sourceUri = "source?token=a",
            initEnd = 799L,
            parts = listOf(
                Mp4Segment(900L..1899L, 9.98),
                Mp4Segment(1900L..2399L, 4.5),
            ),
        )

        assertTrue(playlist.startsWith("#EXTM3U\n"))
        assertTrue(playlist.contains("#EXT-X-VERSION:7\n"))
        assertTrue(playlist.contains("#EXT-X-TARGETDURATION:10\n"))
        assertTrue(playlist.contains("#EXT-X-PLAYLIST-TYPE:VOD\n"))
        assertTrue(playlist.contains("#EXT-X-MAP:URI=\"source?token=a\",BYTERANGE=\"800@0\"\n"))
        assertTrue(playlist.contains("#EXTINF:9.980,\n#EXT-X-BYTERANGE:1000@900\nsource?token=a\n"))
        assertTrue(playlist.contains("#EXTINF:4.500,\n#EXT-X-BYTERANGE:500@1900\nsource?token=a\n"))
        assertTrue(playlist.endsWith("#EXT-X-ENDLIST\n"))
    }

    @Test
    fun `GET audio-only hls serves fMP4 playlist for segmented Bilibili audio`() = testApplication {
        val initSize = 64
        val sidx = sidx(version = 0, firstOffset = 0, timescale = 16_000, entries = listOf(100 to 32_000, 200 to 8_000))
        val headerBytes = ByteArray(initSize) + sidx
        val audio = testAudioStream(
            url = BILIBILI_AUDIO_URL,
            bitrate = 128,
            itag = 30232,
            initEnd = (initSize - 1).toLong(),
            indexStart = initSize.toLong(),
            indexEnd = (headerBytes.size - 1).toLong(),
        )
        coEvery { streamService.getStreamInfo(any()) } returns ExtractionResult.Success(
            testStreamResponse(audioStreams = listOf(audio))
        )
        coEvery { proxyService.pipe(BILIBILI_AUDIO_URL, "bytes=0-${audio.indexEnd}", null) } returns ExtractionResult.Success(
            ProxyResponse(
                status = 206,
                contentType = "audio/mp4",
                contentLength = headerBytes.size.toLong(),
                contentRange = "bytes 0-${headerBytes.size - 1}/10000",
                acceptRanges = "bytes",
                stream = ByteArrayInputStream(headerBytes),
                close = {},
            )
        )
        installRoutes()

        val contract = client.get("/streams/audio-only?url=https://www.bilibili.com/video/BV1test")
        val hlsPath = Regex("\"src\":\"([^\"]+)\"").find(contract.bodyAsText())!!.groupValues[1]
        val hlsResponse = client.get(hlsPath)
        val playlist = hlsResponse.bodyAsText()
        val dataStart = headerBytes.size.toLong()

        assertEquals(HttpStatusCode.OK, hlsResponse.status)
        assertEquals("application/vnd.apple.mpegurl", hlsResponse.headers[HttpHeaders.ContentType]?.substringBefore(";"))
        assertEquals("no-store", hlsResponse.headers[HttpHeaders.CacheControl])
        assertTrue(playlist.contains("BYTERANGE=\"$initSize@0\""))
        assertTrue(playlist.contains("#EXTINF:2.000,\n#EXT-X-BYTERANGE:100@$dataStart\nsource?token="))
        assertTrue(playlist.contains("#EXTINF:0.500,\n#EXT-X-BYTERANGE:200@${dataStart + 100}\nsource?token="))
    }

    @Test
    fun `GET audio-only hls validates token and rejects corrupt sidx`() = testApplication {
        val audio = testAudioStream(
            url = BILIBILI_AUDIO_URL,
            bitrate = 128,
            itag = 30232,
            initEnd = 63L,
            indexStart = 64L,
            indexEnd = 127L,
        )
        coEvery { streamService.getStreamInfo(any()) } returns ExtractionResult.Success(
            testStreamResponse(audioStreams = listOf(audio))
        )
        coEvery { proxyService.pipe(BILIBILI_AUDIO_URL, "bytes=0-127", null) } returns ExtractionResult.Success(
            ProxyResponse(
                status = 206,
                contentType = "audio/mp4",
                contentLength = 128,
                contentRange = "bytes 0-127/10000",
                acceptRanges = "bytes",
                stream = ByteArrayInputStream(ByteArray(128)),
                close = {},
            )
        )
        installRoutes()

        assertEquals(HttpStatusCode.BadRequest, client.get("/streams/audio-only/hls").status)
        assertEquals(HttpStatusCode.Unauthorized, client.get("/streams/audio-only/hls?token=invalid").status)

        val token = tokenService.createToken(null, "https://www.bilibili.com/video/BV1test", false, null, 30232, null)
        assertEquals(HttpStatusCode.BadGateway, client.get("/streams/audio-only/hls?token=$token").status)
    }

    private fun io.ktor.server.testing.ApplicationTestBuilder.installRoutes(): Unit = application {
        install(ContentNegotiation) { json() }
        routing {
            audioOnlyContractRoutes(streamService, tokenService, proxyService = proxyService)
            audioOnlySourceRoutes(streamService, proxyService, tokenService)
        }
    }

    private fun sidx(version: Int, firstOffset: Long, timescale: Int, entries: List<Pair<Int, Int>>): ByteArray {
        val timing = if (version == 0) 8 else 16
        val size = 8 + 4 + 8 + timing + 4 + entries.size * 12
        val buffer = ByteBuffer.allocate(size)
        buffer.putInt(size).put("sidx".toByteArray())
        buffer.put(version.toByte()).put(ByteArray(3))
        buffer.putInt(1).putInt(timescale)
        if (version == 0) buffer.putInt(0).putInt(firstOffset.toInt()) else buffer.putLong(0).putLong(firstOffset)
        buffer.putShort(0).putShort(entries.size.toShort())
        entries.forEach { (bytes, duration) -> buffer.putInt(bytes).putInt(duration).putInt(0x90000000.toInt()) }
        return buffer.array()
    }

    private companion object {
        const val BILIBILI_AUDIO_URL = "https://upos-hz-mirrorakam.akamaized.net/audio.m4s"
    }
}
