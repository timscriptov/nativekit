@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)
package com.mcal.platform.browser

import kotlinx.browser.document
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlin.js.*
import kotlin.test.*

private external interface PickerFixture : JsAny { fun restore() }
private fun pickerFixture(): PickerFixture = js("""{
    const old=HTMLInputElement.prototype.click;
    HTMLInputElement.prototype.click=function(){
        const files=new DataTransfer();files.items.add(new File(['hello'],'picked.txt',{type:'text/plain'}));
        this.files=files.files;this.dispatchEvent(new Event('change'));
    };
    return {restore(){HTMLInputElement.prototype.click=old;}};
}""")
private fun dropFile(root: String): Unit = js("""{
    const data=new DataTransfer();data.items.add(new File(['world'],'drop.txt',{type:'text/plain'}));
    document.getElementById(root).dispatchEvent(new DragEvent('drop',{bubbles:true,cancelable:true,dataTransfer:data}));
}""")
private fun dropManyFiles(root: String): Unit = js("""{
    const data=new DataTransfer();
    for(let i=0;i<40;i++)data.items.add(new File([String(i)],'drop-'+i+'.txt',{type:'text/plain'}));
    document.getElementById(root).dispatchEvent(new DragEvent('drop',{bubbles:true,cancelable:true,dataTransfer:data}));
}""")
private fun idlePickerFixture(): PickerFixture = js("""{
    const old=HTMLInputElement.prototype.click;HTMLInputElement.prototype.click=function(){};
    return {restore(){HTMLInputElement.prototype.click=old;}};
}""")

class BrowserServicesTest {
    @Test fun pickerAndDropDeliverOwnedRandomAccessFiles() = runTest {
        val root = document.createElement("div"); root.id = "nativekit-services-test"; document.body!!.appendChild(root)
        val fixture = pickerFixture(); val services = BrowserServices(root.id)
        try {
            val picked = services.pickFiles().single()
            assertEquals("picked.txt", picked.name); assertEquals(5L, picked.size())
            val bytes = ByteArray(3); assertEquals(3, picked.readAt(1, bytes)); assertEquals("ell", bytes.decodeToString())
            picked.closeAndJoin()
            dropFile(root.id)
            val dropped = services.droppedFiles.first()
            services.close()
            val all = ByteArray(5); assertEquals(5, dropped.readAt(0, all)); assertEquals("world", all.decodeToString())
            dropped.closeAndJoin()
        } finally { services.close(); fixture.restore(); root.remove() }
    }
    @Test fun closingWindowCancelsPendingPicker() = runTest {
        val root = document.createElement("div"); root.id = "nativekit-pending-picker"; document.body!!.appendChild(root)
        val fixture = idlePickerFixture(); val services = BrowserServices(root.id)
        try {
            val pending = async(start = CoroutineStart.UNDISPATCHED) { services.pickFiles() }
            services.close()
            assertFailsWith<CancellationException> { pending.await() }
        } finally { services.close(); fixture.restore(); root.remove() }
    }
    @Test fun dropDeliveryIsBoundedAndFilesRemainOwnedByCollector() = runTest {
        val root = document.createElement("div"); root.id = "nativekit-bounded-drops"; document.body!!.appendChild(root)
        val services = BrowserServices(root.id)
        try {
            dropManyFiles(root.id)
            val files = services.droppedFiles.take(32).toList()
            assertEquals(32, files.size)
            assertEquals("drop-0.txt", files.first().name)
            assertEquals("drop-31.txt", files.last().name)
            services.close()
            for (file in files) { assertTrue(file.size() > 0); file.closeAndJoin() }
        } finally { services.close(); root.remove() }
    }
}
