package contract

import com.mcal.platform.ApplicationIdentity
import com.mcal.platform.ApplicationWindow
import com.mcal.platform.NativeKitApplication
import com.mcal.ui.*
import com.mcal.ui.layout.Arrangement
import com.mcal.ui.runtime.*
import com.mcal.ui.unit.dp

private class PublicApiApplication : NativeKitApplication {
    override val identity = ApplicationIdentity("contract.example", "ui-api-contract")

    override fun create(window: ApplicationWindow) {
        window.setContent { CounterContent() }
    }
}

@Composable
private fun CounterContent() {
    var count by remember { mutableStateOf(0) }
    Column(
        modifier = Modifier.fillMaxSize().padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text("Count: $count")
        Button(onClick = { count++ }) { Text("Increment") }
    }
}
