# NativeKit UI API

NativeKit applications describe their screens with ordinary `@Composable`
functions. The application plugin supplies the platform entry point, UI runtime,
and matching NativeKit compiler plugin; application code does not need to wire a
compiler plugin separately.

```kotlin
plugins {
    id("com.mcal.nativekit.application") version "<NativeKit release>"
}
```

Use the same NativeKit release for the Gradle plugin and NativeKit artifacts.
Put the application and its reusable screens in the shared source set when they
should run on multiple NativeKit targets.

## A small screen

```kotlin
package com.example

import com.mcal.platform.ApplicationWindow
import com.mcal.platform.ApplicationIdentity
import com.mcal.platform.NativeKitApplication
import com.mcal.ui.*
import com.mcal.ui.runtime.*
import com.mcal.ui.unit.dp

class HelloApplication : NativeKitApplication {
    override val identity = ApplicationIdentity("com.example.hello", "hello")

    override fun create(window: ApplicationWindow) {
        window.setContent { CounterScreen() }
    }
}

@Composable
private fun CounterScreen() {
    var count by remember { mutableStateOf(0) }

    Column(Modifier.fillMaxSize().padding(16.dp)) {
        Text("Count: $count")
        Button(onClick = { count++ }) {
            Text("Increment")
        }
    }
}
```

`remember` retains a value at that composable call position. `mutableStateOf`
creates observable state; reading it during composition and updating it schedules
the owning UI to refresh. The `getValue` and `setValue` operators used by `by`
are included by `com.mcal.ui.runtime.*`. `Modifier` is an immutable layout and
input description; start with `Modifier` and add operations such as `padding`,
`width`, or `fillMaxSize`.

## Identity, state, and effects

Use `key` when repeated content needs stable identity as items are inserted or
reordered. Use keys with `remember` when a retained value depends on an input:

```kotlin
@Composable
private fun AccountScreen(accountId: String) {
    val draft = remember(accountId) { Draft(accountId) }

    key(accountId) {
        AccountEditor(draft)
    }
}
```

To restore small UI state after a window or preview is recreated, use
`rememberSaveable` with an explicit key and a `UiSaver`. Unlike `remember`,
this requires a host with a saved-state registry. Only serialized values are
restored; previewing a different source revision may change composition identity.

```kotlin
var draft by rememberSaveable("draft", uiSaver(String.serializer())) { "" }
```

Import `kotlinx.serialization.builtins.serializer` for the built-in serializers.

Effects are owned by the composition and keyed by the values that determine
their lifetime:

```kotlin
@Composable
private fun AccountEffects(accountId: String, repository: AccountRepository) {
    LaunchedEffect(accountId) {
        repository.refresh(accountId)
    }

    DisposableEffect(repository) {
        val subscription = repository.subscribe()
        onDispose { subscription.close() }
    }
}
```

`LaunchedEffect` is cancelled with its composition group or when its keys change.
`DisposableEffect` runs its cleanup when its keys change, its group leaves, or
the owning UI closes. Keep UI state access on the host UI thread.

## API boundary and compatibility

This is NativeKit's composable UI API, not full Jetpack Compose compatibility.
NativeKit does not promise Compose source, binary, or compiler-plugin parity;
code depending on arbitrary Compose APIs or compiler behavior may need changes.
The full ordered element-chain semantics of Compose `Modifier` are not yet
implemented. For pointer input, padding before `clickable` is excluded from
the hit area; padding applied after `clickable` is included.
Composable function references are currently unsupported; use a composable
lambda instead.

`Scaffold` places optional top and bottom bars around a body that receives the
remaining viewport height. Bars take their measured height; the body does not
overlap them. This is NativeKit's basic scaffold, without the Material slots or
content-padding contract of Jetpack Compose.

`UiScope` and `UiState` are internal implementation types and are unavailable to
applications. The former receiver-based DSL and compatibility entry points have
been removed. `UiScene` and the compiler bridge remain host/compiler SPI behind
`InternalUiApi`; application screens use the public composable entry point.
