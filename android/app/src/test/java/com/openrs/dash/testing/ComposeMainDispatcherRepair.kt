package com.openrs.dash.testing

import android.os.Handler
import android.view.Choreographer
import org.robolectric.pluginapi.TestEnvironmentLifecyclePlugin
import kotlin.coroutines.ContinuationInterceptor
import kotlin.coroutines.CoroutineContext

/**
 * #618: puts back the Compose main dispatcher's queued work when Robolectric dropped it between two tests.
 *
 * Compose runs recomposition and the global snapshot's apply notifications on one process-wide dispatcher,
 * `AndroidUiDispatcher.Main`, created once per Robolectric sandbox. To run work it posts one message to the main looper
 * and one frame callback, and sets a flag so it does not post again until that message runs. Robolectric clears the main
 * looper's queue at the end of every test. When a test ends with that message still queued (a snapshot write from a
 * background thread shortly before the end, or a test that never idles the main looper), the message is gone but the flag
 * stays set: the dispatcher never posts again, and every later Compose test in the same JVM stops recomposing after a
 * state write (dialogs never open, messages never show, screenshots differ). Which test it hits depends on timing, so a
 * different set of Compose classes failed on each red run, and the next run passed.
 *
 * At the start of every test, before the application exists, a set flag means its message was dropped (Robolectric clears
 * the queue again after this hook, so posting here would be lost too). This clears the flags and runs the work that was
 * waiting, as the dropped message would have; frame work waits for the next dispatch, which now posts again. A real device
 * never clears its looper, so this changes nothing the app does.
 * `ComposeMainDispatcherRepairTest` holds the red case. Registered beside [CrashHandlerReset] in
 * `META-INF/services/org.robolectric.pluginapi.TestEnvironmentLifecyclePlugin`; loaded once per sandbox.
 *
 * Reads the dispatcher's private fields (Compose UI 1.9.x). A Compose update that renames them fails every test here with
 * the message below, rather than letting the stall come back unseen.
 */
class ComposeMainDispatcherRepair : TestEnvironmentLifecyclePlugin {
    override fun onSetupApplicationState() {
        val dispatcher = mainDispatcher() ?: return
        val cls = dispatcher.javaClass
        val lock = field(cls, "lock").get(dispatcher)
        synchronized(lock) {
            val trampolined = field(cls, "scheduledTrampolineDispatch")
            val frame = field(cls, "scheduledFrameDispatch")
            if (!trampolined.getBoolean(dispatcher) && !frame.getBoolean(dispatcher)) return
            repairs++
            // In this test's own output: the test that ran before this one in the JVM left the dropped work
            System.err.println("ComposeMainDispatcherRepair: the Compose main dispatcher's message was dropped after the previous test; repaired")
            trampolined.setBoolean(dispatcher, false)
            frame.setBoolean(dispatcher, false)
        }
        // Outside the lock, as the dispatcher's own callback does: run the continuations that were waiting (the global
        // snapshot's apply loop among them). Frame work waits for the next dispatch, which now posts again.
        try {
            cls.getDeclaredMethod("performTrampolineDispatch").apply { isAccessible = true }.invoke(dispatcher)
        } catch (e: NoSuchMethodException) {
            throw IllegalStateException("$DISPATCHER has no performTrampolineDispatch(): update ComposeMainDispatcherRepair (#618)", e)
        }
    }

    companion object {
        private const val DISPATCHER = "androidx.compose.ui.platform.AndroidUiDispatcher"

        /** How many tests in this sandbox started with dropped dispatcher work (read by the regression test). */
        @Volatile var repairs = 0
            private set

        /** The main dispatcher, or null while no test in this sandbox has used Compose on the main thread yet. */
        private fun mainDispatcher(): Any? {
            val cls = try {
                Class.forName(DISPATCHER, false, ComposeMainDispatcherRepair::class.java.classLoader)
            } catch (_: ClassNotFoundException) {
                return null
            }
            val main = field(cls, "Main\$delegate").get(null) as Lazy<*>
            if (!main.isInitialized()) return null
            return (main.value as CoroutineContext)[ContinuationInterceptor]
                ?: error("$DISPATCHER.Main has no dispatcher: update ComposeMainDispatcherRepair for this Compose version")
        }

        private fun field(cls: Class<*>, name: String) = try {
            cls.getDeclaredField(name).apply { isAccessible = true }
        } catch (e: NoSuchFieldException) {
            throw IllegalStateException("$DISPATCHER has no field '$name': update ComposeMainDispatcherRepair (#618) for this Compose version", e)
        }
    }
}
