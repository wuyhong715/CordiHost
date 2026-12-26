package io.github.cordihost

import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.platform.app.InstrumentationRegistry

/** Exercise the actual system picker on the disposable English-language CI AVD.
 * Never accept a dialog that does not name our specific throwaway test folder. */
internal object TestFolderPicker {
    val name: String? get() = InstrumentationRegistry.getArguments().getString("projectFixture")?.also {
        require(Regex("Cordi-[0-9a-f]{8}").matches(it))
    }

    private fun waitFor(label: String, action: (AccessibilityNodeInfo) -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 25000
        val windows = InstrumentationRegistry.getInstrumentation().uiAutomation
        var active: CharSequence? = null
        do {
            SystemClock.sleep(180)
            val root = windows.rootInActiveWindow ?: continue
            active = root.packageName
            if (root.packageName?.toString() !in setOf("com.google.android.documentsui", "com.android.documentsui")) continue
            if (action(root)) {
                android.util.Log.i("CordiCheck", "DocumentsUI accepted $label")
                return
            }
        } while (SystemClock.elapsedRealtime() < deadline)
        captureDiagnostic("picker-debug.png")
        error("DocumentsUI did not offer $label in $active")
    }

    private fun AccessibilityNodeInfo.matching(text: String): AccessibilityNodeInfo? =
        findAccessibilityNodeInfosByText(text).firstOrNull { it.isVisibleToUser && it.text?.toString().equals(text, true) }

    private fun AccessibilityNodeInfo.clickLabel(text: String): Boolean {
        var item = matching(text) ?: return false
        while (!item.isClickable) item = item.parent ?: return false
        return item.isEnabled && item.performAction(AccessibilityNodeInfo.ACTION_CLICK)
    }

    fun allowFixture(folder: String) {
        require(name == folder)
        waitFor(folder) { root ->
            // On re-selection the picker restores the previous directory.
            root.matching("Project") != null && root.matching(folder) != null || root.clickLabel(folder)
        }
        waitFor("the selected project folder") { root ->
            root.matching("Project") != null && root.matching(folder) != null && root.clickLabel("Use this folder")
        }
        waitFor("the grant for $folder") { root ->
            val expected = root.findAccessibilityNodeInfosByText(folder).any {
                it.isVisibleToUser && it.text?.toString()?.contains("CordiHost") == true
            }
            expected && root.clickLabel("Allow")
        }
    }
}
