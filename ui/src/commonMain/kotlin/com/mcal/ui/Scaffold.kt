package com.mcal.ui

import com.mcal.ui.layout.Arrangement
import com.mcal.ui.runtime.Composable
import com.mcal.ui.unit.dp

@Composable
public fun Scaffold(
    modifier: Modifier = Modifier,
    topBar: (@Composable () -> Unit)? = null,
    bottomBar: (@Composable () -> Unit)? = null,
    content: @Composable () -> Unit,
) {
    Column(modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(0.dp)) {
        if (topBar != null) Box(Modifier.fillMaxWidth()) { topBar() }
        Box(Modifier.fillMaxWidth().weight()) { content() }
        if (bottomBar != null) Box(Modifier.fillMaxWidth()) { bottomBar() }
    }
}
