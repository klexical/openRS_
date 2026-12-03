package com.openrs.dash.testing

import android.os.Looper
import org.robolectric.Shadows.shadowOf

/**
 * For a test that composes a page with Room reads (GARAGE: the latest saved drive, #708): those answer from Room's own
 * threads in real time, so a test that destroys its activity at once can leave an answer to arrive at the main looper
 * after the test, and the next composing test starts with the Compose dispatcher's message dropped (#618; the build log's
 * "Compose main dispatcher repaired" line names the test that left it). Call this before the teardown: it gives the
 * answers a quarter of a second of real time, running the main looper as they come.
 */
fun awaitIoAnswers() = repeat(5) {
    Thread.sleep(50)
    shadowOf(Looper.getMainLooper()).idle()
}
