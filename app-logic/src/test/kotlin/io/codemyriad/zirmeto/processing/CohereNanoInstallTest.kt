package io.codemyriad.zirmeto.processing

import io.codemyriad.zirmeto.core.Failure
import io.codemyriad.zirmeto.core.UserFacingException
import io.codemyriad.zirmeto.core.models.ModelCatalog
import io.codemyriad.zirmeto.core.models.ModelDescriptor
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.concurrent.CountDownLatch

/** The explicit Settings download of Cohere Transcribe 2 Nano (D-1341), over a fake store: no network, no files. */
@OptIn(ExperimentalCoroutinesApi::class)
class CohereNanoInstallTest {
    private class FakeStore(
        override val runtimeAvailable: Boolean = true,
        val installed: MutableSet<ModelDescriptor> = mutableSetOf(),
        var free: Long = Long.MAX_VALUE,
        var failWith: ((ModelDescriptor) -> Exception?) = { null },
    ) : CohereNanoStore {
        val fetched = mutableListOf<String>()
        var sessions = 0
        val progress = mutableListOf<Pair<Long, Boolean>>()

        override fun ready(model: ModelDescriptor) = model in installed

        override fun usableBytes() = free

        override fun installBlocking(model: ModelDescriptor, progress: (Long, Boolean) -> Unit) {
            fetched += model.id
            progress(model.downloadBytes / 2, false)
            failWith(model)?.let { throw it }
            progress(model.downloadBytes, true)
            this.progress += model.downloadBytes to true
            installed += model
        }

        override fun <T> session(block: () -> T): T {
            sessions++
            return block()
        }
    }

    private fun TestScope.install(store: FakeStore): CohereNanoInstall {
        val dispatcher = StandardTestDispatcher(testScheduler)
        return CohereNanoInstall(store, this, dispatcher)
    }

    @Test fun bundledFirstUseNeedsOnlyDecodedSpaceAndDoesNotInstallTwice() = runTest {
        val decoded = ModelCatalog.COHERE_NANO.artifactBytes + ModelCatalog.VAD.artifactBytes
        val store = FakeStore(free = decoded + io.codemyriad.zirmeto.core.models.ArtifactFetcher.SLACK_BYTES)
        val cohere = CohereNanoInstall(store, this, StandardTestDispatcher(testScheduler), bundled = true)
        repeat(2) { assertEquals(CohereNanoStatus.Ready, cohere.refresh()) }
        assertEquals(listOf(ModelCatalog.VAD_DIST_ID, ModelCatalog.COHERE_NANO_DIST_ID), store.fetched)
        assertEquals(1, store.sessions)
    }

    @Test fun bundledInstallCanRetryAfterFreeingSpace() = runTest {
        val store = FakeStore(free = 0L)
        val cohere = CohereNanoInstall(store, this, StandardTestDispatcher(testScheduler), bundled = true)
        assertEquals(CohereNanoStatus.Failed(Failure.SPACE), cohere.refresh())
        assertTrue(store.fetched.isEmpty())
        store.free = Long.MAX_VALUE
        assertEquals(CohereNanoStatus.Ready, cohere.refresh())
    }

    @Test fun aPhoneWithoutTheRuntimeOffersNothing() = runTest {
        val store = FakeStore(runtimeAvailable = false)
        val cohere = install(store)
        assertEquals(CohereNanoStatus.Unavailable, cohere.refresh())
        assertNull(cohere.install())
        advanceUntilIdle()
        assertTrue(store.fetched.isEmpty())
        assertEquals(false, cohere.readyBlocking())
    }

    @Test fun downloadInstallsTheDetectorThenTheModelInOneSession() = runTest {
        val store = FakeStore()
        val cohere = install(store)
        assertEquals(CohereNanoStatus.NotDownloaded, cohere.refresh())
        cohere.install()
        advanceUntilIdle()
        assertEquals(listOf(ModelCatalog.VAD_DIST_ID, ModelCatalog.COHERE_NANO_DIST_ID), store.fetched)
        assertEquals(1, store.sessions)
        assertEquals(CohereNanoStatus.Ready, cohere.status.value)
        assertTrue(cohere.readyBlocking())
        // Done: a second press does nothing.
        assertNull(cohere.install())
    }

    @Test fun anInstalledDetectorIsNotFetchedAgain() = runTest {
        val store = FakeStore(installed = mutableSetOf(ModelCatalog.VAD))
        val cohere = install(store)
        cohere.refresh()
        cohere.install()
        advanceUntilIdle()
        assertEquals(listOf(ModelCatalog.COHERE_NANO_DIST_ID), store.fetched)
    }

    @Test fun aFailedDetectorFailsTheInstallAndIsNotReady() = runTest {
        val store = FakeStore(
            failWith = { if (it == ModelCatalog.VAD) UserFacingException(Failure.DOWNLOAD) else null },
        )
        val cohere = install(store)
        cohere.refresh()
        cohere.install()
        advanceUntilIdle()
        assertEquals(CohereNanoStatus.Failed(Failure.DOWNLOAD), cohere.status.value)
        assertEquals(false, cohere.readyBlocking())
        assertTrue(ModelCatalog.VAD !in store.installed)
    }

    @Test fun missingDetectorWithInstalledModelIsNotReadyAndRepairsOnlyDetector() = runTest {
        val store = FakeStore(installed = mutableSetOf(ModelCatalog.COHERE_NANO))
        val cohere = install(store)
        assertEquals(CohereNanoStatus.NotDownloaded, cohere.refresh())
        assertEquals(false, cohere.readyBlocking())
        cohere.install()
        advanceUntilIdle()
        assertEquals(listOf(ModelCatalog.VAD_DIST_ID), store.fetched)
        assertEquals(CohereNanoStatus.Ready, cohere.status.value)
        assertTrue(cohere.readyBlocking())
    }

    @Test fun aFailedModelIsShownUntilTheNextDownload() = runTest {
        var fail = true
        val store = FakeStore(
            failWith = { if (it == ModelCatalog.COHERE_NANO && fail) UserFacingException(Failure.VERIFY) else null },
        )
        val cohere = install(store)
        cohere.refresh()
        cohere.install()
        advanceUntilIdle()
        assertEquals(CohereNanoStatus.Failed(Failure.VERIFY), cohere.status.value)
        // A refresh does not hide the failure while the model is still missing.
        assertEquals(CohereNanoStatus.Failed(Failure.VERIFY), cohere.refresh())
        fail = false
        cohere.install()
        advanceUntilIdle()
        assertEquals(CohereNanoStatus.Ready, cohere.status.value)
    }

    @Test fun notEnoughSpaceFailsBeforeAnyByte() = runTest {
        val store = FakeStore(free = ModelCatalog.COHERE_NANO.installBytes)
        val cohere = install(store)
        cohere.refresh()
        cohere.install()
        advanceUntilIdle()
        assertEquals(CohereNanoStatus.Failed(Failure.SPACE), cohere.status.value)
        assertTrue(store.fetched.isEmpty())
    }

    @Test fun cancelBeforeTheFirstDownloadByteAllowsRetry() = runTest {
        val store = FakeStore()
        val cohere = install(store)
        cohere.refresh()
        cohere.install()
        cohere.cancel()
        advanceUntilIdle()
        assertEquals(CohereNanoStatus.NotDownloaded, cohere.status.value)
        assertTrue(store.fetched.isEmpty())
        cohere.install()
        advanceUntilIdle()
        assertEquals(CohereNanoStatus.Ready, cohere.status.value)
    }

    @Test fun cancelDuringDownloadRestoresStateAndAllowsRetry() = runTest {
        for (error in listOf(UserFacingException(Failure.CANCELLED), IOException("socket closed"))) {
            val started = CompletableDeferred<Unit>()
            val release = CountDownLatch(1)
            val store = FakeStore(installed = mutableSetOf(ModelCatalog.VAD), failWith = {
                started.complete(Unit)
                try {
                    release.await()
                    null
                } catch (_: InterruptedException) {
                    error
                }
            })
            val cohere = CohereNanoInstall(store, this, Dispatchers.IO)
            val job = requireNotNull(cohere.install())
            try {
                started.await()
                assertEquals(CohereNanoStatus.Downloading(50), cohere.status.value)
                cohere.cancel()
                job.join()
            } finally {
                release.countDown()
            }
            assertEquals(CohereNanoStatus.NotDownloaded, cohere.status.value)
            store.failWith = { null }
            requireNotNull(cohere.install()).join()
            assertEquals(CohereNanoStatus.Ready, cohere.status.value)
        }
    }

    @Test fun aCancelledDownloadReturnsToNotDownloaded() = runTest {
        val store = FakeStore(
            failWith = { if (it == ModelCatalog.COHERE_NANO) UserFacingException(Failure.CANCELLED) else null },
        )
        val cohere = install(store)
        cohere.refresh()
        cohere.install()
        advanceUntilIdle()
        assertEquals(CohereNanoStatus.NotDownloaded, cohere.status.value)
    }
}
