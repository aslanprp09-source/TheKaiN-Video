package com.thekain.video

import android.content.ContentUris
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaPlayer
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.system.Os
import android.system.OsConstants
import androidx.lifecycle.ViewModelProvider
import androidx.room.Room
import androidx.test.espresso.Espresso
import androidx.test.ext.junit.rules.ActivityScenarioRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import androidx.work.WorkManager
import com.thekain.video.data.DownloadRepository
import com.thekain.video.data.DownloadTask
import com.thekain.video.data.DownloadsDb
import com.thekain.video.domain.DirectRequest
import com.thekain.video.domain.TransferBackend
import com.thekain.video.domain.TransferError
import com.thekain.video.domain.TransferFailure
import com.thekain.video.domain.TransferState
import com.thekain.video.presentation.MainViewModel
import com.thekain.video.source.AnalysisError
import com.thekain.video.source.AnalysisFailure
import com.thekain.video.source.SourceAnalyzerFactory
import com.thekain.video.source.SourceMedia
import com.thekain.video.storage.MediaVerifier
import com.thekain.video.storage.OutputPublisher
import com.thekain.video.storage.OutputVerifier
import com.thekain.video.storage.VerifiedMedia
import com.thekain.video.transfer.DownloadEngine
import com.thekain.video.transfer.EngineResult
import com.thekain.video.transfer.TransferAdapter
import com.thekain.video.transfer.TransferAdapterFactory
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import java.io.File
import java.nio.ByteBuffer
import java.util.UUID

/** Public MDN CC0 fixture with an independently measured media oracle. */
@RunWith(AndroidJUnit4::class)
class ExternalMdnUiTest {
    private lateinit var activity: MainActivity
    private val activityRule = ActivityScenarioRule(MainActivity::class.java)
    @get:Rule val rules: RuleChain = RuleChain.outerRule(activityRule).around(UiWindowFailureRule { activity })
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val device get() = UiDevice.getInstance(instrumentation)
    private val sourceJournal get() = File(activity.filesDir, "isolated-source-evidence.jsonl")
    private val transferJournal get() = File(activity.filesDir, "isolated-transfer-evidence.jsonl")
    private val evidence get() = File(activity.filesDir, "main-external-mdn-evidence").apply { mkdirs() }

    @Test fun realHomeDownloadsPinnedMdnMp4AndRetainsPlayableHistory() = runBlocking<Unit> {
        activityRule.scenario.onActivity { activity = it }
        val graph = (activity.application as TheKaiNApp).graph
        graph.recoveryReady.await()
        val existing = graph.repository.all().map { it.id }.toSet()
        val previousAnalysis = entries(sourceJournal).size
        val previousTransfers = entries(transferJournal).size
        var id: String? = null
        try {
            UiWindowEvidence.await(activity, "external-mdn-source")
            requireNotNull(device.wait(Until.findObject(By.res("source_input")), 10_000)).text = SourceAnalyzerFactory.mdnPage
            Espresso.closeSoftKeyboard()
            UiWindowEvidence.await(activity, "external-mdn-analyze")
            requireNotNull(device.findObject(By.res("analyze_button"))).click()
            val download = requireNotNull(device.wait(Until.findObject(By.res("download_button")), 35_000))
            assertTrue("The approved MDN MP4 did not become downloadable", download.isEnabled)
            var source: SourceMedia? = null
            instrumentation.runOnMainSync {
                source = ViewModelProvider(activity)[MainViewModel::class.java].home.state.value.source
            }
            val choices = requireNotNull(source).variants
            assertEquals("Only the approved MP4 may be offered", 1, choices.size)
            val selected = choices.single()
            assertTrue(selected.downloadAllowed)
            assertEquals(SourceAnalyzerFactory.mdnVideo, selected.request.url)
            assertEquals("video/mp4", selected.request.mime)
            assertEquals(TransferBackend.ISOLATED_EXTERNAL, selected.request.backend)
            assertNull(selected.bytes)
            assertNull(selected.width)
            assertNull(selected.height)
            assertNull(selected.fps)
            assertNull(selected.videoCodec)
            assertNull(selected.audioCodec)
            val runtime = entries(sourceJournal).drop(previousAnalysis).single()
            assertEquals(0, runtime.getInt("error"))
            assertEquals(1, runtime.getInt("formats"))
            assertEquals(1, runtime.getInt("python_calls"))
            assertTrue(runtime.getBoolean("death_confirmed"))
            assertFalse(runtime.getBoolean("download_enabled"))
            assertEquals(1, runtime.getJSONObject("network").getInt("requests"))
            assertTrue(runtime.getJSONObject("network").getBoolean("exact_public_url"))
            assertTrue(device.takeScreenshot(evidence.resolve("ready.png")))

            UiWindowEvidence.await(activity, "external-mdn-download")
            requireNotNull(device.findObject(By.res("download_button"))).click()
            val completed = withTimeout(90_000) {
                while (true) {
                    val newTasks = graph.repository.all().filter { it.id !in existing }
                    assertTrue("One click created duplicate downloads", newTasks.size <= 1)
                    newTasks.singleOrNull()?.let { task ->
                        id = task.id
                        assertEquals(SourceAnalyzerFactory.mdnVideo, task.url)
                        assertEquals(TransferBackend.ISOLATED_EXTERNAL, task.backend)
                        assertNotEquals("MDN transfer failed: " + task.error, TransferState.FAILED, task.state)
                        if (task.state == TransferState.COMPLETED) return@withTimeout task
                    }
                    delay(50)
                }
                @Suppress("UNREACHABLE_CODE") error("Unreachable")
            }
            assertEquals(BYTES, completed.verifiedBytes)
            assertEquals(SHA256, completed.digest)
            assertEquals(100, completed.percent)
            assertFalse(completed.resumable)
            val transfer = entries(transferJournal).drop(previousTransfers).single()
            assertEquals(0, transfer.getInt("failure"))
            assertEquals(1, transfer.getInt("requests"))
            assertTrue(transfer.getBoolean("exact_public_url"))
            assertTrue(transfer.getBoolean("transfer_only"))
            assertTrue(transfer.getBoolean("transfer_receipt"))
            assertTrue(transfer.getBoolean("kernel_process_gone"))
            assertTrue(transfer.getBoolean("lease_clean"))
            assertFalse(transfer.getBoolean("verified_media"))
            assertNotEquals(runtime.getString("id"), transfer.getString("id"))

            activityRule.scenario.recreate()
            activityRule.scenario.onActivity { activity = it }
            UiWindowEvidence.await(activity, "external-mdn-history")
            val reopened = Room.databaseBuilder(activity, DownloadsDb::class.java, "downloads.db")
                .addMigrations(DownloadsDb.MIGRATION_1_2).build()
            try {
                assertEquals(completed, DownloadRepository(reopened).get(completed.id))
            } finally {
                reopened.close()
            }
            val uri = Uri.parse(requireNotNull(completed.outputUri))
            val publication = verifyPublication(uri)
            val digest = requireNotNull(activity.contentResolver.openInputStream(uri)).use { MediaVerifier.digest(it) }
            assertEquals(BYTES, digest.bytes)
            assertEquals(SHA256, digest.sha256)
            verifyTracks(uri)
            val player = MediaPlayer()
            try {
                player.setDataSource(activity, uri)
                player.prepare()
                assertEquals(320, player.videoWidth)
                assertEquals(240, player.videoHeight)
                assertTrue(player.duration > 0)
                player.start()
                withTimeout(10_000) { while (player.currentPosition == 0) delay(20) }
            } finally {
                player.release()
            }
            requireNotNull(device.wait(Until.findObject(By.res("nav_downloads")), 10_000)).click()
            assertTrue(device.wait(Until.hasObject(By.res("task_" + completed.id)), 10_000))
            assertTrue(device.wait(Until.hasObject(By.res("open_" + completed.id)), 10_000))
            assertTrue(device.takeScreenshot(evidence.resolve("history.png")))
            evidence.resolve("ui.json").writeText(record().put("actual_main_ui", true)
                .put("page_url", SourceAnalyzerFactory.mdnPage).put("selected_url", completed.url)
                .put("backend", completed.backend.name).put("mime", completed.mime)
                .put("only_approved_format_visible", true).put("unknown_analysis_metadata", true)
                .put("verified_bytes", digest.bytes).put("sha256", digest.sha256)
                .put("width", 320).put("height", 240).put("video_codec", "video/avc").put("audio_codec", "audio/mp4a-latm")
                .put("all_tracks_sampled", true).put("publication", publication)
                .put("playback_after_recreate", true).put("durable_history", true).put("open_action", true)
                .put("runtime", runtime).put("transfer", transfer).toString())
        } finally {
            id?.let { own ->
                withTimeout(30_000) {
                    while (WorkManager.getInstance(activity).getWorkInfosForUniqueWork("download-$own").get().any { !it.state.isFinished }) delay(50)
                }
                if (graph.repository.get(own).state == TransferState.COMPLETED) graph.removeCompleted(own, removeFile = true)
            }
        }
    }

    @Test fun reservedMdnHostRejectsSourceAliasesAndUngrantedTransfersBeforeFallback() = runBlocking<Unit> {
        activityRule.scenario.onActivity { activity = it }
        val context = instrumentation.targetContext
        // Typed rejection must happen before either the direct path or a broker session starts.
        val analysisSize = sourceJournal.length()
        val transferSize = transferJournal.length()
        val analyzer = SourceAnalyzerFactory.create(context) { throw AssertionError("MDN alias reached direct analysis") }
        val page = SourceAnalyzerFactory.mdnPage
        val media = SourceAnalyzerFactory.mdnVideo
        val ungrantedPages = listOf("$page?alternate=1", page.replace("mdn.github.io/", "mdn.github.io:443/"),
            page.substringBeforeLast('/') + "/other.html", media)
        ungrantedPages.forEach { url ->
            try {
                analyzer.analyze(url)
                fail("An ungranted MDN page was analyzed")
            } catch (failure: AnalysisFailure) {
                assertEquals(AnalysisError.UNSUPPORTED_SOURCE, failure.code)
            }
        }
        val adapter = TransferAdapterFactory.create(context) { throw AssertionError("MDN denial reached direct transfer") }
        val isolated = TransferBackend.ISOLATED_EXTERNAL
        val ungrantedTransfers = listOf(
            Triple("$media?alternate=1", "video/mp4", isolated),
            Triple(media.replace("mdn.github.io/", "mdn.github.io:443/"), "video/mp4", isolated),
            Triple(media.removeSuffix(".mp4") + ".webm", "video/webm", isolated),
            Triple(media.substringBeforeLast('/') + "/other.mp4", "video/mp4", isolated),
            Triple(media.replace("mdn.github.io/", "example.invalid/"), "video/mp4", isolated),
            Triple(media, "audio/mp4", isolated),
            Triple(media, "video/mp4", TransferBackend.ISOLATED_OWNED),
            Triple(media, "video/mp4", TransferBackend.DIRECT)
        )
        for ((url, mime, backend) in ungrantedTransfers) {
            val task = DownloadTask(UUID.randomUUID().toString(), url, "rabbit320.mp4", mime, backend = backend)
            val directory = File(context.cacheDir, "refused-mdn-" + task.id)
            val stage = File(directory, "download.part")
            try {
                adapter.fetch(task, stage, { _, _, _ -> fail("Refused transfer reported identity") },
                    { _, _ -> fail("Refused transfer reported progress") })
                fail("An ungranted MDN transfer started")
            } catch (failure: TransferFailure) {
                assertEquals(TransferError.SOURCE_POLICY, failure.code)
            }
            assertFalse("Refusal created a staging directory", directory.exists())
        }
        val recoveryRefusals = checkRecoveryMediaPin(adapter)
        assertEquals(analysisSize, sourceJournal.length())
        assertEquals(transferSize, transferJournal.length())
        evidence.resolve("grant.json").writeText(record()
            .put("analysis_refusals", ungrantedPages.size).put("transfer_refusals", ungrantedTransfers.size)
            .put("recovery_pin_refusals", recoveryRefusals)
            .put("no_fallback", true).put("no_broker_or_staging", true).toString())
    }

    private suspend fun checkRecoveryMediaPin(adapter: TransferAdapter): Int {
        val context = instrumentation.targetContext
        val db = Room.inMemoryDatabaseBuilder(context, DownloadsDb::class.java).build()
        val staging = File(context.cacheDir, "mdn-recovery-" + UUID.randomUUID())
        val repository = DownloadRepository(db)
        val noNetwork = object : TransferAdapter by adapter {
            override suspend fun fetch(task: DownloadTask, stage: File, identity: suspend (Long?, String?, Boolean) -> Unit,
                progress: suspend (Long, Long?) -> Unit): File = throw AssertionError("Recovered transfer fetched again")
        }
        val verifier = object : OutputVerifier {
            override suspend fun verify(file: File, mime: String, expected: Long?): VerifiedMedia =
                throw AssertionError("Unpinned bytes reached decoding")
        }
        val publisher = object : OutputPublisher {
            override suspend fun reserve(task: DownloadTask): String = throw AssertionError("Unpinned output reached reservation")
            override suspend fun publish(task: DownloadTask, file: File, uri: String, media: VerifiedMedia) {
                throw AssertionError("Unpinned output reached publication")
            }
            override suspend fun discardPending(task: DownloadTask) {
                throw AssertionError("Pin failure attempted a pending output deletion")
            }
        }
        val engine = DownloadEngine(repository, staging, noNetwork, verifier, publisher)
        val wrongBytes = ByteArray(BYTES.toInt())
        val recoveryCases = listOf(
            Triple(TransferState.VERIFYING, null, true),
            Triple(TransferState.PUBLISHING, "0".repeat(64), false),
            Triple(TransferState.PUBLISHING, SHA256, true)
        )
        try {
            for ((state, digest, withStage) in recoveryCases) {
                val task = repository.create(DirectRequest(SourceAnalyzerFactory.mdnVideo, "rabbit320.mp4", "video/mp4",
                    TransferBackend.ISOLATED_EXTERNAL))
                val recovered = repository.change(task.id) {
                    it.copy(state = state, verifiedBytes = if (digest == null) null else BYTES, digest = digest)
                }
                if (withStage) {
                    val file = engine.stage(recovered)
                    check(file.parentFile!!.mkdirs())
                    file.writeBytes(wrongBytes)
                }
                assertEquals(EngineResult.FAILED, engine.run(task.id))
                assertEquals(TransferError.VERIFY_FAILED, repository.get(task.id).error)
                assertNull(repository.get(task.id).outputUri)
            }
            return recoveryCases.size
        } finally {
            db.close()
            staging.deleteRecursively()
        }
    }

    private fun record() = JSONObject().put("source_commit", BuildConfig.INTERNAL_RUNTIME_SOURCE)
        .put("api", Build.VERSION.SDK_INT).put("pages", Os.sysconf(OsConstants._SC_PAGESIZE))
        .put("production_ready", false)

    private fun entries(file: File): List<JSONObject> = if (!file.isFile) emptyList() else
        file.useLines { lines -> lines.filter(String::isNotBlank).map(::JSONObject).toList() }

    private fun verifyPublication(uri: Uri): String {
        assertEquals("content", uri.scheme)
        if (Build.VERSION.SDK_INT < 29) {
            assertEquals(activity.packageName + ".files", uri.authority)
            return "app_download_file_provider"
        }
        val id = ContentUris.parseId(uri)
        assertTrue(id > 0)
        assertEquals(ContentUris.withAppendedId(MediaStore.Downloads.EXTERNAL_CONTENT_URI, id), uri)
        val columns = arrayOf(MediaStore.MediaColumns.RELATIVE_PATH, MediaStore.MediaColumns.OWNER_PACKAGE_NAME,
            MediaStore.MediaColumns.MIME_TYPE, MediaStore.MediaColumns.IS_PENDING)
        requireNotNull(activity.contentResolver.query(uri, columns, null, null, null)).use { cursor ->
            assertTrue(cursor.moveToFirst())
            assertEquals(Environment.DIRECTORY_DOWNLOADS + "/TheKaiN Video/", cursor.getString(0))
            assertEquals(activity.packageName, cursor.getString(1))
            assertEquals("video/mp4", cursor.getString(2))
            assertEquals(0, cursor.getInt(3))
        }
        return "mediastore_downloads"
    }

    private fun verifyTracks(uri: Uri) {
        val extractor = MediaExtractor()
        try {
            requireNotNull(activity.contentResolver.openFileDescriptor(uri, "r")).use { descriptor ->
                extractor.setDataSource(descriptor.fileDescriptor)
            }
            assertEquals(2, extractor.trackCount)
            val mimeTypes = mutableListOf<String>()
            for (index in 0 until extractor.trackCount) {
                val format = extractor.getTrackFormat(index)
                val mime = requireNotNull(format.getString(MediaFormat.KEY_MIME))
                mimeTypes += mime
                if (mime == "video/avc") {
                    assertEquals(320, format.getInteger(MediaFormat.KEY_WIDTH))
                    assertEquals(240, format.getInteger(MediaFormat.KEY_HEIGHT))
                }
                extractor.selectTrack(index)
            }
            assertEquals(listOf("audio/mp4a-latm", "video/avc"), mimeTypes.sorted())
            val buffer = ByteBuffer.allocate(BYTES.toInt())
            val sampled = mutableSetOf<Int>()
            while (extractor.sampleTrackIndex >= 0) {
                sampled += extractor.sampleTrackIndex
                buffer.clear()
                assertTrue(extractor.readSampleData(buffer, 0) > 0)
                if (!extractor.advance()) break
            }
            assertEquals(setOf(0, 1), sampled)
        } finally {
            extractor.release()
        }
    }

    private companion object {
        const val BYTES = 834_563L
        const val SHA256 = "d0502ba7824940e90424847cd6094c858bab778703e382a0fbb71db533e4ad30"
    }
}
