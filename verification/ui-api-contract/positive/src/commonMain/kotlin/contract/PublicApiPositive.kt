package contract

import com.mcal.platform.ApplicationIdentity
import com.mcal.platform.ApplicationWindow
import com.mcal.platform.NativeKitApplication
import com.mcal.ui.*
import com.mcal.ui.foundation.lazy.LazyColumn
import com.mcal.ui.layout.Arrangement
import com.mcal.ui.runtime.*
import com.mcal.ui.unit.dp
import kotlinx.serialization.builtins.serializer

private class PublicApiApplication : NativeKitApplication {
    override val identity = ApplicationIdentity("contract.example", "ui-api-contract")

    override fun create(window: ApplicationWindow) {
        window.setContent { CounterContent() }
    }
}

@Composable
private fun CounterContent() {
    var count by remember { mutableStateOf(0) }
    var draft by rememberSaveable("draft", uiSaver(String.serializer())) { "" }
    var details by rememberSaveable("details", uiSaver(Boolean.serializer())) { false }
    Scaffold(
        topBar = { Text(if (details) "Details" else "Counter") },
        bottomBar = {
            Button(onClick = { details = !details }) { Text(if (details) "Back" else "Details") }
        },
    ) {
        Column(
            modifier = Modifier.fillMaxSize().padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (details) {
                Text("Draft: $draft")
            } else {
                TextField(draft, { draft = it })
                Button(onClick = { count++ }) { Text("Count: $count") }
                LazyColumn(Modifier.fillMaxWidth().weight()) {
                    items(listOf("Alpha", "Beta", "Gamma"), key = { it }) { Text(it) }
                }
            }
        }
    }
}
