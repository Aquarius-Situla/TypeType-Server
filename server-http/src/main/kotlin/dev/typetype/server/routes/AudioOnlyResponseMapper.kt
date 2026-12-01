package dev.typetype.server.routes

import dev.typetype.server.models.AudioOnlyStreamResponse
import dev.typetype.server.models.AudioStreamItem
import dev.typetype.server.models.ExtractionResult
import dev.typetype.server.services.AudioOnlyMediaTokenService
import dev.typetype.server.services.AudioOnlyStreamKind
import dev.typetype.server.services.AudioOnlyStreamSelection
import dev.typetype.server.services.PublicHlsManifestTokenService
import java.net.URI
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

internal fun isBilibiliHost(url: String): Boolean {
    val host = runCatching { URI(url).host?.lowercase() }.getOrNull() ?: return false
    return host == "bilibili.com" || host.endsWith(".bilibili.com") || host == "b23.tv" || host.endsWith(".b23.tv")
}

internal fun isSegmentedBilibiliAudio(url: String, stream: AudioStreamItem): Boolean =
    isBilibiliHost(url) && stream.initEnd > 0L && stream.indexEnd > stream.indexStart && stream.indexStart > stream.initEnd

internal fun AudioOnlyStreamSelection.toResponse(
    tokenService: AudioOnlyMediaTokenService,
    hlsTokenService: PublicHlsManifestTokenService?,
    userId: String?,
    url: String,
    preferOriginal: Boolean,
    preferredLocale: String?,
): ExtractionResult<AudioOnlyStreamResponse> {
    val token = tokenService.createToken(userId, url, preferOriginal, preferredLocale, stream.itag, stream.audioTrackId)
    val segmentedBilibili = kind == AudioOnlyStreamKind.Progressive && isSegmentedBilibiliAudio(url, stream)
    val src = when {
        segmentedBilibili -> "/streams/audio-only/hls?token=${encode(token)}"
        kind == AudioOnlyStreamKind.Progressive -> "/streams/audio-only/source?token=${encode(token)}"
        kind == AudioOnlyStreamKind.Hls -> hlsTokenService?.createPath(stream.url)
            ?: return ExtractionResult.Failure("No audio-only stream is available", "no_playable_streams")
        kind == AudioOnlyStreamKind.Dash -> stream.manifestUrl?.let { audioOnlyDashManifest(it) }
            ?: return ExtractionResult.Failure("No audio-only stream is available", "no_playable_streams")
        kind == AudioOnlyStreamKind.SabrHls -> stream.manifestUrl?.let { audioOnlySabrHlsManifest(it, token) }
            ?: return ExtractionResult.Failure("No audio-only stream is available", "no_playable_streams")
        else -> return ExtractionResult.Failure("No audio-only stream is available", "no_playable_streams")
    }
    return ExtractionResult.Success(AudioOnlyStreamResponse(
        src = src,
        kind = if (segmentedBilibili) AudioOnlyStreamKind.Hls.apiValue else kind.apiValue,
        mimeType = when {
            segmentedBilibili -> HLS_MIME_TYPE
            kind == AudioOnlyStreamKind.Hls || kind == AudioOnlyStreamKind.SabrHls -> HLS_MIME_TYPE
            kind == AudioOnlyStreamKind.Dash -> DASH_MIME_TYPE
            else -> stream.mimeType
        },
        codec = stream.codec,
        bitrate = stream.bitrate,
        contentLength = stream.contentLength.takeIf { !segmentedBilibili && kind == AudioOnlyStreamKind.Progressive && it > 0 },
        duration = response.duration.takeIf { it > 0 },
    ))
}

private fun encode(value: String): String = URLEncoder.encode(value, StandardCharsets.UTF_8)

private fun audioOnlyDashManifest(manifestUrl: String): String =
    manifestUrl + if (manifestUrl.contains("?")) "&audioOnly=true" else "?audioOnly=true"

private fun audioOnlySabrHlsManifest(manifestUrl: String, token: String): String {
    val separator = if (manifestUrl.contains("?")) "&" else "?"
    return "$manifestUrl${separator}audioOnly=true&format=hls&audioToken=${encode(token)}"
}

private const val HLS_MIME_TYPE = "application/vnd.apple.mpegurl"
private const val DASH_MIME_TYPE = "application/dash+xml"
