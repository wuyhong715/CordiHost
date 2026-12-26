package io.github.cordihost

import android.app.Application
import android.content.Context
import android.view.View
import android.view.ViewGroup
import android.webkit.WebView
import androidx.test.runner.AndroidJUnitRunner
import io.github.cordihost.host.HostApplication
import io.github.cordihost.host.HostController

class HostTestRunner : AndroidJUnitRunner() {
    override fun newApplication(cl: ClassLoader, className: String, context: Context): Application =
        super.newApplication(cl, DeviceTestApplication::class.java.name, context)
}

/** Activity and foreground service must always refer to the same controller. */
class DeviceTestApplication : HostApplication() {
    var guest: HostController? = null
    override val controller get() = guest ?: super.controller
}

internal fun webView(view: View): WebView? {
    if (view is WebView) return view
    if (view is ViewGroup) {
        for (i in 0 until view.childCount) {
            webView(view.getChildAt(i))?.let { return it }
        }
    }
    return null
}
