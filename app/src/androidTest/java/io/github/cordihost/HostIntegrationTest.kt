package io.github.cordihost

import android.os.Process
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.lifecycle.Lifecycle
import androidx.test.platform.app.InstrumentationRegistry
import io.github.cordihost.host.Access
import io.github.cordihost.host.Backend
import io.github.cordihost.host.HostApplication
import io.github.cordihost.host.Phase
import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicReference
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
        assertEquals(run, host.state.value.runId)
        verifyProjectTools()
        captureRenderedScreen("terminal.png")
        verifyBridge()
        roundTrip(checkNotNull(host.activeFiles))
        compose.onNodeWithContentDescription("文件交换").performClick()
        compose.waitUntil(15000) { host.exchange.state.value.items.any { it.name == "测试项目 01.bin" } }
        compose.onNodeWithText("测试项目 01.bin").assertIsDisplayed()
        captureRenderedScreen("exchange.png")
        compose.onNodeWithText("关闭").performClick()
        compose.onNodeWithContentDescription("返回工作区").performClick()
        compose.onNodeWithText("进入终端").performClick()
        compose.onNodeWithContentDescription("停止会话").performClick()
        compose.onNodeWithText("停止").performClick()
        compose.waitUntil(10000) { host.state.value.phase == Phase.IDLE }
        assertTrue(result.exists())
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
        compose.onNodeWithContentDescription("允许本次会话访问 Android 工具").performClick()
        checkCommand("cordi dirs", "访问权限")
        compose.onNodeWithContentDescription("返回").performClick()
    }

    private fun awaitVisible(expected: String) {
        val root = compose.activity.window.decorView
        val output = AtomicReference("false")
        compose.waitUntil(12000) {
            compose.runOnUiThread {
                webView(root)?.evaluateJavascript(
                    "root.clientHeight > 100 && document.body.innerText.includes('$expected')",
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
