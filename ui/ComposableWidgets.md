# Ordinary composable widgets

Widgets in `com.mcal.ui` are ordinary `@Composable` functions. Extracted functions need no `UiScope`
receiver. Content/label/icon/page slots are composable function values; event, draw and key callbacks
remain ordinary callbacks and cannot emit widgets.

```kotlin
import com.mcal.ui.*
import com.mcal.ui.layout.Arrangement
import com.mcal.ui.runtime.Composable
import com.mcal.ui.unit.dp

@Composable
fun AccountCard(name: String, onOpen: () -> Unit) {
    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(name)
        Button(onClick = onOpen) { Text("Open") }
    }
}
```

The facade delegates to the existing SDK widgets and preserves their theme, selection, input,
accessibility and ownership behavior. Text style/color and icon tint overrides inherit surrounding
content defaults when null; default button/tab content therefore retains its contextual styling.
Spacing, sheet height, radii, divider thickness and pager page spacing use `Dp`. Arrangement and
Alignment values configure existing layout behavior. Raw engine/composition hooks are not widgets.

Lazy lists use `com.mcal.ui.foundation.lazy.LazyColumn`/`LazyRow` and their dedicated `LazyListScope`.
The builder registers data; `item`, `items` and `itemsIndexed` bodies are receiver-free composable
lambdas. Registration does not eagerly compose the data set. Existing `com.mcal.ui.lazy.LazyListState`
is accepted directly; no second state implementation or public alias is introduced. Pager page bodies
are `@Composable (Int) -> Unit`. Runtime remember/effect APIs are separate from this widget facade.

Remaining API work is explicit: `Scaffold` is not provided until measured slots and real
`PaddingValues` can be implemented. Dropdown/ContextMenu still require an `anchorTag` identifying an
existing SDK placement; a general Compose anchor/position-provider API is not claimed. Existing
structured `TextFieldValue` overloads preserve the current SDK capabilities rather than silently
adding unsupported visual transformation/multiline options. The retained node assembler, receiver
helpers and state wrappers are internal engine implementation. There is no public receiver DSL or
compatibility layer.

`ComposableWidgetsTest` exercises ordinary extracted functions through `UiScene.setComposableContent`,
including nested placement, inherited button styles, text-field slots/actions, lazy realization and
pager callbacks. The facade requires the SDK composition bridge and compiler integration; source
coverage alone does not establish runtime or all-target execution.

Advanced SDK/system integrations can place `NativeSurface(surface, modifier)` from ordinary
composable content. `RecomposeScope(content)` is an `InternalUiApi` SDK boundary for local effect
state; neither requires an app-generated layout key or exposes the internal assembler.
