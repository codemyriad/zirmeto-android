package io.codemyriad.zirmeto.processing

import io.codemyriad.zirmeto.core.models.ModelCatalog
import io.codemyriad.zirmeto.core.models.ModelDescriptor
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Observational readiness probe for Cohere Transcribe 2 Nano (downloads are owned by ModelInstallOwner). */
class CohereNanoInstallTest {
    private class FakeStore(
        override val runtimeAvailable: Boolean = true,
        val installed: MutableSet<ModelDescriptor> = mutableSetOf(),
    ) : CohereNanoStore {
        val fetched = mutableListOf<String>()

        override fun ready(model: ModelDescriptor) = model in installed

        override fun usableBytes() = Long.MAX_VALUE

        override fun installBlocking(model: ModelDescriptor, progress: (Long, Boolean) -> Unit) {
            fetched += model.id
            installed += model
        }
    }

    private fun TestScope.probe(store: FakeStore): CohereNanoInstall =
        CohereNanoInstall(store, StandardTestDispatcher(testScheduler))

    @Test fun refreshNeverDownloadsOrExtracts() = runTest {
        val store = FakeStore()
        val cohere = probe(store)
        repeat(2) { assertEquals(CohereNanoStatus.NotDownloaded, cohere.refresh()) }
        assertTrue(store.fetched.isEmpty())
        assertFalse(cohere.readyBlocking())
    }

    @Test fun refreshReusesExistingVerifiedInstallWithZeroTransfer() = runTest {
        val store = FakeStore(installed = mutableSetOf(ModelCatalog.COHERE_NANO, ModelCatalog.VAD))
        val cohere = probe(store)
        assertEquals(CohereNanoStatus.Ready, cohere.refresh())
        assertTrue(cohere.readyBlocking())
        assertTrue(store.fetched.isEmpty())
    }

    @Test fun aPhoneWithoutTheRuntimeReportsUnavailable() = runTest {
        val store = FakeStore(runtimeAvailable = false)
        val cohere = probe(store)
        assertEquals(CohereNanoStatus.Unavailable, cohere.refresh())
        assertTrue(store.fetched.isEmpty())
        assertFalse(cohere.readyBlocking())
    }

    @Test fun missingDetectorWithInstalledModelIsNotReady() = runTest {
        val store = FakeStore(installed = mutableSetOf(ModelCatalog.COHERE_NANO))
        val cohere = probe(store)
        assertEquals(CohereNanoStatus.NotDownloaded, cohere.refresh())
        assertFalse(cohere.readyBlocking())
        store.installed += ModelCatalog.VAD
        assertEquals(CohereNanoStatus.Ready, cohere.refresh())
        assertTrue(cohere.readyBlocking())
    }
}
