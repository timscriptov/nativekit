# Modifier

Application-facing UI signatures use `com.mcal.ui.Modifier`. Start an immutable chain from its
companion root and use density-independent values:

```kotlin
import com.mcal.ui.Modifier
import com.mcal.ui.unit.dp

val card = Modifier.padding(16.dp).fillMaxWidth()
val compactCard = card.maxWidth(320.dp)
```

A chain returns a new value; branching does not change the original chain or the empty `Modifier`
root. Existing size/required-size and fill/wrap ordering behavior is retained. The renderer's raw
layout fields and state constructor are internal UI implementation details. Use chain functions
rather than constructing raw state or reading it back. The legacy `layout.UiModifier` alias and
public `Modifier(...)` constructor are removed; `Modifier()` becomes `Modifier` and named state
arguments become the corresponding chain functions.
