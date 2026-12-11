@file:OptIn(com.mcal.ui.InternalUiApi::class)

package com.mcal.devtools

import com.mcal.ui.UiScope
import com.mcal.ui.InternalUiApi
import com.mcal.ui.runtime.Composable
import com.mcal.ui.runtime.internal.CompositionBridge

/** Local UI for a previously captured snapshot; refresh it between scene operations. */
@InternalUiApi
public fun UiScope.InspectorPanel(snapshot: InspectorSnapshot, onSelect: (String) -> Unit, maximumRows: Int = 256) {
    require(maximumRows in 1..4096)
    Column {
        Text("UI inspector — " + snapshot.tree.nodes.size + if (snapshot.tree.truncated) "+ nodes" else " nodes")
        for ((index, node) in snapshot.tree.nodes.take(maximumRows).withIndex()) {
            TextButton(onClick = { onSelect(node.key) }, key = CompositionBridge.scopedKey("devtools-node-$index")) {
                val selection = if (node.key == snapshot.selectedKey) "• " else ""
                Text(selection + node.type + "  " + node.key.take(160))
            }
        }
        if (snapshot.tree.nodes.size > maximumRows) Text("More nodes omitted")
    }
}

/** Displays a previously captured snapshot through an ordinary composable call site. */
@Composable
public fun InspectorPanel(snapshot: InspectorSnapshot, onSelect: (String) -> Unit, maximumRows: Int = 256): Unit =
    CompositionBridge.currentScope().InspectorPanel(snapshot, onSelect, maximumRows)
