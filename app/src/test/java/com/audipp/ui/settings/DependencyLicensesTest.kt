package com.audipp.ui.settings

import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DependencyLicensesTest {
    @Test
    fun debugBuildAlsoShowsDebugDependencies() {
        val catalog = "library:main:1\tApache-2.0\tall\nlibrary:tool:1\tMIT License\tdebug"
        val main = DependencyLicense("library:main:1", "Apache-2.0")
        val tool = DependencyLicense("library:tool:1", "MIT License")

        assertEquals(listOf(main), readDependencyLicenses(false) { catalog.reader().buffered() })
        assertEquals(listOf(main, tool), readDependencyLicenses(true) { catalog.reader().buffered() })
    }

    @Test
    fun emptyCatalogDiffersFromAnUnreadableOrMalformedCatalog() {
        assertEquals(emptyList<DependencyLicense>(), readDependencyLicenses(true) { "".reader().buffered() })
        assertNull(readDependencyLicenses(true) { throw IOException() })
        assertNull(readDependencyLicenses(true) { "library:main:1\t\tall".reader().buffered() })
    }
}
