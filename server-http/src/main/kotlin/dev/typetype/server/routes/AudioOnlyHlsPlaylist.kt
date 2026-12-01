package dev.typetype.server.routes

import dev.typetype.server.models.ErrorResponse
import dev.typetype.server.models.ExtractionResult
import dev.typetype.server.services.Mp4Segment
import dev.typetype.server.services.Mp4SegmentIndex
import dev.typetype.server.services.ProxyService
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.Locale
import kotlin.math.ceil

internal fun buildAudioOnlyHlsPlaylist(
    sourceUri: String,
    initEnd: Long,
    parts: List<Mp4Segment>,
): String {
    val targetDuration = maxOf(1, parts.maxOf { ceil(it.seconds).toInt() })
    return buildString {
        append("#EXTM3U\n")
        append("#EXT-X-VERSION:7\n")
        append("#EXT-X-TARGETDURATION:").append(targetDuration).append('\n')
        append("#EXT-X-MEDIA-SEQUENCE:0\n")
        append("#EXT-X-PLAYLIST-TYPE:VOD\n")
        append("#EXT-X-INDEPENDENT-SEGMENTS\n")
        append("#EXT-X-MAP:URI=\"").append(sourceUri).append("\",BYTERANGE=\"").append(initEnd + 1L).append("@0\"\n")
        for (part in parts) {
            val length = part.range.last - part.range.first + 1L
            append("#EXTINF:").append(String.format(Locale.US, "%.3f", part.seconds)).append(",\n")
            append("#EXT-X-BYTERANGE:").append(length).append('@').append(part.range.first).append('\n')
            append(sourceUri).append('\n')
        }
        append("#EXT-X-ENDLIST\n")
    }
}

internal suspend fun ApplicationCall.respondAudioOnlyHls(
    rawToken: String,
    source: AudioOnlySourceResolution,
    proxyService: ProxyService,
) {
    when (val result = source.result) {
        is ExtractionResult.Success -> {
            val stream = result.data.stream
            if (!isSegmentedBilibiliAudio(source.token.videoUrl, stream)) {
                respond(HttpStatusCode.UnprocessableEntity, ErrorResponse("No audio-only stream is available", "no_playable_streams"))
                return
            }
            when (val fetched = proxyService.pipe(stream.url, "bytes=0-${stream.indexEnd}", null).ensureProgressiveAudio()) {
                is ExtractionResult.Success -> {
                    val proxy = fetched.data
                    val headerBytes = try {
                        proxy.stream.use { it.readBytes() }
                    } finally {
                        proxy.close()
                    }
                    val parts = if (proxy.status in 200..299) {
                        Mp4SegmentIndex.timeline(headerBytes, stream.indexStart)
                    } else {
                        null
                    }
                    if (parts.isNullOrEmpty()) {
                        respond(HttpStatusCode.BadGateway, ErrorResponse("The audio index could not be read"))
                        return
                    }
                    response.headers.append(HttpHeaders.CacheControl, "no-store")
                    val sourceUri = "source?token=${URLEncoder.encode(rawToken, StandardCharsets.UTF_8)}"
                    respondText(
                        buildAudioOnlyHlsPlaylist(sourceUri, stream.initEnd, parts),
                        ContentType.parse("application/vnd.apple.mpegurl"),
                        HttpStatusCode.OK,
                    )
                }
                is ExtractionResult.BadRequest, is ExtractionResult.Failure -> {
                    respond(HttpStatusCode.BadGateway, ErrorResponse("The audio index could not be read"))
                }
            }
        }
        is ExtractionResult.BadRequest -> respond(HttpStatusCode.BadRequest, ErrorResponse(result.message, result.code))
        is ExtractionResult.Failure -> respond(HttpStatusCode.UnprocessableEntity, ErrorResponse(result.message, result.code))
    }
}
