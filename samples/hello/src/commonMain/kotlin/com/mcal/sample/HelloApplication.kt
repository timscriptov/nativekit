package com.mcal.sample

import com.mcal.platform.ApplicationWindow
import com.mcal.platform.NativeKitApplication
import com.mcal.ui.layout.UiModifier
import com.mcal.ui.text.PasswordVisualTransformation

/** Entire application. Native window, fonts, renderer, input and lifecycle come from NativeKit. */
class HelloApplication : NativeKitApplication {
    override fun create(window: ApplicationWindow) {
        window.setContent {
            val count = remember("count") { 0 }
            val name = remember("name") { "" }
            val note = remember("note") { "" }
            val password = remember("password") { "" }
            Column(UiModifier().fillMaxSize().padding(24f), gap = 20f) {
                Text("NativeKit")
                Text("Один API · Android · wgpu")
                Text("Нажатий: ${count.value}")
                Button(onClick = { count.value++ }) { Text("Увеличить") }
                OutlinedTextField(name.value, { name.value = it }, label = { Text("Имя · Name") })
                OutlinedTextField(note.value, { note.value = it }, label = { Text("Заметка · Note") },
                    singleLine = false, minLines = 2, maxLines = 3)
                OutlinedTextField(password.value, { password.value = it }, label = { Text("Пароль · Password") },
                    visualTransformation = PasswordVisualTransformation())
            }
        }
    }
}
