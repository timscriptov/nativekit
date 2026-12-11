@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, kotlin.experimental.ExperimentalNativeApi::class)
package com.mcal.platform.ios

import com.mcal.platform.*
import kotlinx.coroutines.*
import platform.Foundation.NSError
import platform.Foundation.NSUUID
import platform.Foundation.NSURL
import platform.Foundation.NSThread
import platform.UIKit.UIApplication
import platform.UserNotifications.*
import platform.darwin.dispatch_async
import platform.darwin.dispatch_get_main_queue
import kotlin.native.ref.WeakReference
import kotlin.coroutines.resumeWithException

/** Window-owned UIKit services; late system completions cannot retain or access a closed owner. */
internal class IOSSystemServices(private val controller: IOSWindowController) : SystemServices by UnavailableSystemServices {
    private interface Pending { fun cancel() }
    private class Token<T>(var continuation: CancellableContinuation<T>?) : Pending {
        override fun cancel() { continuation?.cancel(CancellationException("Window closed")); continuation = null }
    }
    private val pending = mutableSetOf<Pending>()
    private var closed = false
    private val picker = IOSDocumentPicker(controller)
    private val drops = IOSDropReceiver(controller.view)
    override val droppedFiles get() = drops.files
    private fun alive() { check(NSThread.isMainThread && !closed) { "System services belong to their active UIKit window" } }
    private suspend fun <T> await(register: ((Result<T>) -> Unit) -> Unit): T = withContext(Dispatchers.Main.immediate) {
        alive()
        suspendCancellableCoroutine { continuation ->
            val token = Token(continuation); pending.add(token)
            val weak = WeakReference(this@IOSSystemServices)
            continuation.invokeOnCancellation {
                dispatch_async(dispatch_get_main_queue()) {
                    token.continuation = null; weak.get()?.pending?.remove(token)
                }
            }
            try {
                register { result ->
                    dispatch_async(dispatch_get_main_queue()) {
                        val owner = weak.get(); owner?.pending?.remove(token)
                        val target = token.continuation; token.continuation = null
                        if (owner != null && !owner.closed && target?.isActive == true) target.resumeWith(result)
                    }
                }
            } catch (error: Throwable) {
                pending.remove(token); token.continuation = null
                if (continuation.isActive) continuation.resumeWithException(error)
            }
        }
    }
    override suspend fun requestPermission(permission: SystemPermission): PermissionStatus = await { done ->
        val options = UNAuthorizationOptionAlert or UNAuthorizationOptionBadge or UNAuthorizationOptionSound
        UNUserNotificationCenter.currentNotificationCenter().requestAuthorizationWithOptions(options) { granted, error ->
            if (error != null) done(Result.failure(SystemServiceUnavailableException(error.localizedDescription)))
            else done(Result.success(if (granted) PermissionStatus.Granted else PermissionStatus.Denied))
        }
    }
    override suspend fun pickFiles(options: FilePickerOptions): List<PickedFile> = picker.pick(options)
    override suspend fun notify(notification: SystemNotification) = withContext(Dispatchers.Main.immediate) {
        alive()
        val content = UNMutableNotificationContent()
        content.setTitle(notification.title); content.setBody(notification.body)
        val request = UNNotificationRequest.requestWithIdentifier(NSUUID().UUIDString, content, null)
        await<Unit> { done ->
            UNUserNotificationCenter.currentNotificationCenter().addNotificationRequest(request) { error: NSError? ->
                if (error == null) done(Result.success(Unit))
                else done(Result.failure(SystemServiceUnavailableException(error.localizedDescription)))
            }
        }
    }
    override fun openUrl(url: String) {
        alive(); require(url.isNotBlank() && '\u0000' !in url)
        val value = NSURL.URLWithString(url) ?: throw IllegalArgumentException("Invalid URL")
        check(UIApplication.sharedApplication.openURL(value)) { "No application can open the URL" }
    }
    fun close() {
        if (closed) return
        alive(); closed = true
        picker.close()
        drops.close()
        val requests = pending.toList(); pending.clear(); requests.forEach { it.cancel() }
    }
    suspend fun awaitClosed() { picker.awaitClosed(); drops.awaitClosed() }
}
