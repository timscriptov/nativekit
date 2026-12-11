package com.mcal.devtools

import com.mcal.ui.Column
import com.mcal.ui.Text
import com.mcal.ui.TextButton
import com.mcal.ui.runtime.Composable
import com.mcal.ui.runtime.key

/** Local UI for a previously captured snapshot; refresh it between scene operations. */
@Composable
public fun InspectorPanel(snapshot: InspectorSnapshot, onSelect: (String) -> Unit, maximumRows: Int = 256) {
    require(maximumRows in 1..4096)
    Column {
        Text("UI inspector — " + snapshot.tree.nodes.size + if (snapshot.tree.truncated) "+ nodes" else " nodes")
        for ((index, node) in snapshot.tree.nodes.take(maximumRows).withIndex()) {
            key("devtools-node-$index") {
                TextButton(onClick = { onSelect(node.key) }) {
                    val selection = if (node.key == snapshot.selectedKey) "• " else ""
                    Text(selection + node.type + "  " + node.key.take(160))
                }
            }
        }
        if (snapshot.tree.nodes.size > maximumRows) Text("More nodes omitted")
    }
}
