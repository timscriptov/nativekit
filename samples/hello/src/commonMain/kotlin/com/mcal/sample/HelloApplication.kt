package com.mcal.sample

import com.mcal.platform.ApplicationWindow
import com.mcal.platform.NativeKitApplication
import com.mcal.ui.layout.UiModifier

/** Entire application. Native window, fonts, renderer, input and lifecycle come from NativeKit. */
class HelloApplication : NativeKitApplication {
    override fun create(window: ApplicationWindow) {
        window.setContent {
            val count = remember("count") { 0 }
            Column(UiModifier().fillMaxSize().padding(24f), gap = 20f) {
                Text("NativeKit")
                Text("Один API · Android · wgpu")
                Text("Нажатий: ${count.value}")
                Button(onClick = { count.value++ }) { Text("Увеличить") }
            }
        }
    }
}
