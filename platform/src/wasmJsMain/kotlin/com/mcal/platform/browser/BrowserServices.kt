@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)
package com.mcal.platform.browser

import com.mcal.platform.*
import kotlin.js.Promise
import kotlin.js.JsNumber
import kotlin.js.toInt
import kotlinx.coroutines.await

internal class BrowserServices : SystemServices by UnavailableSystemServices {
    private var closed = false
    fun close() { closed = true }
    private fun checkOpen() { check(!closed) { "Window is closed" } }
    override suspend fun requestPermission(permission: SystemPermission): PermissionStatus {
        checkOpen()
        val result = requestNotifications().await().toInt()
        checkOpen()
        return when (result) {
            1 -> PermissionStatus.Granted
            2 -> PermissionStatus.Denied
            3 -> PermissionStatus.NotDetermined
            else -> PermissionStatus.Unavailable
        }
    }
    override suspend fun notify(notification: SystemNotification) {
        checkOpen()
        when (showNotification(notification.title, notification.body)) {
            1 -> return
            2 -> throw IllegalStateException("Notification permission has not been granted")
            else -> throw SystemServiceUnavailableException("Browser notifications are unavailable")
        }
    }
    override fun openUrl(url: String) {
        checkOpen()
        require(url.isNotBlank() && '\u0000' !in url) { "Invalid URL" }
        openBrowserUrl(url)
    }
}

private fun requestNotifications(): Promise<JsNumber> = js("""{
    if(!('Notification' in globalThis)) return Promise.resolve(0);
    return Notification.requestPermission().then(p=>p==='granted'?1:p==='denied'?2:3);
}""")
private fun showNotification(title: String, body: String): Int = js("""{
    if(!('Notification' in globalThis))return 0;
    if(Notification.permission!=='granted')return 2;
    new Notification(title,{body});return 1;
}""")
private fun openBrowserUrl(url: String): Unit = js("""{
    const link=document.createElement('a');link.href=url;link.target='_blank';
    link.rel='noopener noreferrer';link.click();
}""")
