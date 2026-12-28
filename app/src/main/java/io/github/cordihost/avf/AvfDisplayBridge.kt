package io.github.cordihost.avf

import android.os.IBinder
import android.view.Surface

/** Reflection bridge to the hidden AVF crosvm Android display service. */
internal class AvfDisplayBridge {
    @Synchronized
    fun attach(surface: Surface) {
        displayService().invoke("setSurface", surface, false)
    }

    @Synchronized
    fun detach() {
        service?.let { runCatching { it.invoke("removeSurface", false) } }
        service = null
    }

    private var service: ReflectiveBinder? = null

    private fun displayService(): ReflectiveBinder {
        service?.let { return it }
        val manager = Class.forName("android.os.ServiceManager")
        val binder = manager.getMethod("waitForService", String::class.java)
            .invoke(null, VIRTUALIZATION_SERVICE) as? IBinder
            ?: error("AVF virtualization service unavailable")
        val internal = asInterface(
            "android.system.virtualizationservice_internal.IVirtualizationServiceInternal\$Stub", binder
        )
        val displayBinder = invoke(internal, "waitDisplayService") as? IBinder
            ?: error("AVF crosvm display service unavailable")
        return ReflectiveBinder(asInterface("android.crosvm.ICrosvmAndroidDisplayService\$Stub", displayBinder))
            .also { service = it }
    }

    private fun asInterface(stubName: String, binder: IBinder): Any {
        val stub = Class.forName(stubName)
        return stub.getMethod("asInterface", IBinder::class.java).invoke(null, binder)
            ?: error("$stubName returned no interface")
    }

    private fun invoke(target: Any, name: String, vararg args: Any?): Any? {
        val method = target.javaClass.methods.firstOrNull {
            it.name == name && it.parameterTypes.size == args.size
        } ?: error("AVF method unavailable: $name")
        return method.invoke(target, *args)
    }

    private class ReflectiveBinder(private val target: Any) {
        fun invoke(name: String, vararg args: Any?) {
            val method = target.javaClass.methods.firstOrNull {
                it.name == name && it.parameterTypes.size == args.size
            } ?: error("AVF display method unavailable: $name")
            method.invoke(target, *args)
        }
    }

    private companion object {
        const val VIRTUALIZATION_SERVICE = "android.system.virtualizationservice"
    }
}
