package org.jetbrains.skiko

import org.jetbrains.skiko.gpu.GpuHostContext
import org.jetbrains.skiko.gpu.GpuHostLifecycleListener
import org.jetbrains.skiko.gpu.GpuHostLifecycleListeners
import java.awt.EventQueue
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class GpuHostLifecycleListenersTest {
    @Test
    fun `registration and queued publication notify ready once on the EDT`() {
        val context = hostContext(1L)
        var activeContext: GpuHostContext? = context
        val listeners = GpuHostLifecycleListeners { activeContext }
        val events = mutableListOf<String>()
        val listener = listener(events)

        EventQueue.invokeAndWait {
            EventQueue.invokeLater { listeners.notifyReady(context) }
            listeners.add(listener)
        }
        EventQueue.invokeAndWait {
            assertEquals(listOf("ready 1"), events)
            activeContext = null
            listeners.notifyDisposing(context.deviceGeneration)
            listeners.notifyDisposing(context.deviceGeneration)
            assertEquals(listOf("ready 1", "disposing 1"), events)
        }
    }

    @Test
    fun `background registration is dispatched and removal cancels pending callbacks`() {
        val context = hostContext(1L)
        val listeners = GpuHostLifecycleListeners { context }
        val events = mutableListOf<String>()
        val removedEvents = mutableListOf<String>()
        val removedListener = listener(removedEvents)

        EventQueue.invokeAndWait {
            thread {
                listeners.add(listener(events))
                listeners.add(removedListener)
                listeners.remove(removedListener)
            }.join()
        }
        EventQueue.invokeAndWait {
            assertEquals(listOf("ready 1"), events)
            assertTrue(removedEvents.isEmpty())
        }
    }

    @Test
    fun `stale publication and listeners registered after retirement receive no disposal`() {
        val oldContext = hostContext(1L)
        val newContext = hostContext(2L)
        var activeContext: GpuHostContext? = oldContext
        val listeners = GpuHostLifecycleListeners { activeContext }
        val events = mutableListOf<String>()
        val lateEvents = mutableListOf<String>()

        EventQueue.invokeAndWait {
            listeners.add(listener(events))
            activeContext = null
            listeners.add(listener(lateEvents))
            listeners.notifyDisposing(oldContext.deviceGeneration)
            activeContext = newContext
            listeners.notifyReady(oldContext)
            listeners.notifyReady(newContext)
            assertEquals(listOf("ready 1", "disposing 1", "ready 2"), events)
            assertEquals(listOf("ready 2"), lateEvents)
        }
    }

    @Test
    fun `reentrant retirement stops ready notifications and callback failures are isolated`() {
        val context = hostContext(1L)
        var activeContext: GpuHostContext? = null
        val listeners = GpuHostLifecycleListeners { activeContext }
        val events = mutableListOf<String>()
        val failingListener = object : GpuHostLifecycleListener {
            override fun onHostContextReady(context: GpuHostContext) = error("ready failed")
            override fun onHostContextDisposing(deviceGeneration: Long) = error("disposal failed")
        }

        EventQueue.invokeAndWait {
            listeners.add(failingListener)
            listeners.add(listener(events))
            activeContext = context
            listeners.notifyReady(context)
            activeContext = null
            listeners.notifyDisposing(context.deviceGeneration)
            assertEquals(listOf("ready 1", "disposing 1"), events)

            listeners.remove(failingListener)
            val reentrantEvents = mutableListOf<String>()
            listeners.add(object : GpuHostLifecycleListener {
                override fun onHostContextReady(context: GpuHostContext) {
                    activeContext = null
                    listeners.notifyDisposing(context.deviceGeneration)
                    listeners.add(listener(reentrantEvents))
                }

                override fun onHostContextDisposing(deviceGeneration: Long) {
                    reentrantEvents += "disposing $deviceGeneration"
                }
            })
            activeContext = context
            listeners.notifyReady(context)
            assertEquals(listOf("disposing 1"), reentrantEvents)
        }
    }

    private fun listener(events: MutableList<String>) = object : GpuHostLifecycleListener {
        override fun onHostContextReady(context: GpuHostContext) {
            assertTrue(EventQueue.isDispatchThread())
            events += "ready ${context.deviceGeneration}"
        }

        override fun onHostContextDisposing(deviceGeneration: Long) {
            assertTrue(EventQueue.isDispatchThread())
            events += "disposing $deviceGeneration"
        }
    }

    private fun hostContext(generation: Long) = object : GpuHostContext {
        override val graphicsApi = GraphicsApi.DIRECT3D
        override val deviceGeneration = generation
        override val directContext get() = error("No GPU context is needed")
    }
}
