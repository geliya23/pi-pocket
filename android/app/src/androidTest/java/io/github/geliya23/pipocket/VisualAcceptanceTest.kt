package io.github.geliya23.pipocket

import android.content.Context
import android.content.res.Configuration
import android.view.View
import android.widget.EditText
import androidx.appcompat.app.AppCompatDelegate
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.Direction
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/** Offline visual smoke test: all network input is deliberately rejected before any socket call. */
@RunWith(AndroidJUnit4::class)
class VisualAcceptanceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val device by lazy { UiDevice.getInstance(instrumentation) }
    private val targetContext: Context get() = instrumentation.targetContext
    // AGP pulls this directory before UTP uninstalls both APKs; app-private files would be lost.
    private val screenshots by lazy {
        val output = requireNotNull(InstrumentationRegistry.getArguments().getString("additionalTestOutputDir"))
        File(output, "screenshots").apply { check(mkdirs() || isDirectory) }
    }
    private var scenario: ActivityScenario<MainActivity>? = null
    private var previousFontScale: String? = null

    @Before fun prepare() {
        targetContext.getSharedPreferences("connection-v1", Context.MODE_PRIVATE).edit().clear().commit()
        screenshots.listFiles()?.forEach { it.delete() }
        instrumentation.runOnMainSync { AppCompatDelegate.setDefaultNightMode(AppCompatDelegate.MODE_NIGHT_NO) }
    }

    @After fun close() {
        scenario?.close()
        previousFontScale?.let { scale ->
            device.executeShellCommand(if (scale == "null") "settings delete system font_scale" else "settings put system font_scale $scale")
        }
        instrumentation.runOnMainSync { AppCompatDelegate.setDefaultNightMode(AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM) }
    }

    @Test fun offlineChineseOnboardingDiagnosticsAndConversationScreenshots() {
        try {
            AcceptanceDevice.prepare()
            scenario = ActivityScenario.launch(MainActivity::class.java)
            waitFor(By.res(targetContext.packageName, "emptyState"))
            assertTrue("First launch should show an empty state", device.hasObject(By.res(targetContext.packageName, "emptyState")))
            waitFor(By.text("把你的 Pi，装进口袋"))
            shot("01-first-launch-light.png")

            device.findObject(By.res(targetContext.packageName, "settings")).click()
            waitFor(By.text("连接与设置"))
            assertTrue("Settings must be Chinese", device.hasObject(By.text("服务器地址")))
            assertTrue(device.hasObject(By.text("连接令牌")))
            shot("02-settings-light.png")

            // Invalid remote cleartext origin is rejected by local validation; no real token or network is used.
            val fields = device.findObjects(By.clazz(EditText::class.java.name))
            assertTrue("Settings should expose host and token fields", fields.size >= 2)
            fields[0].setText("http://example.com")
            fields[1].setText("offline-fake-token")
            scrollTo(By.text("检测当前输入"))
            device.findObject(By.text("检测当前输入")).click()
            waitFor(By.textContains("远程服务器必须使用 HTTPS"), 3_000)
            val visible = device.findObjects(By.clazz(android.widget.TextView::class.java.name)).joinToString(" ") { it.text ?: "" }
            assertTrue("Invalid address reason must be visible", visible.contains("HTTPS") || visible.contains("地址") || visible.contains("失败") || visible.contains("无法"))
            assertFalse("Never save the fake token during diagnostics", targetContext.getSharedPreferences("connection-v1", Context.MODE_PRIVATE).contains("encrypted"))
            shot("03-settings-invalid-address.png")
            device.pressBack()
            waitFor(By.res(targetContext.packageName, "diagnostics"))

            device.findObject(By.res(targetContext.packageName, "diagnostics")).click()
            waitFor(By.text("连接检测"))
            assertTrue(device.hasObject(By.textContains("检测")))
            shot("04-diagnostics-light.png")
            device.pressBack()
            waitFor(By.res(targetContext.packageName, "emptyState"))
            instrumentation.waitForIdleSync()

            // Inject bounded, explicitly labelled local demo rows; no server/session or token is involved.
            scenario?.onActivity { activity ->
                val list = activity.findViewById<RecyclerView>(R.id.messages)
                activity.findViewById<View>(R.id.emptyState).visibility = View.GONE
                activity.findViewById<View>(R.id.emptyScroll).visibility = View.GONE
                list.adapter = ChatAdapter().also { adapter ->
                    adapter.submitList(listOf(
                        ChatRow("demo-user", "user", "请给我一个简短的发布清单。"),
                        ChatRow("demo-assistant", "assistant", "## 发布清单\n\n1. 检查签名\n2. 运行测试\n\n`./gradlew connectedDebugAndroidTest`"),
                        ChatRow("demo-tool", "shell", "输出已折叠：\n$ git status --short", tool = true, running = false),
                        ChatRow("demo-followup", "assistant", "已完成。以上是**本地演示数据**，没有连接服务器。")
                    ))
                }
            }
            instrumentation.waitForIdleSync()
            waitFor(By.textContains("发布清单"))
            assertTrue("Injected demo conversation should render", device.hasObject(By.textContains("发布清单")))
            shot("05-chat-demo-light.png")

            // Close before changing the global mode: avoid competing automatic and explicit recreations.
            scenario?.close()
            scenario = null
            instrumentation.runOnMainSync { AppCompatDelegate.setDefaultNightMode(AppCompatDelegate.MODE_NIGHT_YES) }
            instrumentation.waitForIdleSync()
            scenario = ActivityScenario.launch(MainActivity::class.java)
            waitFor(By.text("把你的 Pi，装进口袋"))
            scenario?.onActivity { activity ->
                assertTrue("Dark baseline must actually use night resources", activity.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES)
            }
            shot("06-first-launch-dark.png")

            // Real system Dynamic Type and IME, not a resized preview of a screenshot.
            scenario?.close(); scenario = null
            previousFontScale = device.executeShellCommand("settings get system font_scale").trim()
            device.executeShellCommand("settings put system font_scale 1.3")
            instrumentation.runOnMainSync { AppCompatDelegate.setDefaultNightMode(AppCompatDelegate.MODE_NIGHT_NO) }
            instrumentation.waitForIdleSync()
            scenario = ActivityScenario.launch(MainActivity::class.java)
            waitFor(By.text("把你的 Pi，装进口袋"))
            scenario?.onActivity { activity ->
                assertTrue("Large-font resources must really be active", activity.resources.configuration.fontScale >= 1.29f)
                val mode = activity.findViewById<android.widget.Spinner>(R.id.sendMode).selectedView as android.widget.TextView
                assertTrue("Selected send mode must fit horizontally, not merely have nonzero bounds",
                    mode.paint.measureText(mode.text.toString()) <= mode.width - mode.compoundPaddingLeft - mode.compoundPaddingRight + 1)
                assertTrue("Selected send mode must grow for the scaled line height",
                    mode.height >= mode.lineHeight + mode.compoundPaddingTop + mode.compoundPaddingBottom)
            }
            shot("07-native-large-text.png")
            device.findObject(By.res(targetContext.packageName, "prompt")).click()
            assertTrue("Keyboard must collapse summary instead of hiding editor controls",
                device.wait(Until.gone(By.res(targetContext.packageName, "connectionPanel")), 5_000))
            for (id in listOf("prompt", "attach", "commands", "sendMode", "send")) {
                val control = device.findObject(By.res(targetContext.packageName, id))
                assertTrue("Editor control must remain visible with large text and IME: $id",
                    control != null && control.visibleBounds.width() > 0 && control.visibleBounds.height() > 0)
            }
            shot("08-native-large-text-keyboard.png")
            device.pressBack()
            waitFor(By.res(targetContext.packageName, "connectionPanel"))
        } catch (error: Throwable) {
            AcceptanceDevice.failure("visual-offline", error, scenario)
            throw error
        }
    }

    private fun scrollTo(selector: androidx.test.uiautomator.BySelector) {
        repeat(4) {
            if (device.hasObject(selector)) return
            device.findObject(By.scrollable(true))?.scroll(Direction.DOWN, 0.5f)
            instrumentation.waitForIdleSync()
        }
        waitFor(selector)
    }

    private fun waitFor(selector: androidx.test.uiautomator.BySelector, timeout: Long = 5_000) {
        assertTrue("Timed out waiting for $selector", device.wait(Until.hasObject(selector), timeout))
    }
    private fun shot(name: String) {
        instrumentation.waitForIdleSync()
        assertTrue("Screenshot failed: $name", device.takeScreenshot(File(screenshots, name)))
    }
}
