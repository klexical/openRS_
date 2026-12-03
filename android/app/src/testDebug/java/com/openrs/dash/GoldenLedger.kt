package com.openrs.dash

import java.io.File

/**
 * The goldens the screenshot tests compare or record in this run: one empty file per golden's name under
 * `build/tmp/goldens-written/`. After a full `testDebugUnitTest` run, `app/build.gradle.kts` fails when
 * `src/testDebug/screenshots/` holds a file no test wrote here. The privacy scan passes a plain PNG in that folder
 * without a reviewer's OK because a screenshot test renders it from demo data (Q240); this keeps that true for every
 * file there. A file per name rather than a set in memory: Robolectric loads each test class in its own class loader.
 */
object GoldenLedger {
    /** Relative to the module, the working folder of the unit tests, as the goldens' own paths are. */
    private const val DIR = "build/tmp/goldens-written"

    /** Call with the path a golden is captured to, right after the capture. */
    fun written(golden: String) {
        val dir = File(DIR).apply { mkdirs() }
        File(dir, File(golden).name).createNewFile()
    }
}
