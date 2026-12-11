@file:OptIn(com.mcal.ui.InternalUiApi::class)
@file:Suppress("FunctionName")
package com.mcal.ui

import com.mcal.ui.layout.Alignment
import com.mcal.ui.layout.Arrangement
import com.mcal.ui.layout.SpacedArrangement
import com.mcal.ui.layout.UiAlignment
import com.mcal.ui.layout.UiHorizontalAlignment
import com.mcal.ui.layout.UiHorizontalArrangement
import com.mcal.ui.layout.UiVerticalAlignment
import com.mcal.ui.pager.PageSize
import com.mcal.ui.pager.PagerState
import com.mcal.ui.runtime.Composable
import com.mcal.ui.runtime.internal.CompositionBridge
import com.mcal.ui.text.AnnotatedString
import com.mcal.ui.theme.UiTextStyle
import com.mcal.ui.unit.Dp
import com.mcal.ui.unit.dp
import com.mcal.ui.widget.UiContentScale
import com.mcal.ui.widget.UiIcon
import com.mcal.ui.widget.UiImage
import com.mcal.ui.widget.UiSliderStyle

// Only the internal adapter mentions UiScope. Application content is an ordinary composable lambda.
private fun widgetSlot(content: (@Composable () -> Unit)?): (UiScope.() -> Unit)? =
    content?.let { slot -> { CompositionBridge.invokeContent(slot) } }

@Composable
public fun Column(
    modifier: Modifier = Modifier,
    verticalArrangement: SpacedArrangement = Arrangement.spacedBy(12.dp),
    horizontalAlignment: UiHorizontalAlignment = Alignment.Start,
    content: @Composable () -> Unit,
): Unit = CompositionBridge.currentScope().Column(modifier, verticalArrangement, horizontalAlignment) {
    CompositionBridge.invokeContent(content)
}

@Composable
public fun Row(
    modifier: Modifier = Modifier,
    horizontalArrangement: SpacedArrangement = Arrangement.spacedBy(12.dp),
    verticalAlignment: UiVerticalAlignment = Alignment.Top,
    content: @Composable () -> Unit,
): Unit = CompositionBridge.currentScope().Row(modifier, horizontalArrangement, verticalAlignment) {
    CompositionBridge.invokeContent(content)
}

@Composable
public fun Row(
    modifier: Modifier = Modifier,
    horizontalArrangement: UiHorizontalArrangement,
    verticalAlignment: UiVerticalAlignment = Alignment.Top,
    gap: Dp = 12.dp,
    content: @Composable () -> Unit,
): Unit = CompositionBridge.currentScope().Row(modifier, gap.value, verticalAlignment, horizontalArrangement) {
    CompositionBridge.invokeContent(content)
}

@Composable
public fun Box(
    modifier: Modifier = Modifier,
    contentAlignment: UiAlignment = Alignment.TopStart,
    content: @Composable () -> Unit,
): Unit = CompositionBridge.currentScope().Box(modifier, contentAlignment) { CompositionBridge.invokeContent(content) }

@Composable
public fun Card(
    modifier: Modifier = Modifier.padding(24.dp),
    gap: Dp = 12.dp,
    content: @Composable () -> Unit,
): Unit = CompositionBridge.currentScope().Card(modifier, gap.value) { CompositionBridge.invokeContent(content) }

@Composable
public fun ScrollColumn(
    modifier: Modifier = Modifier,
    verticalArrangement: SpacedArrangement = Arrangement.spacedBy(12.dp),
    content: @Composable () -> Unit,
): Unit = CompositionBridge.currentScope().ScrollColumn(modifier, verticalArrangement.spacing.value) {
    CompositionBridge.invokeContent(content)
}

@Composable
public fun Spacer(modifier: Modifier = Modifier): Unit = CompositionBridge.currentScope().Spacer(modifier)

@Composable
public fun Switch(
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier.width(52.dp).height(48.dp),
    enabled: Boolean = true,
): Unit = CompositionBridge.currentScope().Switch(
    checked = checked,
    onCheckedChange = onCheckedChange,
    modifier = modifier,
    enabled = enabled,
)

@Composable
public fun CircularSlider(
    value: Float,
    onValueChange: (Float)->Unit,
    modifier: Modifier=Modifier.size(240.dp),
    enabled: Boolean=true,
    showThumb: Boolean=true,
): Unit = CompositionBridge.currentScope().CircularSlider(
    value = value,
    onValueChange = onValueChange,
    modifier = modifier,
    enabled = enabled,
    showThumb = showThumb,
)

@Composable
public fun Slider(
    value: Float,
    onValueChange: (Float) -> Unit,
    modifier: Modifier = Modifier.fillMaxWidth(),
    enabled: Boolean = true,
    valueRange: ClosedFloatingPointRange<Float> = 0f..1f,
    steps: Int = 0,
    style: UiSliderStyle? = null,
): Unit = CompositionBridge.currentScope().Slider(
    value = value,
    onValueChange = onValueChange,
    modifier = modifier,
    enabled = enabled,
    valueRange = valueRange,
    steps = steps,
    style = style,
)

@Composable
public fun TextField(
    value: String,
    onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier.fillMaxWidth(),
    enabled: Boolean = true,
    readOnly: Boolean = false,
    label: (@Composable () -> Unit)? = null,
    placeholder: (@Composable () -> Unit)? = null,
    isError: Boolean = false,
    visualTransformation: com.mcal.ui.text.VisualTransformation = com.mcal.ui.text.VisualTransformation.None,
    singleLine: Boolean = true,
    minLines: Int = 1,
    maxLines: Int = Int.MAX_VALUE,
    onSubmit: () -> Unit = {},
): Unit = CompositionBridge.currentScope().TextField(
    value = value,
    onValueChange = onValueChange,
    modifier = modifier,
    enabled = enabled,
    readOnly = readOnly,
    label = widgetSlot(label),
    placeholder = widgetSlot(placeholder),
    isError = isError,
    visualTransformation = visualTransformation,
    singleLine = singleLine,
    minLines = minLines,
    maxLines = maxLines,
    onSubmit = onSubmit,
)

@Composable
public fun OutlinedTextField(
    value: String,
    onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier.fillMaxWidth(),
    enabled: Boolean = true,
    readOnly: Boolean = false,
    label: (@Composable () -> Unit)? = null,
    placeholder: (@Composable () -> Unit)? = null,
    isError: Boolean = false,
    visualTransformation: com.mcal.ui.text.VisualTransformation = com.mcal.ui.text.VisualTransformation.None,
    singleLine: Boolean = true,
    minLines: Int = 1,
    maxLines: Int = Int.MAX_VALUE,
    onSubmit: () -> Unit = {},
): Unit = CompositionBridge.currentScope().OutlinedTextField(
    value = value,
    onValueChange = onValueChange,
    modifier = modifier,
    enabled = enabled,
    readOnly = readOnly,
    label = widgetSlot(label),
    placeholder = widgetSlot(placeholder),
    isError = isError,
    visualTransformation = visualTransformation,
    singleLine = singleLine,
    minLines = minLines,
    maxLines = maxLines,
    onSubmit = onSubmit,
)

@Composable
public fun BasicTextField(
    value: String,
    onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier.fillMaxWidth(),
    enabled: Boolean = true,
    readOnly: Boolean = false,
    singleLine: Boolean = true,
    onSubmit: () -> Unit = {},
): Unit = CompositionBridge.currentScope().BasicTextField(
    value = value,
    onValueChange = onValueChange,
    modifier = modifier,
    enabled = enabled,
    readOnly = readOnly,
    singleLine = singleLine,
    onSubmit = onSubmit,
)

@Composable
public fun BasicTextField(
    value: com.mcal.ui.text.input.TextFieldValue,
    onValueChange: (com.mcal.ui.text.input.TextFieldValue) -> Unit,
    modifier: Modifier = Modifier.fillMaxWidth(),
    enabled: Boolean = true,
    readOnly: Boolean = false,
    singleLine: Boolean = true,
    onSubmit: () -> Unit = {},
): Unit = CompositionBridge.currentScope().BasicTextField(
    value = value,
    onValueChange = onValueChange,
    modifier = modifier,
    enabled = enabled,
    readOnly = readOnly,
    singleLine = singleLine,
    onSubmit = onSubmit,
)

@Composable
public fun OutlinedTextField(
    value: com.mcal.ui.text.input.TextFieldValue,
    onValueChange: (com.mcal.ui.text.input.TextFieldValue) -> Unit,
    modifier: Modifier = Modifier.fillMaxWidth(),
    enabled: Boolean = true,
    readOnly: Boolean = false,
    label: (@Composable () -> Unit)? = null,
    placeholder: (@Composable () -> Unit)? = null,
    isError: Boolean = false,
    singleLine: Boolean = true,
    onSubmit: () -> Unit = {},
): Unit = CompositionBridge.currentScope().OutlinedTextField(
    value = value,
    onValueChange = onValueChange,
    modifier = modifier,
    enabled = enabled,
    readOnly = readOnly,
    label = widgetSlot(label),
    placeholder = widgetSlot(placeholder),
    isError = isError,
    singleLine = singleLine,
    onSubmit = onSubmit,
)

@Composable
public fun TextField(
    value: com.mcal.ui.text.input.TextFieldValue,
    onValueChange: (com.mcal.ui.text.input.TextFieldValue) -> Unit,
    modifier: Modifier = Modifier.fillMaxWidth(),
    enabled: Boolean = true,
    readOnly: Boolean = false,
    label: (@Composable () -> Unit)? = null,
    placeholder: (@Composable () -> Unit)? = null,
    isError: Boolean = false,
    singleLine: Boolean = true,
    onSubmit: () -> Unit = {},
): Unit = CompositionBridge.currentScope().TextField(
    value = value,
    onValueChange = onValueChange,
    modifier = modifier,
    enabled = enabled,
    readOnly = readOnly,
    label = widgetSlot(label),
    placeholder = widgetSlot(placeholder),
    isError = isError,
    singleLine = singleLine,
    onSubmit = onSubmit,
)

@Composable
public fun DropdownMenu(
    expanded: Boolean,
    onDismissRequest: ()->Unit,
    anchorTag: String,
    modifier: Modifier=Modifier.width(288.dp).height(320.dp),
    content: @Composable () -> Unit,
): Unit = CompositionBridge.currentScope().DropdownMenu(
    expanded = expanded,
    onDismissRequest = onDismissRequest,
    anchorTag = anchorTag,
    modifier = modifier,
    content = { CompositionBridge.invokeContent(content) },
)

@Composable
public fun ContextMenu(
    onDismissRequest: ()->Unit,
    anchorTag: String,
    itemCount: Int,
    label: String,
    modifier: Modifier=Modifier.width(304.dp),
    header: (@Composable () -> Unit)?=null,
    content: @Composable () -> Unit,
): Unit = CompositionBridge.currentScope().ContextMenu(
    onDismissRequest = onDismissRequest,
    anchorTag = anchorTag,
    itemCount = itemCount,
    label = label,
    modifier = modifier,
    header = widgetSlot(header),
    content = { CompositionBridge.invokeContent(content) },
)

@Composable
public fun BottomSheet(
    onDismissRequest: ()->Unit,
    height: Dp,
    modifier: Modifier=Modifier,
    content: @Composable () -> Unit,
): Unit = CompositionBridge.currentScope().BottomSheet(
    onDismissRequest = onDismissRequest,
    height = height.value,
    modifier = modifier,
    content = { CompositionBridge.invokeContent(content) },
)

@Composable
public fun AlertDialog(
    onDismissRequest: () -> Unit,
    confirmButton: @Composable () -> Unit,
    modifier: Modifier = Modifier.fillMaxWidth().maxWidth(680.dp).centered(),
    dismissButton: (@Composable () -> Unit)? = null,
    title: @Composable () -> Unit,
    text: @Composable () -> Unit,
): Unit = CompositionBridge.currentScope().AlertDialog(
    onDismissRequest = onDismissRequest,
    confirmButton = { CompositionBridge.invokeContent(confirmButton) },
    modifier = modifier,
    dismissButton = widgetSlot(dismissButton),
    title = { CompositionBridge.invokeContent(title) },
    text = { CompositionBridge.invokeContent(text) },
)

@Composable
public fun Skeleton(
    modifier: Modifier = Modifier.fillMaxWidth().height(16.dp),
    radius: Dp = 8.dp,
    color: Int? = null,
    highlightColor: Int? = null,
): Unit = CompositionBridge.currentScope().Skeleton(
    modifier = modifier,
    radius = radius.value,
    color = color,
    highlightColor = highlightColor,
)

@Composable
public fun Canvas(
    modifier: Modifier = Modifier,
    onDraw: com.mcal.ui.graphics.drawscope.DrawScope.() -> Unit,
): Unit = CompositionBridge.currentScope().Canvas(
    modifier = modifier,
    onDraw = onDraw,
)

@Composable
public fun HorizontalDivider(
    modifier: Modifier = Modifier.fillMaxWidth(),
    thickness: Dp = 1.dp,
    color: Int? = null,
): Unit = CompositionBridge.currentScope().HorizontalDivider(
    modifier = modifier,
    thickness = thickness.value,
    color = color,
)

@Composable
public fun VerticalDivider(
    modifier: Modifier = Modifier,
    thickness: Dp = 1.dp,
    color: Int? = null,
): Unit = CompositionBridge.currentScope().VerticalDivider(
    modifier = modifier,
    thickness = thickness.value,
    color = color,
)

@Composable
public fun Surface(
    modifier: Modifier = Modifier,
    color: Int = CompositionBridge.currentScope().theme.colors.surfaceContainer,
    radius: Dp = CompositionBridge.currentScope().theme.shapes.large.dp,
    content: @Composable () -> Unit,
): Unit = CompositionBridge.currentScope().Surface(
    modifier = modifier,
    color = color,
    radius = radius.value,
    content = { CompositionBridge.invokeContent(content) },
)

@Composable
public fun Tooltip(
    text: String,
    modifier: Modifier = Modifier.fillMaxWidth(),
    content: @Composable () -> Unit,
): Unit = CompositionBridge.currentScope().Tooltip(
    text = text,
    modifier = modifier,
    content = { CompositionBridge.invokeContent(content) },
)

@Composable
public fun Checkbox(
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier.width(48.dp).height(48.dp),
    enabled: Boolean = true,
    label: String = "",
): Unit = CompositionBridge.currentScope().Checkbox(
    checked = checked,
    onCheckedChange = onCheckedChange,
    modifier = modifier,
    enabled = enabled,
    label = label,
)

@Composable
public fun RadioButton(
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier.width(48.dp).height(48.dp),
    enabled: Boolean = true,
    label: String = "",
): Unit = CompositionBridge.currentScope().RadioButton(
    selected = selected,
    onClick = onClick,
    modifier = modifier,
    enabled = enabled,
    label = label,
)

@Composable
public fun Button(
    onClick: () -> Unit,
    modifier: Modifier = Modifier.fillMaxWidth(),
    enabled: Boolean = true,
    content: @Composable () -> Unit,
): Unit = CompositionBridge.currentScope().Button(
    onClick = onClick,
    modifier = modifier,
    enabled = enabled,
    content = { CompositionBridge.invokeContent(content) },
)

@Composable
public fun FilledTonalButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier.fillMaxWidth(),
    enabled: Boolean = true,
    contentPadding: com.mcal.ui.layout.PaddingValues,
    content: @Composable () -> Unit,
): Unit = CompositionBridge.currentScope().FilledTonalButton(
    onClick = onClick,
    modifier = modifier,
    enabled = enabled,
    contentPadding = contentPadding,
    content = { CompositionBridge.invokeContent(content) },
)

@Composable
public fun FilledTonalButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier.fillMaxWidth(),
    enabled: Boolean = true,
    content: @Composable () -> Unit,
): Unit = CompositionBridge.currentScope().FilledTonalButton(
    onClick = onClick,
    modifier = modifier,
    enabled = enabled,
    content = { CompositionBridge.invokeContent(content) },
)

@Composable
public fun TextButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier.fillMaxWidth(),
    enabled: Boolean = true,
    contentPadding: com.mcal.ui.layout.PaddingValues,
    content: @Composable () -> Unit,
): Unit = CompositionBridge.currentScope().TextButton(
    onClick = onClick,
    modifier = modifier,
    enabled = enabled,
    contentPadding = contentPadding,
    content = { CompositionBridge.invokeContent(content) },
)

@Composable
public fun TextButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier.fillMaxWidth(),
    enabled: Boolean = true,
    content: @Composable () -> Unit,
): Unit = CompositionBridge.currentScope().TextButton(
    onClick = onClick,
    modifier = modifier,
    enabled = enabled,
    content = { CompositionBridge.invokeContent(content) },
)

@Composable
public fun OutlinedButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier.fillMaxWidth(),
    enabled: Boolean = true,
    contentPadding: com.mcal.ui.layout.PaddingValues,
    content: @Composable () -> Unit,
): Unit = CompositionBridge.currentScope().OutlinedButton(
    onClick = onClick,
    modifier = modifier,
    enabled = enabled,
    contentPadding = contentPadding,
    content = { CompositionBridge.invokeContent(content) },
)

@Composable
public fun OutlinedButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier.fillMaxWidth(),
    enabled: Boolean = true,
    content: @Composable () -> Unit,
): Unit = CompositionBridge.currentScope().OutlinedButton(
    onClick = onClick,
    modifier = modifier,
    enabled = enabled,
    content = { CompositionBridge.invokeContent(content) },
)

@Composable
public fun ElevatedButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier.fillMaxWidth(),
    enabled: Boolean = true,
    content: @Composable () -> Unit,
): Unit = CompositionBridge.currentScope().ElevatedButton(
    onClick = onClick,
    modifier = modifier,
    enabled = enabled,
    content = { CompositionBridge.invokeContent(content) },
)

@Composable
public fun TabRow(
    modifier: Modifier = Modifier.fillMaxWidth(),
    content: @Composable () -> Unit,
): Unit = CompositionBridge.currentScope().TabRow(
    modifier = modifier,
    content = { CompositionBridge.invokeContent(content) },
)

@Composable
public fun ScrollableTabRow(
    modifier: Modifier = Modifier.fillMaxWidth(),
    tabWidth: Dp = 144.dp,
    content: @Composable () -> Unit,
): Unit = CompositionBridge.currentScope().ScrollableTabRow(
    modifier = modifier,
    tabWidth = tabWidth.value,
    content = { CompositionBridge.invokeContent(content) },
)

@Composable
public fun Tab(
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    content: @Composable () -> Unit,
): Unit = CompositionBridge.currentScope().Tab(
    selected = selected,
    onClick = onClick,
    modifier = modifier,
    enabled = enabled,
    content = { CompositionBridge.invokeContent(content) },
)

@Composable
public fun IconButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier.width(48.dp).height(48.dp),
    enabled: Boolean = true,
    contentDescription: String = "",
    content: @Composable () -> Unit,
): Unit = CompositionBridge.currentScope().IconButton(
    onClick = onClick,
    modifier = modifier,
    enabled = enabled,
    contentDescription = contentDescription,
    content = { CompositionBridge.invokeContent(content) },
)

@Composable
public fun NavigationBarItem(
    selected: Boolean,
    onClick: ()->Unit,
    icon: @Composable () -> Unit,
    label: @Composable () -> Unit,
    modifier: Modifier=Modifier.weight().height(56.dp),
    enabled: Boolean=true,
): Unit = CompositionBridge.currentScope().NavigationBarItem(
    selected = selected,
    onClick = onClick,
    icon = { CompositionBridge.invokeContent(icon) },
    label = { CompositionBridge.invokeContent(label) },
    modifier = modifier,
    enabled = enabled,
)

@Composable
public fun NavigationDrawerItem(
    label: @Composable () -> Unit,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier.fillMaxWidth(),
    enabled: Boolean = true,
): Unit = CompositionBridge.currentScope().NavigationDrawerItem(
    label = { CompositionBridge.invokeContent(label) },
    selected = selected,
    onClick = onClick,
    modifier = modifier,
    enabled = enabled,
)

@Composable
public fun FilledTonalIconButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier.size(48.dp),
    enabled: Boolean = true,
    contentDescription: String = "",
    content: @Composable () -> Unit,
): Unit = CompositionBridge.currentScope().FilledTonalIconButton(
    onClick = onClick,
    contentDescription = contentDescription,
    modifier = modifier,
    enabled = enabled,
    content = { CompositionBridge.invokeContent(content) },
)

@Composable
public fun ListItem(
    headline: String,
    supportingText: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier.fillMaxWidth(),
    leadingImage: UiImage? = null,
    selected: Boolean = false,
): Unit = CompositionBridge.currentScope().ListItem(
    headline = headline,
    supportingText = supportingText,
    onClick = onClick,
    modifier = modifier,
    leadingImage = leadingImage,
    selected = selected,
)

@Composable
public fun SearchField(
    value: String,
    onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier.fillMaxWidth(),
    hint: String = com.mcal.localization.StringResources.text("text.search",CompositionBridge.currentScope().theme.locale),
    clearLabel: String = com.mcal.localization.StringResources.text("action.clear_search",CompositionBridge.currentScope().theme.locale),
    enabled: Boolean = true,
    onSearch: () -> Unit = {},
): Unit = CompositionBridge.currentScope().SearchField(
    value = value,
    onValueChange = onValueChange,
    modifier = modifier,
    hint = hint,
    clearLabel = clearLabel,
    enabled = enabled,
    onSearch = onSearch,
)

@Composable
public fun LinearProgressIndicator(
    progress: Float,
    modifier: Modifier = Modifier.fillMaxWidth(),
): Unit = CompositionBridge.currentScope().LinearProgressIndicator(
    progress = progress,
    modifier = modifier,
)

@Composable
public fun LinearProgressIndicator(
    progress: Float,
    modifier: Modifier = Modifier.fillMaxWidth(),
    color: Int,
    trackColor: Int = CompositionBridge.currentScope().theme.colors.primaryContainer,
): Unit = CompositionBridge.currentScope().LinearProgressIndicator(
    progress = progress,
    modifier = modifier,
    color = color,
    trackColor = trackColor,
)

@Composable
public fun CircularProgressIndicator(
    progress: Float? = null,
    modifier: Modifier = Modifier.width(40.dp).height(40.dp),
): Unit = CompositionBridge.currentScope().CircularProgressIndicator(
    progress = progress,
    modifier = modifier,
)

/** Null style/color overrides inherit the surrounding widget's typography and content color. */
@Composable
public fun Text(
    text: String,
    modifier: Modifier = Modifier,
    style: UiTextStyle? = null,
    color: Int? = null,
    maxLines: Int = Int.MAX_VALUE,
) {
    val scope = CompositionBridge.currentScope()
    if (modifier === Modifier) {
        when {
            style == null && color == null -> scope.Text(text, maxLines = maxLines)
            style == null -> scope.Text(text, color = color, maxLines = maxLines)
            color == null -> scope.Text(text, style = style, maxLines = maxLines)
            else -> scope.Text(text, style = style, color = color, maxLines = maxLines)
        }
    } else {
        when {
            style == null && color == null -> scope.Text(text, modifier, maxLines = maxLines)
            style == null -> scope.Text(text, modifier, color = color, maxLines = maxLines)
            color == null -> scope.Text(text, modifier, style = style, maxLines = maxLines)
            else -> scope.Text(text, modifier, style, color, maxLines)
        }
    }
}

@Composable
public fun Text(
    text: AnnotatedString,
    modifier: Modifier = Modifier,
    style: UiTextStyle? = null,
    color: Int? = null,
    maxLines: Int = Int.MAX_VALUE,
    onSpanClick: ((String?) -> Unit)? = null,
) {
    val scope = CompositionBridge.currentScope()
    when {
        style == null && color == null -> scope.Text(text, modifier, maxLines = maxLines, onSpanClick = onSpanClick)
        style == null -> scope.Text(text, modifier, color = color, maxLines = maxLines, onSpanClick = onSpanClick)
        color == null -> scope.Text(text, modifier, style = style, maxLines = maxLines, onSpanClick = onSpanClick)
        else -> scope.Text(text, modifier, style, color, maxLines, onSpanClick)
    }
}

@Composable
public fun Icon(
    image: UiIcon,
    contentDescription: String? = null,
    modifier: Modifier = Modifier.size(24.dp),
    tint: Int? = null,
) {
    val scope = CompositionBridge.currentScope()
    if (tint == null) scope.Icon(image, contentDescription, modifier)
    else scope.Icon(image, contentDescription, modifier, tint)
}

@Composable
public fun Image(
    image: UiImage,
    contentDescription: String? = null,
    modifier: Modifier = Modifier.width(image.width.dp).height(image.height.dp),
    alignment: UiAlignment = Alignment.Center,
    contentScale: UiContentScale = UiContentScale.Fit,
    tint: Int = -1,
    cornerRadius: Dp = 0.dp,
): Unit = CompositionBridge.currentScope().Image(image, contentDescription, modifier, tint, contentScale, cornerRadius.value, alignment)

@Composable
public fun HorizontalPager(
    state: PagerState,
    modifier: Modifier = Modifier.fillMaxSize(),
    pageSize: PageSize = PageSize.Fill,
    pageSpacing: Dp = 0.dp,
    userScrollEnabled: Boolean = true,
    key: ((Int) -> Any)? = null,
    pageContent: @Composable (Int) -> Unit,
): Unit = CompositionBridge.currentScope().HorizontalPager(state, modifier, pageSize, pageSpacing.value, userScrollEnabled, key) { page ->
    CompositionBridge.invokeContent { pageContent(page) }
}

@Composable
public fun VerticalPager(
    state: PagerState,
    modifier: Modifier = Modifier.fillMaxSize(),
    pageSize: PageSize = PageSize.Fill,
    pageSpacing: Dp = 0.dp,
    userScrollEnabled: Boolean = true,
    key: ((Int) -> Any)? = null,
    pageContent: @Composable (Int) -> Unit,
): Unit = CompositionBridge.currentScope().VerticalPager(state, modifier, pageSize, pageSpacing.value, userScrollEnabled, key) { page ->
    CompositionBridge.invokeContent { pageContent(page) }
}

@Composable
public fun WheelPicker(
    values: List<String>,
    selectedIndex: Int,
    onSelectionChange: (Int) -> Unit,
    modifier: Modifier = Modifier,
    rowHeight: Dp = 44.dp,
): Unit = CompositionBridge.currentScope().WheelPicker(values, selectedIndex, onSelectionChange, modifier, rowHeight.value)

@Composable
public fun DatePicker(
    value: UiDate,
    onValueChange: (UiDate) -> Unit,
    monthNames: List<String>,
    modifier: Modifier = Modifier,
    minimumYear: Int = 1900,
    maximum: UiDate = UiDate(31, 12, 2100),
): Unit = CompositionBridge.currentScope().DatePicker(value, onValueChange, monthNames, modifier, minimumYear, maximum)

/** Null state/indicator select the SDK's remembered state and existing animated indicator. */
@Composable
public fun PullToRefreshBox(
    isRefreshing: Boolean,
    onRefresh: () -> Unit,
    modifier: Modifier = Modifier.fillMaxSize(),
    state: PullToRefreshState? = null,
    enabled: Boolean = true,
    threshold: Dp = 80.dp,
    indicator: (@Composable (PullToRefreshState, Boolean) -> Unit)? = null,
    content: @Composable () -> Unit,
) {
    val scope = CompositionBridge.currentScope()
    val body: UiScope.() -> Unit = { CompositionBridge.invokeContent(content) }
    val decoration: (UiScope.(PullToRefreshState, Boolean) -> Unit)? = indicator?.let { slot ->
        { value, loading -> CompositionBridge.invokeContent { slot(value, loading) } }
    }
    when {
        state == null && decoration == null -> scope.PullToRefreshBox(isRefreshing, onRefresh, modifier, enabled = enabled, threshold = threshold.value, content = body)
        state == null -> scope.PullToRefreshBox(isRefreshing, onRefresh, modifier, enabled = enabled, threshold = threshold.value, indicator = requireNotNull(decoration), content = body)
        decoration == null -> scope.PullToRefreshBox(isRefreshing, onRefresh, modifier, state, enabled, threshold.value, content = body)
        else -> scope.PullToRefreshBox(isRefreshing, onRefresh, modifier, state, enabled, threshold.value, decoration, body)
    }
}

/**
 * Places one SDK/system surface at this composable call site. Removing it immediately detaches
 * callbacks and the scene joins its owned finalizers before releasing the host.
 */
@Composable
public fun NativeSurface(surface: NativeSurface, modifier: Modifier = Modifier): Unit =
    // NativeSurface's backend already qualifies this local key with the current composition path.
    CompositionBridge.currentScope().NativeSurface("surface", modifier, surface)

/** SDK integration boundary for effects whose local state must invalidate only their subtree. */
@InternalUiApi
@Composable
public fun RecomposeScope(content: @Composable () -> Unit): Unit =
    CompositionBridge.currentScope().RecomposeScope(CompositionBridge.scopedKey("recompose")) {
        CompositionBridge.invokeContent(content)
    }
