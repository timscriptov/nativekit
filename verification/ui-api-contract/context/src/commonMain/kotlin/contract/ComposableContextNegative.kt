package contract

import com.mcal.platform.ApplicationIdentity
import com.mcal.platform.ApplicationWindow
import com.mcal.platform.NativeKitApplication
import com.mcal.ui.Button
import com.mcal.ui.Text
import com.mcal.ui.runtime.Composable

private fun ordinaryTextContext() {
    Text("Composable call outside composition")
}

private class InvalidContextApplication : NativeKitApplication {
    override val identity = ApplicationIdentity("contract.example", "ui-api-context-negative")

    override fun create(window: ApplicationWindow) {
        ordinaryTextContext()
        window.setContent { InvalidCallbackContent() }
    }
}

@Composable
private fun InvalidCallbackContent() {
    Button(onClick = { Text("Composable call in an ordinary callback") }) {
        Text("Composable call in a composable slot")
    }
}
