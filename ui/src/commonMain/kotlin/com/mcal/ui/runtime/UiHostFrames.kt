package com.mcal.ui.runtime

/** Passive, UI-owner-thread-only observation. Implementations must not drive scene operations. */
public fun interface UiHostFrameObserver {
    public fun beginFrame(scene: UiScene): UiHostFrameObservation
    /** Once per registration, after identity detachment and in-flight observation cleanup. */
    public fun onDetached(scene: UiScene) {}
}

/**
 * One host frame attempt. End callbacks run in finally, including on an operation failure.
 * Finished runs only after the entire host block returns successfully, including presentation.
 * Close always runs and must release borrowed references; it also aborts an unfinished attempt.
 * These are synchronous CPU boundaries, never asynchronous GPU completion notifications.
 */
public interface UiHostFrameObservation : AutoCloseable {
    public fun onPrepareStart() {}
    public fun onPrepareEnd() {}
    public fun onDrawStart() {}
    public fun onDrawEnd() {}
    public fun onFrameFinished() {}
}

internal enum class UiHostPhase { Prepare, Draw }

/** The borrowed scene is released when the last registration is detached, including idle close. */
internal class UiHostFrameState {
    private class Registration(
        var owner: UiHostFrameState?,
        var observer: UiHostFrameObserver?,
        var failure: ((Throwable) -> Unit)?,
    ) : AutoCloseable {
        override fun close() { owner?.retire(this) }
    }
    private class Entry(var registration: Registration?, var observation: UiHostFrameObservation?)
    private class Frame {
        val entries = ArrayList<Entry>()
        var phase: UiHostPhase? = null
        var aborted = false
    }
    private val registrations = LinkedHashSet<Registration>()
    private var active: Frame? = null
    private var scene: UiScene? = null
    private var closed = false

    fun subscribe(scene: UiScene, observer: UiHostFrameObserver, onFailure: (Throwable) -> Unit): AutoCloseable {
        check(!closed) { "Host frame observation is closed" }
        check(registrations.size < 16) { "Too many host frame observers" }
        check(this.scene == null || this.scene === scene)
        this.scene = scene
        return Registration(this, observer, onFailure).also { registrations.add(it) }
    }
    private fun live(registration: Registration): Boolean = registration.owner === this && registration in registrations
    private fun report(handler: ((Throwable) -> Unit)?, error: Throwable) {
        try { handler?.invoke(error) } catch (_: Throwable) { /* Observations cannot fail host work. */ }
    }
    private fun closeEntry(frame: Frame, entry: Entry): Throwable? {
        frame.entries.remove(entry)
        val observation = entry.observation
        entry.observation = null; entry.registration = null
        return try { observation?.close(); null } catch (error: Throwable) { error }
    }
    private fun retire(registration: Registration, error: Throwable? = null, handler: ((Throwable) -> Unit)? = registration.failure) {
        val attached = live(registration)
        val observer = registration.observer
        val detachedScene = scene
        registrations.remove(registration)
        if (registrations.isEmpty()) scene = null
        registration.owner = null; registration.observer = null; registration.failure = null
        val closeErrors = ArrayList<Throwable>()
        active?.let { frame ->
            for (entry in frame.entries.toList()) if (entry.registration === registration)
                closeEntry(frame, entry)?.let(closeErrors::add)
        }
        if (error != null) report(handler, error)
        for (closeError in closeErrors) report(handler, closeError)
        if (attached && detachedScene != null) {
            try { observer?.onDetached(detachedScene) } catch (detachError: Throwable) { report(handler, detachError) }
        }
    }
    private fun notify(frame: Frame, callback: (UiHostFrameObservation) -> Unit) {
        for (entry in frame.entries.toList()) {
            val registration = entry.registration ?: continue
            val observation = entry.observation ?: continue
            if (!live(registration) || frame.aborted) continue
            val handler = registration.failure
            try { callback(observation) } catch (error: Throwable) { retire(registration, error, handler) }
        }
    }
    fun <T> frame(scene: UiScene, block: () -> T): T {
        if (closed || registrations.isEmpty()) return block()
        val frame = Frame()
        check(active == null)
        active = frame
        try {
            for (registration in registrations.toList()) {
                if (!live(registration) || frame.aborted) continue
                val observer = registration.observer ?: continue
                val handler = registration.failure
                try {
                    val observation = observer.beginFrame(scene)
                    if (live(registration) && !frame.aborted) frame.entries.add(Entry(registration, observation))
                    else try { observation.close() } catch (error: Throwable) { report(handler, error) }
                } catch (error: Throwable) { retire(registration, error, handler) }
            }
            val result = block()
            if (!frame.aborted) notify(frame) { it.onFrameFinished() }
            return result
        } finally {
            for (entry in frame.entries.toList()) {
                val registration = entry.registration
                val handler = registration?.failure
                val error = closeEntry(frame, entry)
                if (error != null && registration != null) retire(registration, error, handler)
            }
            if (active === frame) active = null
        }
    }
    fun start(phase: UiHostPhase): Boolean {
        val frame = active ?: return false
        if (frame.aborted || frame.phase != null || frame.entries.isEmpty()) return false
        frame.phase = phase
        notify(frame) { if (phase == UiHostPhase.Prepare) it.onPrepareStart() else it.onDrawStart() }
        return true
    }
    fun end(phase: UiHostPhase) {
        val frame = active ?: return
        if (frame.phase != phase) return
        try { notify(frame) { if (phase == UiHostPhase.Prepare) it.onPrepareEnd() else it.onDrawEnd() } }
        finally { frame.phase = null }
    }
    fun close() {
        if (closed) return
        closed = true
        active?.aborted = true
        for (registration in registrations.toList()) retire(registration)
    }
}
