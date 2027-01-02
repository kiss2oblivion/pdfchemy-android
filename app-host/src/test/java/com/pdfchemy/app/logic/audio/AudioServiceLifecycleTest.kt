package com.pdfchemy.app.logic.audio

import android.content.Intent
import android.net.Uri
import com.pdfchemy.app.logic.OutputPolicy
import android.speech.tts.TextToSpeech
import android.speech.tts.Voice
import android.os.Bundle
import android.content.ContentProvider
import android.content.ContentValues
import android.content.pm.ProviderInfo
import android.database.Cursor
import android.os.ParcelFileDescriptor
import org.robolectric.shadows.ShadowContentResolver
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implements
import org.robolectric.annotation.Implementation
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowTextToSpeech
import java.io.File
import java.util.Locale
import java.util.UUID

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], shadows = [AudioServiceLifecycleTest.PcmTtsShadow::class])
class AudioServiceLifecycleTest {
    @org.junit.Before fun configureRegularFileMetadata() = AudioRegularFileMetadata.install()
    @org.junit.After fun clearRegularFileMetadata() = AudioRegularFileMetadata.clear()

    @Test fun `service fixture descriptors retain their regular file type`() {
        val file = File.createTempFile("audio_regular_", ".wav")
        try {
            ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_WRITE).use { descriptor ->
                val mode = android.system.Os.fstat(descriptor.fileDescriptor).st_mode
                assertTrue(android.system.OsConstants.S_ISREG(mode))
                assertFalse(android.system.OsConstants.S_ISFIFO(mode))
            }
        } finally { file.delete() }
    }

    private class OutputProvider(private val output: File) : ContentProvider() {
        override fun onCreate() = true
        override fun getType(uri: Uri) = "audio/wav"
        override fun query(uri: Uri, projection: Array<out String>?, selection: String?, args: Array<out String>?, sort: String?): Cursor? = null
        override fun insert(uri: Uri, values: ContentValues?): Uri? = null
        override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?) = 0
        override fun delete(uri: Uri, selection: String?, args: Array<out String>?) = if (output.delete()) 1 else 0
        override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
            assertEquals("wt", mode)
            return ParcelFileDescriptor.open(output, ParcelFileDescriptor.MODE_WRITE_ONLY or ParcelFileDescriptor.MODE_CREATE or ParcelFileDescriptor.MODE_TRUNCATE)
        }
    }
    @Test fun `network-only voices fail without unsafe fallback`() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val controller = Robolectric.buildService(AudioExportService::class.java).create()
        val service = controller.get(); val id = UUID.randomUUID()
        val store = AudioExportDependencies.jobStore; val staging = AudioExportDependencies.stagingManager
        try {
            store.createJob(id); staging.stageText(id, "Offline voice regression")
            val uri = Uri.parse("content://missing.test/$id")
            OutputPolicy.registerFreshCopy(uri)
            AudioExportDependencies.registerDestination(id, uri)
            ShadowTextToSpeech.addVoice(Voice("network-test", Locale.getDefault(), Voice.QUALITY_NORMAL, Voice.LATENCY_NORMAL, true, emptySet()))
            service.onStartCommand(Intent().putExtra(AudioExportService.EXTRA_JOB_ID, id.toString()), 0, 1)
            runCurrent()
            shadowOf(ShadowTextToSpeech.getLastTextToSpeechInstance()).onInitListener.onInit(TextToSpeech.SUCCESS)
            runCurrent()
            assertEquals(AudioExportState.FAILED, store.getJob(id)!!.state)
            assertTrue(store.getJob(id)!!.error!!.message!!.contains("offline voice"))
            val source = staging.getTextArtifactFile(id)
            for (attempt in 1..100) {
                runCurrent()
                if (!source.exists()) break
                Thread.sleep(10)
            }
            assertFalse("Failed export left the text artifact behind", source.exists())
        } finally {
            controller.destroy(); staging.clearJobStaging(id)
            AudioExportDependencies.forgetDestination(service, id); store.removeJob(id); Dispatchers.resetMain()
        }
    }

    @Implements(TextToSpeech::class)
    class PcmTtsShadow : ShadowTextToSpeech() {
        var lastSynthesisParameters: Bundle? = null

        @Implementation
        fun getVoice(): Voice? = currentVoice

        @Implementation
        override fun synthesizeToFile(text: CharSequence, params: Bundle, file: File, utteranceId: String): Int {
            lastSynthesisParameters = Bundle(params)
            // Deliberately NOT a WAV. The application's authoritative data must come from callbacks.
            file.writeText("arbitrary engine container; do not concatenate")
            utteranceProgressListener.onBeginSynthesis(utteranceId, 22050, 2, 1)
            utteranceProgressListener.onAudioAvailable(utteranceId, byteArrayOf(1, 2, 3, 4))
            utteranceProgressListener.onDone(utteranceId)
            return TextToSpeech.SUCCESS
        }
    }

    @Test fun `complete service pipeline publishes callback PCM rather than engine sink`() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val controller = Robolectric.buildService(AudioExportService::class.java).create()
        val service = controller.get(); val id = UUID.randomUUID()
        val store = AudioExportDependencies.jobStore; val staging = AudioExportDependencies.stagingManager
        val destination = File(service.cacheDir, "exports/service-$id.wav")
        destination.parentFile!!.mkdirs()
        try {
            store.createJob(id); staging.stageText(id, "Service pipeline regression text")
            val uri = Uri.parse("content://audio.unit.test/output.wav")
            val provider = OutputProvider(destination)
            provider.attachInfo(service, ProviderInfo().apply { authority = "audio.unit.test" })
            ShadowContentResolver.registerProviderInternal("audio.unit.test", provider)
            OutputPolicy.registerFreshCopy(uri)
            AudioExportDependencies.registerDestination(id, uri)
            ShadowTextToSpeech.addVoice(Voice("offline-test", Locale.getDefault(), Voice.QUALITY_NORMAL, Voice.LATENCY_NORMAL, false, emptySet()))
            service.onStartCommand(Intent().putExtra(AudioExportService.EXTRA_JOB_ID, id.toString()), 0, 1)
            runCurrent()
            shadowOf(ShadowTextToSpeech.getLastTextToSpeechInstance()).onInitListener.onInit(TextToSpeech.SUCCESS)
            for (attempt in 1..500) {
                runCurrent()
                if (store.getJob(id)!!.state in AudioExportJobStore.terminalStates) break
                Thread.sleep(10)
            }
            runCurrent()
            assertEquals(store.getJob(id)!!.error?.stackTraceToString(), AudioExportState.COMPLETED, store.getJob(id)!!.state)
            assertEquals(uri.toString(), store.getJob(id)!!.outputUri)
            val synthParameters = org.robolectric.shadow.api.Shadow.extract<PcmTtsShadow>(
                ShadowTextToSpeech.getLastTextToSpeechInstance()
            ).lastSynthesisParameters
            assertNotNull(synthParameters)
            assertFalse("Offline synthesis must not request the legacy network feature", synthParameters!!.containsKey("networkTts"))
            assertEquals(48L, destination.length())
            assertArrayEquals(byteArrayOf(1, 2, 3, 4), destination.readBytes().copyOfRange(44, 48))
        } finally {
            controller.destroy(); service.exportJobForTesting?.join(); staging.clearJobStaging(id); destination.delete()
            AudioExportDependencies.forgetDestination(service, id); store.removeJob(id)
            Dispatchers.resetMain()
        }
    }

    @Test fun `user cancellation stops foreground service after IO cleanup`() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val controller = Robolectric.buildService(AudioExportService::class.java).create()
        val service = controller.get()
        val id = UUID.randomUUID()
        val store = AudioExportDependencies.jobStore
        val staging = AudioExportDependencies.stagingManager
        try {
            store.createJob(id)
            val uri = Uri.parse("content://missing.test/$id")
            OutputPolicy.registerFreshCopy(uri)
            AudioExportDependencies.registerDestination(id, uri)
            staging.stageText(id, "Cancellation regression text")
            service.onStartCommand(Intent().putExtra(AudioExportService.EXTRA_JOB_ID, id.toString()), 0, 1)
            runCurrent() // Export is suspended awaiting TTS initialization.
            store.updateState(id, AudioExportState.CANCELLING)
            val deadline = System.nanoTime() + 5_000_000_000L
            while (service.exportJobForTesting?.isCompleted != true && System.nanoTime() < deadline) {
                runCurrent()
                Thread.sleep(5) // Cleanup uses the real IO dispatcher.
            }
            runCurrent()
            assertTrue("Export coroutine must finish", service.exportJobForTesting?.isCompleted == true)
            assertEquals(AudioExportState.CANCELLED, store.getJob(id)!!.state)
            assertFalse(staging.getTextArtifactFile(id).exists())
            assertTrue("Cancellation must stop the service, not just delete staging", shadowOf(service).isStoppedBySelf)
            assertTrue("Cancellation must remove the foreground notification", shadowOf(service).isForegroundStopped)
        } finally {
            controller.destroy()
            staging.clearJobStaging(id)
            AudioExportDependencies.forgetDestination(service, id)
            store.removeJob(id)
            Dispatchers.resetMain()
        }
    }

    @Test fun `media timeout aborts initializing service and cleans staged files`() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val controller = Robolectric.buildService(AudioExportService::class.java).create()
        val service = controller.get()
        val id = UUID.randomUUID()
        val store = AudioExportDependencies.jobStore
        val staging = AudioExportDependencies.stagingManager
        try {
            store.createJob(id)
            val uri = Uri.parse("content://missing.test/$id")
            OutputPolicy.registerFreshCopy(uri)
            AudioExportDependencies.registerDestination(id, uri)
            staging.stageText(id, "Timeout regression text")
            service.onStartCommand(Intent().putExtra(AudioExportService.EXTRA_JOB_ID, id.toString()), 0, 1)
            runCurrent() // Pipeline is awaiting the TTS initialization callback.
            service.onTimeout(1, 8192)
            assertEquals(AudioExportState.FAILED, store.getJob(id)!!.state)
            assertTrue(store.getJob(id)!!.error!!.message!!.contains("timed out"))
            advanceUntilIdle()
            // Cleanup uses real IO; wait for it without pretending it ran in virtual time.
            kotlinx.coroutines.withContext(Dispatchers.IO) {
                repeat(100) {
                    if (!java.io.File(service.cacheDir, "audio-export/$id").exists()) return@withContext
                    Thread.sleep(10)
                }
            }
            runCurrent()
            assertFalse(java.io.File(service.cacheDir, "audio-export/$id").exists())
        } finally {
            controller.destroy(); staging.clearJobStaging(id)
            AudioExportDependencies.forgetDestination(service, id); store.removeJob(id)
            Dispatchers.resetMain()
        }
    }

    @Test fun `service instance can run a second export after prior completion`() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val controller = Robolectric.buildService(AudioExportService::class.java).create()
        val service = controller.get()
        val firstId = UUID.randomUUID()
        val secondId = UUID.randomUUID()
        val store = AudioExportDependencies.jobStore
        val staging = AudioExportDependencies.stagingManager
        val firstFile = File(service.cacheDir, "exports/reuse-1-$firstId.wav").apply { parentFile!!.mkdirs() }
        val secondFile = File(service.cacheDir, "exports/reuse-2-$secondId.wav").apply { parentFile!!.mkdirs() }
        try {
            ShadowTextToSpeech.addVoice(Voice("offline-test", Locale.getDefault(), Voice.QUALITY_NORMAL, Voice.LATENCY_NORMAL, false, emptySet()))

            val firstUri = Uri.parse("content://audio.reuse.first/output.wav")
            val firstProvider = OutputProvider(firstFile)
            firstProvider.attachInfo(service, ProviderInfo().apply { authority = "audio.reuse.first" })
            ShadowContentResolver.registerProviderInternal("audio.reuse.first", firstProvider)
            store.createJob(firstId); staging.stageText(firstId, "First pass text")
            OutputPolicy.registerFreshCopy(firstUri); AudioExportDependencies.registerDestination(firstId, firstUri)
            service.onStartCommand(Intent().putExtra(AudioExportService.EXTRA_JOB_ID, firstId.toString()), 0, 1)
            runCurrent()
            shadowOf(ShadowTextToSpeech.getLastTextToSpeechInstance()).onInitListener.onInit(TextToSpeech.SUCCESS)
            for (attempt in 1..500) {
                runCurrent()
                if (service.exportJobForTesting?.isCompleted == true) break
                Thread.sleep(10)
            }
            runCurrent()
            assertEquals(AudioExportState.COMPLETED, store.getJob(firstId)!!.state)
            assertTrue("First export pipeline must finish before reuse", service.exportJobForTesting?.isCompleted == true)

            val secondUri = Uri.parse("content://audio.reuse.second/output.wav")
            val secondProvider = OutputProvider(secondFile)
            secondProvider.attachInfo(service, ProviderInfo().apply { authority = "audio.reuse.second" })
            ShadowContentResolver.registerProviderInternal("audio.reuse.second", secondProvider)
            store.createJob(secondId); staging.stageText(secondId, "Second pass text")
            OutputPolicy.registerFreshCopy(secondUri); AudioExportDependencies.registerDestination(secondId, secondUri)
            service.onStartCommand(Intent().putExtra(AudioExportService.EXTRA_JOB_ID, secondId.toString()), 0, 2)
            runCurrent()
            shadowOf(ShadowTextToSpeech.getLastTextToSpeechInstance()).onInitListener.onInit(TextToSpeech.SUCCESS)
            for (attempt in 1..500) {
                runCurrent()
                if (store.getJob(secondId)!!.state in AudioExportJobStore.terminalStates) break
                Thread.sleep(10)
            }
            runCurrent()
            assertEquals(store.getJob(secondId)!!.error?.stackTraceToString(), AudioExportState.COMPLETED, store.getJob(secondId)!!.state)
            assertEquals(48L, secondFile.length())
        } finally {
            controller.destroy()
            listOf(firstId, secondId).forEach { id ->
                staging.clearJobStaging(id); AudioExportDependencies.forgetDestination(service, id); store.removeJob(id)
            }
            firstFile.delete(); secondFile.delete()
            Dispatchers.resetMain()
        }
    }
}
