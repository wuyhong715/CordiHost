package io.github.cordihost

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.net.Uri
import android.os.Process
import android.os.SystemClock
import android.view.KeyEvent
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.core.content.IntentCompat
import androidx.lifecycle.Lifecycle
import androidx.test.platform.app.InstrumentationRegistry
import androidx.webkit.WebViewFeature
import io.github.cordihost.host.Access
import io.github.cordihost.host.Backend
import io.github.cordihost.host.HostApplication
import io.github.cordihost.host.IncomingShare
import io.github.cordihost.host.NetworkMode
import io.github.cordihost.host.Phase
import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicReference
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class HostIntegrationTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val host get() = (context.applicationContext as HostApplication).controller

    @Test
    fun missingShizukuStillGivesAnInteractiveAppUidPty() {
        compose.waitUntil(15000) { host.state.value.access == Access.MISSING }
        compose.onNodeWithText("打开终端").performScrollTo().assertIsDisplayed()
        captureRenderedScreen("home.png")
        verifyResources()
        compose.onNodeWithText("打开终端").performClick()
        compose.waitUntil(20000) { host.state.value.phase in setOf(Phase.ACTIVE, Phase.FAILED) }
        assertEquals(host.state.value.error, Phase.ACTIVE, host.state.value.phase)
        assertEquals(Backend.NATIVE, host.state.value.backend)
        assertEquals("BusyBox", host.state.value.localShell)
        compose.waitUntil(15000) {
            compose.onAllNodesWithContentDescription("终端视图").fetchSemanticsNodes().isNotEmpty()
        }
        val root = compose.activity.window.decorView
        val ready = AtomicReference("false")
        compose.waitUntil(15000) {
            compose.runOnUiThread {
                webView(root)?.evaluateJavascript("Boolean(window.output)", ready::set)
            }
            ready.get() == "true"
        }
        val result = File(context.filesDir, "home/pty-check.txt")
        if (result.exists()) assertTrue(result.delete())
        compose.runOnUiThread {
            // Exercise xterm -> origin-checked message listener -> PTY -> persistent HOME.
            webView(root)!!.evaluateJavascript(
                "term.paste('id -u > pty-check.txt; tty >> pty-check.txt; stty size >> pty-check.txt; echo READY-\\'\\'PTY; uname -m\\r')",
                null
            )
        }
        compose.waitUntil(12000) { result.exists() && result.readLines().size >= 3 }
        val lines = result.readLines()
        assertEquals(Process.myUid().toString(), lines[0])
        assertTrue(lines[1].startsWith("/dev/pts/"))
        assertTrue(lines[2].split(" ").all { it.toInt() > 0 })
        awaitVisible("READY-PTY")
        val run = host.state.value.runId
        compose.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
        assertEquals(Phase.ACTIVE, host.state.value.phase)
        compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        compose.activityRule.scenario.recreate()
        awaitVisible("READY-PTY")
        verifyTerminalReportsOnRestore()
        assertEquals(run, host.state.value.runId)
        verifyNativeTabs(lines[1])
        verifyProjectTools()
        captureRenderedScreen("terminal.png")
        verifyBridge()
        roundTrip(checkNotNull(host.activeFiles))
        compose.onNodeWithContentDescription("文件交换").performClick()
        compose.waitUntil(15000) { host.exchange.state.value.items.any { it.name == "测试项目 01.bin" } }
        compose.onNodeWithText("测试项目 01.bin").assertIsDisplayed()
        captureRenderedScreen("exchange.png")
        compose.onNodeWithText("关闭").performClick()
        verifyIncomingText()
        compose.onNodeWithContentDescription("返回工作区").performClick()
        compose.onNodeWithText("进入终端").performClick()
        compose.onNodeWithContentDescription("停止会话").performClick()
        compose.onNodeWithText("停止").performClick()
        compose.waitUntil(10000) { host.state.value.phase == Phase.IDLE }
        assertTrue(result.exists())
    }

    // A foreground reader (e.g. a running agent) must not get old cursor
    // replies as keystrokes when Android reconstructs the terminal screen.
    private fun verifyTerminalReportsOnRestore() {
        val result = File(context.filesDir, "home/replies-${SystemClock.elapsedRealtime()}.txt")
        fun paste(line: String) {
            val root = compose.activity.window.decorView
            compose.runOnUiThread {
                checkNotNull(webView(root)).evaluateJavascript("term.paste('$line\\r')", null)
            }
        }
        try {
            val read = "IFS= read -r value; printf '%s\\n' \"\$value\" >> ${result.name}"
            compose.runOnUiThread {
                host.keys("stty -echo; printf '\\033[6n'; echo DSR-''FIRST; $read; " +
                    "echo DSR-''WAIT; $read; printf '\\033[6n'; echo DSR-''LAST; $read; " +
                    "stty echo; echo DSR-''DONE\r")
            }
            awaitVisible("DSR-FIRST")
            paste("")
            awaitVisible("DSR-WAIT")
            compose.activityRule.scenario.recreate()
            awaitVisible("DSR-WAIT")
            paste("typed")
            awaitVisible("DSR-LAST")
            paste("")
            awaitVisible("DSR-DONE")
            val lines = result.readLines()
            val reply = Regex("\u001b\\[\\d+;\\d+R")
            assertEquals(3, lines.size)
            assertTrue("live cursor reply", reply.matches(lines[0]))
            assertEquals("typed", lines[1])
            assertTrue("new query after replay", reply.matches(lines[2]))
            android.util.Log.i("CordiCheck", "Restored PTY without repeating terminal replies")
        } finally {
            result.delete()
        }
    }

    private fun verifyNativeTabs(firstPty: String) {
        val run = host.state.value.runId
        val first = host.terminal
        fun command(text: String) = compose.runOnUiThread { host.keys("$text\r") }
        fun selected(id: Int, vararg ids: Int) {
            val selectedTab = hasText("终端 $id") and isSelected()
            compose.waitUntil(20000) {
                val tabs = host.tabs.value
                tabs.selectedId == id && tabs.items == ids.toList() && !tabs.opening && tabs.closing == null &&
                    compose.onAllNodes(selectedTab).fetchSemanticsNodes().size == 1
            }
            assertEquals(Phase.ACTIVE, host.state.value.phase)
            assertEquals(run, host.state.value.runId)
            compose.onNode(selectedTab).assertIsDisplayed()
        }
        fun shortcut(code: Int, shift: Boolean = false) {
            val activity = compose.activity
            compose.runOnUiThread {
                val view = checkNotNull(webView(activity.window.decorView))
                assertTrue(view.requestFocus())
                val now = SystemClock.uptimeMillis()
                val meta = KeyEvent.META_CTRL_ON or (if (shift) KeyEvent.META_SHIFT_ON else 0)
                val down = KeyEvent(now, now, KeyEvent.ACTION_DOWN, code, 0, meta)
                assertTrue(activity.dispatchKeyEvent(down))
                activity.dispatchKeyEvent(KeyEvent.changeAction(down, KeyEvent.ACTION_UP))
            }
        }

        // Leave the first shell blocked on its own PTY. Split output markers
        // so an echoed command line cannot satisfy the WebView checks.
        selected(1, 1)
        command("cd Share && echo ONE-''WAIT && read reply && echo ONE-\$reply-\${PWD##*/}")
        awaitVisible("ONE-WAIT")
        compose.onNodeWithContentDescription("新建终端").performClick()
        selected(2, 1, 2)
        val second = host.terminal
        assertNotSame(first, second)
        command("tty && echo TWO-\${PWD##*/}")
        awaitVisible("TWO-home")

        // With three terminals the two directions have distinct destinations.
        shortcut(KeyEvent.KEYCODE_T, shift = true)
        selected(3, 1, 2, 3)
        command("echo THREE-''OK")
        awaitVisible("THREE-OK")
        shortcut(KeyEvent.KEYCODE_TAB, shift = true)
        selected(2, 1, 2, 3)
        awaitVisible("TWO-home")
        shortcut(KeyEvent.KEYCODE_TAB)
        selected(3, 1, 2, 3)
        awaitVisible("THREE-OK")
        verifyTerminalBurst()
        compose.onNodeWithContentDescription("关闭当前终端").performClick()
        compose.onNodeWithText("关闭终端").performClick()
        selected(2, 1, 2)
        assertSame(second, host.terminal)
        awaitVisible("TWO-home")

        compose.onNode(hasScrollToIndexAction() and hasAnyDescendant(hasText("终端 2"))).performScrollToIndex(0)
        compose.onNodeWithText("终端 1").performClick()
        selected(1, 1, 2)
        assertSame(first, host.terminal)
        command("DONE")
        awaitVisible("ONE-DONE-Share")
        // The original PTY can exit. Exercise the rest of the workspace
        // (tools, file sharing and agent bridge) from the surviving PTY.
        command("exit")
        selected(2, 2)
        assertSame(second, host.terminal)
        awaitVisible("TWO-home")
        val history = checkNotNull(second.after(0)).second.toString(Charsets.UTF_8)
        val secondPty = checkNotNull(Regex("/dev/pts/\\d+").find(history)).value
        assertNotEquals(firstPty, secondPty)
        assertTrue(history.contains("TWO-home"))
        assertFalse(history.contains("ONE-DONE-Share") || history.contains("THREE-OK"))
        android.util.Log.i("CordiCheck", "Verified independent native PTYs, shortcuts and first-shell exit")
    }

    /** Exercise the real native PTY and xterm parser with more than one
     * 32 KiB block. Check every row, including UTF-8 split across writes. */
    private fun verifyTerminalBurst() {
        val root = compose.activity.window.decorView
        fun evaluate(script: String): String {
            val result = AtomicReference<String?>()
            compose.runOnUiThread { checkNotNull(webView(root)).evaluateJavascript(script, result::set) }
            compose.waitUntil(12000) { result.get() != null }
            return checkNotNull(result.get())
        }
        val binary = WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_ARRAY_BUFFER)
        assertEquals("true", evaluate("""
            (() => {
                const forward = window.output;
                window.burst = { binary: 0, text: 0 };
                window.output = data => {
                    burst[data instanceof ArrayBuffer ? 'binary' : 'text']++;
                    forward(data);
                };
                return true;
            })()
        """.trimIndent()))
        val start = SystemClock.elapsedRealtime()
        compose.runOnUiThread {
            host.keys("awk 'BEGIN {for (i=0;i<2048;i++) printf \"CH-%04d-中文-abcdef\\n\",i}' && echo CH-''DONE\r")
        }
        awaitVisible("CH-DONE")
        val elapsed = SystemClock.elapsedRealtime() - start
        val result = JSONObject(evaluate("""
            (() => {
                const buffer = term.buffer.active;
                let rows = 0;
                for (let i = 0; i < buffer.length; i++) {
                    const text = buffer.getLine(i).translateToString(true);
                    if (text === 'CH-' + String(rows).padStart(4, '0') + '-中文-abcdef') rows++;
                }
                return { rows, binary: burst.binary, text: burst.text };
            })()
        """.trimIndent()))
        assertEquals(2048, result.getInt("rows"))
        assertTrue(result.getInt(if (binary) "binary" else "text") >= 2)
        assertEquals(0, result.getInt(if (binary) "text" else "binary"))
        android.util.Log.i("CordiCheck", "Native PTY burst to visible marker: ${elapsed}ms $result")

        // Reload this very WebView. A new JS document has a fresh sequence
        // and needs a complete replay, even with the same PTY and View.
        compose.runOnUiThread { checkNotNull(webView(root)).reload() }
        val reloaded = AtomicReference("false")
        compose.waitUntil(15000) {
            compose.runOnUiThread {
                webView(root)?.evaluateJavascript(
                    "Boolean(window.output) && !window.burst && document.body.innerText.includes('CH-DONE')",
                    reloaded::set
                )
            }
            reloaded.get() == "true"
        }
    }

    private fun verifyResources() {
        val initial = host.state.value
        compose.runOnUiThread { host.networkMode(NetworkMode.INTERNET) }
        compose.onNodeWithContentDescription("环境设置").performClick()
        compose.waitUntil(12000) {
            compose.onAllNodesWithText("手机可用空间", substring = true).fetchSemanticsNodes().isNotEmpty()
        }
        captureRenderedScreen("resources.png")
        compose.onNodeWithText("单核").performClick()
        compose.onNodeWithText("系统磁盘").performClick()
        compose.onNodeWithText("1 TiB").performScrollTo().performClick()
        compose.onNodeWithText("仅 HTTPS").performScrollTo().performClick()
        assertEquals(1, host.state.value.cpuCount)
        assertEquals(1024, host.state.value.diskGiB)
        assertEquals(NetworkMode.HTTPS, host.state.value.networkMode)
        compose.runOnUiThread {
            host.cpu(initial.cpuCount)
            host.diskSize(initial.diskGiB)
            host.networkMode(initial.networkMode)
        }
        compose.onNodeWithContentDescription("返回工作区").performClick()
    }

    private fun verifyBridge() {
        fun checkCommand(command: String, expected: String) {
            val result = File.createTempFile("bridge-", ".txt", File(context.filesDir, "home"))
            try {
                compose.runOnUiThread { host.keys("($command) > " + result.name + " 2>&1\r") }
                compose.waitUntil(12000) { result.readText().contains(expected) }
            } finally {
                result.delete()
            }
        }
        checkCommand("cordi status", "NATIVE")
        checkCommand("cordi dirs", "访问权限")
        compose.onNodeWithContentDescription("Agent 与目录").performClick()
        compose.onNodeWithContentDescription("允许本次会话访问 Android 工具").performClick()
        compose.onNodeWithText("本次会话已开启").assertIsDisplayed()
        captureRenderedScreen("agent.png")
        checkCommand("cordi dirs", "directories")
        checkCommand("""echo '{"jsonrpc":"2.0","id":42,"method":"tools/call","params":{"name":"android_dirs"}}' | cordi mcp""", "directories")
        verifyHandoff()
        compose.onNodeWithContentDescription("允许本次会话访问 Android 工具").performClick()
        checkCommand("cordi dirs", "访问权限")
        compose.onNodeWithContentDescription("返回").performClick()
    }

    private fun verifyHandoff() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val source = File.createTempFile("report-", ".txt", File(context.filesDir, "home/Share"))
        source.writeText("temporary read-only copy")
        val chooser = AtomicReference<Intent?>()
        val monitor = object : Instrumentation.ActivityMonitor() {
            override fun onStartActivity(intent: Intent): Instrumentation.ActivityResult? {
                if (intent.action != Intent.ACTION_CHOOSER) return null
                chooser.set(intent)
                return Instrumentation.ActivityResult(Activity.RESULT_CANCELED, null)
            }
        }
        instrumentation.addMonitor(monitor)
        try {
            compose.runOnUiThread { host.keys("cordi send interrupted\r") }
            compose.waitUntil(12000) { host.agent.activity.value?.prompt != null }
            compose.runOnUiThread { host.keys("\u0003") }
            compose.waitUntil(10000) { host.agent.activity.value == null }
            assertNull(chooser.get())
            compose.runOnUiThread { host.keys("cordi share " + source.name + "\r") }
            compose.waitUntil(12000) { host.agent.activity.value?.prompt != null }
            compose.onNodeWithText("分享文件给其他应用？").assertIsDisplayed()
            assertNull(chooser.get())
            compose.onNodeWithText("允许本次").performClick()
            compose.waitUntil(12000) { chooser.get() != null && host.agent.activity.value == null }
            val intent = checkNotNull(IntentCompat.getParcelableExtra(chooser.get()!!, Intent.EXTRA_INTENT, Intent::class.java))
            assertEquals(Intent.ACTION_SEND, intent.action)
            assertEquals(Intent.FLAG_GRANT_READ_URI_PERMISSION, intent.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION)
            assertEquals(0, intent.flags and (Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION))
            val uri = checkNotNull(IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java))
            assertEquals("content", uri.scheme)
            assertEquals(context.packageName + ".handoff", uri.authority)
            assertEquals(uri, intent.clipData!!.getItemAt(0).uri)
            val copy = context.contentResolver.openInputStream(uri)!!.bufferedReader().use { it.readText() }
            assertEquals(source.readText(), copy)
        } finally {
            instrumentation.removeMonitor(monitor)
            source.delete()
        }
    }

    private fun verifyIncomingText() {
        val text = "Android 传入文本"
        val incoming = Intent(context, MainActivity::class.java).setAction(Intent.ACTION_SEND)
            .setType("text/plain").putExtra(Intent.EXTRA_TEXT, text)
        for (uri in listOf("file:///data/any", "content://other.app/private", "content://io.github.cordihost.handoff/shared")) {
            assertNull(IncomingShare.parse(context, Intent(incoming).putExtra(Intent.EXTRA_STREAM, Uri.parse(uri))))
        }
        val folder = File(context.filesDir, "home/Share")
        fun imported() = folder.listFiles().orEmpty().filter { it.name.startsWith("shared-") }
        val before = imported()
        // Exercise the existing singleTop instance without changing the launch
        // intent that ActivityScenario uses to track its lifecycle.
        val activity = compose.activity
        val original = activity.intent
        compose.runOnUiThread {
            InstrumentationRegistry.getInstrumentation().callActivityOnNewIntent(activity, incoming)
            activity.intent = original
        }
        compose.waitUntil(10000) { compose.onAllNodesWithText("导入").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText(text, substring = true).assertIsDisplayed()
        captureRenderedScreen("incoming.png")
        assertEquals(before, imported())
        compose.onNodeWithText("导入").assertIsEnabled().performSemanticsAction(SemanticsActions.OnClick) {
            assertTrue(it.invoke())
        }
        try {
            compose.waitUntil(15000) {
                val status = host.exchange.state.value
                status.working == null && (status.failed || imported().size > before.size)
            }
            val status = host.exchange.state.value
            assertFalse(status.message, status.failed)
            assertTrue(status.message, status.message?.startsWith("已导入 ~/Share/shared-") == true)
        } catch (failure: Throwable) {
            captureDiagnostic("incoming-debug.png")
            val status = host.exchange.state.value
            throw AssertionError("Import: ${status.working} ${status.message} count=${imported().size}", failure)
        }
        assertEquals(text, (imported() - before.toSet()).single().readText())
        android.util.Log.i("CordiCheck", "Verified approved incoming text in Share")
        compose.onNodeWithText("关闭").performClick()
    }

    private fun awaitVisible(expected: String) {
        val root = compose.activity.window.decorView
        val output = AtomicReference("false")
        compose.waitUntil(12000) {
            compose.runOnUiThread {
                webView(root)?.evaluateJavascript(
                    "Boolean(window.output) && root.clientHeight > 100 && document.body.innerText.includes('$expected')",
                    output::set
                )
            }
            output.get() == "true"
        }
    }

    private fun verifyProjectTools() {
        val home = File(context.filesDir, "home")
        val project = Files.createTempDirectory(home.toPath(), "project-").toFile()
        try {
            val checks = listOf(
                "git init -q -b main", "echo cordihost > note", "git add note",
                "git -c user.name=Test -c user.email=test@example.org commit -qm local-commit",
                "git log -1 --format=%s", "rg cordihost note", "curl --version",
                "test -x \"\$GIT_EXEC_PATH/git-remote-https\""
            ).joinToString(" && ")
            val command = "(cd ${project.name} && ($checks) > check.log 2>&1; echo \$? > done)"
            compose.runOnUiThread { host.keys("$command\r") }
            val done = File(project, "done")
            compose.waitUntil(30000) { done.length() > 0 }
            val log = File(project, "check.log").readText()
            assertEquals(log, "0", done.readText().trim())
            assertTrue(log, log.contains("local-commit") && log.contains("cordihost") && log.contains("curl "))
            compose.runOnUiThread {
                host.keys("clear\runame -m\rid -u\rtty\rstty size\rgit --version\rrg --version | head -1\r")
            }
            awaitVisible("ripgrep ")
        } finally {
            project.deleteRecursively()
        }
    }
}
