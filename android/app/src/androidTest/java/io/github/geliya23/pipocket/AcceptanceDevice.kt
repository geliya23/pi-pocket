package io.github.geliya23.pipocket

import android.app.KeyguardManager
import android.content.Context
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.UiDevice
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import java.io.File

/** Device preconditions and failure evidence only; never dismiss app dialogs or retry tests. */
internal object AcceptanceDevice {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val device get() = UiDevice.getInstance(instrumentation)

    fun prepare() {
        // ActivityScenario.RESUMED alone does not establish an interactive, unlocked display.
        // These are explicit device setup actions, not retries of failed app assertions.
        val keyguard = instrumentation.targetContext.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
        assertFalse("Acceptance emulator must not require secure unlock", keyguard.isDeviceSecure)
        device.wakeUp()
        device.executeShellCommand("wm dismiss-keyguard")
        assertTrue("Acceptance display must be on", device.isScreenOn)
        assertFalse("Acceptance display must not be covered by keyguard", keyguard.isKeyguardLocked)
    }

    fun failure(name: String, error: Throwable, scenario: ActivityScenario<MainActivity>?) {
        try { capture(name, error, scenario) } catch (captureError: Throwable) { error.addSuppressed(captureError) }
    }

    private fun capture(name: String, error: Throwable, scenario: ActivityScenario<MainActivity>?) {
        // Called inside the test catch, BEFORE ActivityScenario.close() removes the failing UI.
        // Evidence collection must never replace the original assertion with its own exception.
        val output = InstrumentationRegistry.getArguments().getString("additionalTestOutputDir") ?: return
        val dir = File(output, "failure-diagnostics/$name")
        if (!dir.mkdirs() && !dir.isDirectory) return
        fun evidence(file: String, action: () -> Unit) {
            try { action() } catch (captureError: Throwable) {
                error.addSuppressed(captureError)
                runCatching { File(dir, "$file.error.txt").writeText(captureError.stackTraceToString()) }
            }
        }
        evidence("assertion") { File(dir, "assertion.txt").writeText(error.stackTraceToString()) }
        evidence("screen") { check(device.takeScreenshot(File(dir, "screen.png"))) }
        evidence("hierarchy") { device.dumpWindowHierarchy(File(dir, "hierarchy.xml")) }
        evidence("device") {
            val keyguard = instrumentation.targetContext.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
            File(dir, "device.txt").writeText("screenOn=${device.isScreenOn}\ncurrentPackage=${device.currentPackageName}\n" +
                "keyguardLocked=${keyguard.isKeyguardLocked}\ndeviceLocked=${keyguard.isDeviceLocked}\n" +
                "deviceSecure=${keyguard.isDeviceSecure}\n")
        }
        evidence("accessibility") {
            val automation = instrumentation.uiAutomation
            File(dir, "accessibility.txt").writeText("serviceInfo=${automation.serviceInfo}\n" +
                "activeRoot=${automation.rootInActiveWindow}\n" +
                automation.windows.joinToString("\n") { window -> "$window\nroot=${window.root}" })
        }
        evidence("activity-view-tree") {
            scenario?.onActivity { activity ->
                val root = activity.window.decorView
                val text = StringBuilder("focus=${activity.hasWindowFocus()} finishing=${activity.isFinishing} destroyed=${activity.isDestroyed}\n")
                var count = 0
                fun visit(view: View, depth: Int) {
                    if (++count > 1000) return
                    val id = if (view.id == View.NO_ID) "none" else runCatching { view.resources.getResourceName(view.id) }.getOrDefault(view.id.toString())
                    text.append("  ".repeat(depth)).append(view.javaClass.simpleName).append(" id=").append(id)
                        .append(" shown=").append(view.isShown).append(" enabled=").append(view.isEnabled)
                        .append(" size=").append(view.width).append('x').append(view.height)
                        .append(" text=").append((view as? TextView)?.text?.take(200)).append('\n')
                    if (view is ViewGroup) for (index in 0 until view.childCount) visit(view.getChildAt(index), depth + 1)
                }
                visit(root, 0)
                File(dir, "activity-view-tree.txt").writeText(text.toString())
            }
        }
        for ((namePart, command) in mapOf(
            "windows" to "dumpsys window windows", "power" to "dumpsys power",
            "activities" to "dumpsys activity activities", "accessibility-service" to "dumpsys accessibility"
        )) evidence(namePart) { File(dir, "$namePart.txt").writeText(device.executeShellCommand(command)) }
    }
}
