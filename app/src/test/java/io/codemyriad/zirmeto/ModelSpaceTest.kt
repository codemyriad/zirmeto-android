package io.codemyriad.zirmeto

import io.codemyriad.zirmeto.adapters.usableModelBytes
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ModelSpaceTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun firstInstallCanCheckSpaceBeforeCreatingTheModelRoot() {
        val root = folder.root.resolve("fresh/models")
        assertTrue(root.usableModelBytes() > 0L)
        assertFalse(root.exists())
    }
}
