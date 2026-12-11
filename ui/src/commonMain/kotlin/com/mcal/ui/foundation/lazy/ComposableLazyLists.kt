@file:OptIn(com.mcal.ui.InternalUiApi::class)
@file:Suppress("FunctionName")
package com.mcal.ui.foundation.lazy

import com.mcal.ui.Modifier
import com.mcal.ui.UiDsl
import com.mcal.ui.layout.Arrangement
import com.mcal.ui.layout.SpacedArrangement
import com.mcal.ui.lazy.LazyListScope as BackendLazyListScope
import com.mcal.ui.lazy.LazyListState
import com.mcal.ui.runtime.Composable
import com.mcal.ui.runtime.internal.CompositionBridge
import com.mcal.ui.unit.dp

/** Data/item registration only. Item bodies are ordinary composable functions with no UI receiver. */
@UiDsl
public class LazyListScope internal constructor(private val backend: BackendLazyListScope) {
    public fun item(key: Any? = null, contentType: Any? = null, content: @Composable () -> Unit) {
        backend.item(key, contentType) { CompositionBridge.invokeContent(content) }
    }
    public fun items(
        count: Int,
        key: ((Int) -> Any)? = null,
        contentType: (Int) -> Any? = { null },
        itemContent: @Composable (Int) -> Unit,
    ) {
        backend.items(count, key, contentType) { index -> CompositionBridge.invokeContent { itemContent(index) } }
    }
    public fun <T> items(
        items: List<T>,
        key: ((T) -> Any)? = null,
        contentType: (T) -> Any? = { null },
        itemContent: @Composable (T) -> Unit,
    ) {
        backend.items(items, key, contentType) { item -> CompositionBridge.invokeContent { itemContent(item) } }
    }
    public fun <T> itemsIndexed(
        items: List<T>,
        key: ((Int, T) -> Any)? = null,
        contentType: (Int, T) -> Any? = { _, _ -> null },
        itemContent: @Composable (Int, T) -> Unit,
    ) {
        backend.itemsIndexed(items, key, contentType) { index, item -> CompositionBridge.invokeContent { itemContent(index, item) } }
    }
    public fun <T> items(
        items: Array<T>,
        key: ((T) -> Any)? = null,
        contentType: (T) -> Any? = { null },
        itemContent: @Composable (T) -> Unit,
    ) {
        backend.items(items, key, contentType) { item -> CompositionBridge.invokeContent { itemContent(item) } }
    }
    public fun <T> itemsIndexed(
        items: Array<T>,
        key: ((Int, T) -> Any)? = null,
        contentType: (Int, T) -> Any? = { _, _ -> null },
        itemContent: @Composable (Int, T) -> Unit,
    ) {
        backend.itemsIndexed(items, key, contentType) { index, item -> CompositionBridge.invokeContent { itemContent(index, item) } }
    }
}

@Composable
public fun LazyColumn(
    modifier: Modifier = Modifier,
    state: LazyListState? = null,
    verticalArrangement: SpacedArrangement = Arrangement.spacedBy(12.dp),
    content: LazyListScope.() -> Unit,
): Unit = CompositionBridge.currentScope().LazyColumn(modifier, state, verticalArrangement) {
    content(LazyListScope(this))
}

@Composable
public fun LazyRow(
    modifier: Modifier = Modifier,
    state: LazyListState? = null,
    horizontalArrangement: SpacedArrangement = Arrangement.spacedBy(12.dp),
    content: LazyListScope.() -> Unit,
): Unit = CompositionBridge.currentScope().LazyRow(modifier, state, horizontalArrangement) {
    content(LazyListScope(this))
}
