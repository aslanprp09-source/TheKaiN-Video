package com.thekain.video.transfer

import android.content.Context
import com.thekain.runtime.lab.RemoteHttpsTransport
import com.thekain.video.data.DownloadTask
import com.thekain.video.domain.*
import com.thekain.video.source.SourceAnalyzerFactory
import com.thekain.video.storage.VerifiedMedia
import java.io.File
import java.net.URI

object TransferAdapterFactory {
    fun create(context: Context, connections: () -> Connections) = object : TransferAdapter {
        override fun expectedMedia(task: DownloadTask): VerifiedMedia? {
            val permitted = when (task.backend) {
                TransferBackend.DIRECT -> !SourceAnalyzerFactory.isMdnHost(runCatching { URI(task.url).host }.getOrNull())
                TransferBackend.ISOLATED_OWNED -> task.mime == "video/mp4" && SourceAnalyzerFactory.permitsOwnedVideo(task.url)
                TransferBackend.ISOLATED_EXTERNAL -> task.mime == "video/mp4" && task.url == SourceAnalyzerFactory.mdnVideo
            }
            if (!permitted) throw TransferFailure(TransferError.SOURCE_POLICY)
            return SourceAnalyzerFactory.mdnMedia.takeIf { task.backend == TransferBackend.ISOLATED_EXTERNAL }
        }

        override suspend fun fetch(task: DownloadTask, stage: File,
            identity: suspend (Long?, String?, Boolean) -> Unit, progress: suspend (Long, Long?) -> Unit): File {
            val expected = expectedMedia(task)
            if (task.backend == TransferBackend.DIRECT) {
                val direct = connections()
                return DirectTransfer(Connections { url ->
                    if (SourceAnalyzerFactory.isMdnHost(url.host)) throw TransferFailure(TransferError.SOURCE_POLICY)
                    direct.open(url)
                }).fetch(task, stage, identity, progress)
            }
            val policy = if (expected == null) RemoteHttpsTransport.Policy.publicOrigins(setOf("https://raw.githubusercontent.com"))
                else RemoteHttpsTransport.Policy.publicExactUrl(SourceAnalyzerFactory.mdnOrigin, SourceAnalyzerFactory.mdnVideo)
            return IsolatedProgressiveTransfer(context, policy, expectedBytes = expected?.bytes).fetch(task, stage, identity, progress)
        }
    }
}
