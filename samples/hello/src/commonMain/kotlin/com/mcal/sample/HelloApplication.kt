package com.mcal.sample

import com.mcal.platform.ApplicationWindow
import com.mcal.platform.NativeKitApplication
import com.mcal.ui.*
import com.mcal.ui.layout.Arrangement
import com.mcal.ui.runtime.mutableStateOf
import com.mcal.ui.runtime.remember
import com.mcal.ui.text.PasswordVisualTransformation
import com.mcal.ui.unit.dp

/** Entire application. Native window, fonts, renderer, input and lifecycle come from NativeKit. */
class HelloApplication : NativeKitApplication {
    override fun create(window: ApplicationWindow) {
        window.setContent {
            val count = remember { mutableStateOf(0) }
            val name = remember { mutableStateOf("") }
            val note = remember { mutableStateOf("") }
            val password = remember { mutableStateOf("") }
            Column(
                Modifier.fillMaxSize().padding(24f),
                verticalArrangement = Arrangement.spacedBy(20.dp),
            ) {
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
