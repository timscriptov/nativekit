package com.mcal.devtools

import com.mcal.ui.UiScope

/** Local UI for a previously captured snapshot; refresh it between scene operations. */
public fun UiScope.InspectorPanel(snapshot: InspectorSnapshot, onSelect: (String) -> Unit, maximumRows: Int = 256) {
    require(maximumRows in 1..4096)
    Column {
        Text("UI inspector — " + snapshot.tree.nodes.size + if (snapshot.tree.truncated) "+ nodes" else " nodes")
        for ((index, node) in snapshot.tree.nodes.take(maximumRows).withIndex()) {
            TextButton(onClick = { onSelect(node.key) }, key = "devtools-node-$index") {
                val selection = if (node.key == snapshot.selectedKey) "• " else ""
                Text(selection + node.type + "  " + node.key.take(160))
            }
        }
        if (snapshot.tree.nodes.size > maximumRows) Text("More nodes omitted")
    }
}
