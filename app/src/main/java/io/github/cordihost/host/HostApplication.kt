package io.github.cordihost.host

import android.app.Application

open class HostApplication : Application() {
    open val controller by lazy { HostController(this) }
}
