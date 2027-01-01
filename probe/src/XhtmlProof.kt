package ai.openclaw.app

import ai.openclaw.app.chat.ChatMessage
import ai.openclaw.app.chat.ChatMessageContent
import ai.openclaw.app.ui.chat.LINK_PREVIEW_BODY_MAX_BYTES
import ai.openclaw.app.ui.chat.LinkPreviewResult
import ai.openclaw.app.ui.chat.parseOpenGraph
import ai.openclaw.app.ui.image.SafeWebFetcher
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.Intent
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.Condition
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.UiObject2
import androidx.test.uiautomator.Until
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/** Separate test APK: seed only the two text messages; use the installed app's native previews and network. */
@RunWith(AndroidJUnit4::class)
class XhtmlProof {
  @Test
  fun previewBothLinks() =
    runBlocking<Unit> {
      val instrumentation = InstrumentationRegistry.getInstrumentation()
      val args = InstrumentationRegistry.getArguments()
      fun arg(name: String) = requireNotNull(args.getString(name)?.takeIf { it.isNotBlank() }) { "Missing $name" }
      val xUrl = arg("xUrl")
      val hUrl = arg("hUrl")
      val xTitle = arg("xTitle")
      val hTitle = arg("hTitle")
      val expectedXhtml = arg("expectedXhtml").toBooleanStrict()
      val fallback = "No preview available"
      require(xUrl != hUrl && xTitle != fallback && hTitle != fallback)
      check(BuildConfig.DEBUG)
      val app = instrumentation.targetContext.applicationContext as NodeApp
      val directory = File(app.filesDir, "xhtml-proof").apply { mkdirs() }
      val facts = JSONObject().put("revision", BuildConfig.GIT_COMMIT).put("expectedXhtml", expectedXhtml)
      instrumentation.uiAutomation.serviceInfo =
        instrumentation.uiAutomation.serviceInfo.apply {
          flags = flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
        }
      val device = UiDevice.getInstance(instrumentation)
      fun capture(name: String) {
        device.waitForIdle()
        assertEquals(app.packageName, device.currentPackageName)
        assertTrue("Could not capture $name", device.takeScreenshot(File(directory, "$name.png")))
      }

      // Independently verify both public responses on this emulator. This never reads or populates
      // the production preview store: the app makes its own requests only after UI clicks.
      suspend fun verifyEndpoint(url: String, type: String, expected: String) {
        val body =
          checkNotNull(
            SafeWebFetcher().fetch(
              originalUrl = url,
              accept = "text/html, application/xhtml+xml;q=0.9",
              allowedContentTypes = setOf(type),
              maxBytes = LINK_PREVIEW_BODY_MAX_BYTES,
              rejectOversizedBody = false,
            ),
          ) { "The emulator could not read $url as $type" }
        val metadata = parseOpenGraph(body.bytes.toString(body.charset), body.url.toString())
        val actual = (metadata as? LinkPreviewResult.Loaded)?.metadata?.title
        assertEquals("Public $type title for $url", expected, actual)
        facts.put(type, JSONObject().put("url", url).put("title", actual))
      }

      try {
        verifyEndpoint(xUrl, "application/xhtml+xml", xTitle)
        verifyEndpoint(hUrl, "text/html", hTitle)
        app.startActivity(
          Intent(app, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
            .putExtra(extraAndroidScreenshotMode, true)
            .putExtra(extraAndroidScreenshotScene, "completed-work"),
        )
        assertTrue("Native chat did not start", device.wait(Until.hasObject(By.desc("Show Sidebar")), 30000))
        val runtime = checkNotNull(app.peekRuntime())
        check(runtime.mode == NodeRuntimeMode.ScreenshotFixture)
        val chat = runtime.chat
        withTimeout(20000) {
          chat.messages.first { it.isNotEmpty() }
          chat.historyLoading.first { !it }
        }
        device.waitForIdle()
        // The fixture's default chat.history is hard-coded and does not accept custom messages.
        // Only replace its in-memory transcript, never a preview, parser, HTTP client or UI node.
        val messagesField = chat.javaClass.getDeclaredField("_messages").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        val messages = messagesField.get(chat) as MutableStateFlow<List<ChatMessage>>
        val now = System.currentTimeMillis()
        messages.value =
          listOf(xUrl, hUrl).mapIndexed { i, url ->
            ChatMessage(
              id = "link-$i",
              entryId = "link-$i",
              role = if (i == 0) "user" else "assistant",
              content = listOf(ChatMessageContent(text = url)),
              timestampMs = now + i,
            )
          }

        fun chips(): List<UiObject2> {
          val labels = device.findObjects(By.textContains("Preview · "))
          val nodes = if (labels.size == 2) labels else device.findObjects(By.descContains("Expand link preview"))
          return nodes.sortedBy { it.visibleBounds.top }
        }

        fun waitForChips() {
          assertTrue(
            "Two separate preview controls should be visible",
            device.wait(Condition<UiDevice, Boolean> { chips().size == 2 }, 15000),
          )
          device.waitForIdle()
        }

        fun expand(index: Int, expected: String, name: String) {
          waitForChips()
          assertFalse("Preview text already visible before tap", device.hasObject(By.textContains(expected)))
          chips()[index].click()
          assertTrue("$name did not expand", device.wait(Until.hasObject(By.descContains("Collapse link preview")), 10000))
          assertTrue("$name did not show '$expected'", device.wait(Until.hasObject(By.textContains(expected)), 15000))
          device.waitForIdle()
          assertFalse(device.hasObject(By.textContains("Loading preview")))
          assertTrue(device.hasObject(By.textContains(expected)))
          assertFalse(device.hasObject(By.textContains(if (expected == fallback) xTitle else fallback)))
          capture(name)
          facts.put(name, expected)
        }

        expand(0, if (expectedXhtml) xTitle else fallback, "xhtml")
        device.findObject(By.descContains("Collapse link preview")).click()
        expand(1, hTitle, "html")
        File(directory, "result.json").writeText(facts.toString(2))
      } catch (failure: Throwable) {
        runCatching { device.dumpWindowHierarchy(File(directory, "failure.xml")) }
        runCatching { capture("failure") }
        throw failure
      }
    }
}
