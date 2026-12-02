package com.thekain.video.source

import android.content.Context
import com.thekain.runtime.lab.RemoteHttpsTransport
import com.thekain.video.BuildConfig
import com.thekain.video.domain.TransferBackend
import com.thekain.video.storage.VerifiedMedia
import com.thekain.video.transfer.Connections

object SourceAnalyzerFactory {
    val ownedPage = "https://raw.githubusercontent.com/aslanprp09-source/TheKaiN-Video/${BuildConfig.INTERNAL_RUNTIME_SOURCE}/rewrite/android/app/src/androidTest/assets/owned-isolated-page.html"
    val ownedDownloadPage = "https://raw.githubusercontent.com/aslanprp09-source/TheKaiN-Video/${BuildConfig.INTERNAL_RUNTIME_SOURCE}/rewrite/android/app/src/androidTest/assets/owned-download-page.html"
    val ownedFormatsPage = "https://raw.githubusercontent.com/aslanprp09-source/TheKaiN-Video/${BuildConfig.INTERNAL_RUNTIME_SOURCE}/rewrite/android/app/src/androidTest/assets/owned-formats-page.html"
    const val ownedVideo = "https://raw.githubusercontent.com/aslanprp09-source/TheKaiN-Video/11fa103624275958f089d9566c7722fc64133094/rewrite/android/app/src/androidTest/assets/owned-sample.mp4"
    const val ownedVideo320 = "https://raw.githubusercontent.com/aslanprp09-source/TheKaiN-Video/5e3b70b75a3d70780e49e24ddbf64a10356f2c09/rewrite/android/app/src/androidTest/assets/owned-sample-320.mp4"
    internal const val mdnOrigin = "https://mdn.github.io"
    private const val mdnDirectory = "$mdnOrigin/learning-area/html/multimedia-and-embedding/video-and-audio-content"
    const val mdnPage = "$mdnDirectory/multiple-video-formats.html"
    const val mdnVideo = "$mdnDirectory/rabbit320.mp4"
    internal val mdnMedia = VerifiedMedia(834_563, "d0502ba7824940e90424847cd6094c858bab778703e382a0fbb71db533e4ad30")

    fun permitsOwnedVideo(url: String) = url == ownedVideo || url == ownedVideo320
    internal fun isMdnHost(host: String?) = host?.trimEnd('.')?.equals("mdn.github.io", ignoreCase = true) == true

    fun create(context: Context, connections: () -> Connections): SourceAnalyzer {
        val isolated by lazy { IsolatedSourceAnalyzer(context, RemoteHttpsTransport.Policy.publicOrigins(setOf("https://raw.githubusercontent.com"))) }
        val mdn by lazy { IsolatedSourceAnalyzer(context, RemoteHttpsTransport.Policy.publicExactUrl(mdnOrigin, mdnPage)) }
        return SourceAnalyzer { input ->
            val source = SourceUrls.parse(input)
            when (source.toString()) {
                ownedPage -> isolated.analyze(input)
                ownedDownloadPage, ownedFormatsPage -> isolated.analyze(input).let { media ->
                    // Extractor metadata is a declaration, never a grant. Only the exact immutable
                    // owned fixtures are granted, after verified worker retirement.
                    media.copy(variants = media.variants.map { variant ->
                        val granted = variant.request.url == ownedVideo || input.trim() == ownedFormatsPage && variant.request.url == ownedVideo320
                        if (!granted) variant else variant.copy(downloadAllowed = true,
                            request = variant.request.copy(backend = TransferBackend.ISOLATED_OWNED))
                    })
                }
                mdnPage -> mdn.analyze(input).let { media ->
                    val variant = media.variants.singleOrNull { it.request.url == mdnVideo }
                        ?: throw AnalysisFailure(AnalysisError.NO_FORMATS)
                    media.copy(variants = listOf(variant.copy(downloadAllowed = true,
                        request = variant.request.copy(backend = TransferBackend.ISOLATED_EXTERNAL))))
                }
                else -> {
                    if (isMdnHost(source.host)) throw AnalysisFailure(AnalysisError.UNSUPPORTED_SOURCE)
                    val direct = connections()
                    HttpsSourceAnalyzer(Connections { url ->
                        if (isMdnHost(url.host)) throw AnalysisFailure(AnalysisError.UNSUPPORTED_SOURCE)
                        direct.open(url)
                    }).analyze(input)
                }
            }
        }
    }
}
