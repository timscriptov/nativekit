# Composable system web views

```kotlin
import com.mcal.ui.Modifier
import com.mcal.ui.runtime.Composable
import com.mcal.ui.unit.dp
import com.mcal.webview.WebView
import com.mcal.webview.WebViewOwner

@Composable
fun HelpPage(owner: WebViewOwner) {
    WebView(owner, Modifier.size(320.dp), view = { controller ->
        // Observe/control this retained controller through its ordinary WebView API.
    })
}
```

Ordinary `WebView(view, modifier)` places an existing controller and owns it until removal.
`WebView(owner, modifier, options, navigation, openExternal, view)` creates and retains the controller
at that compiler composition call group. Neither requires an app-generated layout key or a UI scope.
Obtain the SDK window owner from the existing window API; no platform adapter is required.

Navigation, external-open and controller callbacks are ordinary callbacks, not composable slots.
Controllers preserve their existing URL/HTML/script capabilities and native-engine limitations.
Removing the declaration detaches native callbacks, closes the view and joins backend finalizers
through existing scene/owner cleanup. The caller must not retain a controller after its owner closes.
Receiver-based overloads remain SDK SPI behind `InternalUiApi` opt-in.

Focused common tests use the module's controlled WebViewHost/controller fixtures to verify actual
scene placement, independent call-site identities, callback refresh and finalization. They do not
establish OS WebKit/WebView2/browser runtime behavior.
