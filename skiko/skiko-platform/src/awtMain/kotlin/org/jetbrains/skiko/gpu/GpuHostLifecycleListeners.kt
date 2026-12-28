package org.jetbrains.skiko.gpu

import org.jetbrains.skiko.internal.Logger
import java.awt.EventQueue
import java.util.concurrent.ConcurrentHashMap

internal class GpuHostLifecycleListeners(private val currentContext: () -> GpuHostContext?) {
    private class Registration(val listener: GpuHostLifecycleListener) {
        var readyContext: GpuHostContext? = null
    }

    private val registrations = ConcurrentHashMap<GpuHostLifecycleListener, Registration>()

    fun add(listener: GpuHostLifecycleListener) {
        val registration = Registration(listener)
        if (registrations.putIfAbsent(listener, registration) == null) {
            dispatch {
                currentContext()?.let { notifyReady(registration, it) }
            }
        }
    }

    fun remove(listener: GpuHostLifecycleListener) {
        registrations.remove(listener)
    }

    fun notifyReady(context: GpuHostContext) {
        dispatch {
            registrations.values.forEach { notifyReady(it, context) }
        }
    }

    private fun notifyReady(registration: Registration, context: GpuHostContext) {
        if (currentContext() !== context || registrations[registration.listener] !== registration) return
        if (registration.readyContext === context) return
        registration.readyContext = context
        try {
            registration.listener.onHostContextReady(context)
        } catch (failure: Exception) {
            Logger.warn(failure) { "GPU host ready listener failed" }
        }
    }

    fun notifyDisposing(deviceGeneration: Long) {
        dispatch {
            registrations.values.forEach { registration ->
                if (registrations[registration.listener] !== registration) return@forEach
                if (registration.readyContext?.deviceGeneration != deviceGeneration) return@forEach
                registration.readyContext = null
                try {
                    registration.listener.onHostContextDisposing(deviceGeneration)
                } catch (failure: Exception) {
                    Logger.warn(failure) { "GPU host disposal listener failed" }
                }
            }
        }
    }

    private fun dispatch(action: () -> Unit) {
        if (EventQueue.isDispatchThread()) action() else EventQueue.invokeLater(action)
    }
}
