package com.mcal.ui

import com.mcal.ui.layout.UiHorizontalArrangement
import com.mcal.ui.layout.UiHorizontalAlignment
import com.mcal.ui.layout.UiModifier
import com.mcal.ui.layout.UiVerticalAlignment
import com.mcal.ui.lazy.LazyListScope
import com.mcal.ui.lazy.LazyListState
import com.mcal.ui.runtime.UiScene
import com.mcal.ui.runtime.UiState
import com.mcal.ui.theme.UiTextStyle
import com.mcal.ui.theme.UiTheme
import com.mcal.ui.widget.UiButtonStyle
import com.mcal.ui.widget.UiIcon
import com.mcal.ui.widget.UiImage
import com.mcal.ui.widget.UiNode
import com.mcal.ui.widget.UiSliderStyle
import kotlin.reflect.KType
import kotlin.reflect.typeOf

/**
 * Declarative Kotlin DSL. Explicit keys keep focus, scroll and state stable across recomposition.
 */
@Suppress("FunctionName")
@UiDsl
public class UiScope
internal constructor(
    private val scene: UiScene,
    public val theme: UiTheme,
    private val path: String = "@content/",
    private val textStyle: UiTextStyle = theme.typography.body,
    private val textColor: Int? = null,
    private val centeredText: Boolean = false,
    private val tabWidth: Float? = null,
) {
    public fun WithTheme(value:UiTheme,content:UiScope.()->Unit){
        val key=autoKey();val nodes=UiScope(scene,value,childPath(key),value.typography.body,value.colors.onSurface).compose(content).children
        fun apply(node:UiNode){
            if(node.localTheme==null)node.localTheme=value
            if(node is UiNode.Group)node.children.forEach(::apply)
            if(node is UiNode.Button)node.content?.let(::apply)
        }
        nodes.forEach(::apply);children.addAll(nodes)
    }
    private fun addModal(node:UiNode.Dialog){
        fun inherit(value:UiNode){if(value.localTheme==null)value.localTheme=theme;if(value is UiNode.Group)value.children.forEach(::inherit);if(value is UiNode.Button)value.content?.let(::inherit)}
        inherit(node);scene.addOverlay(node)
    }
    public fun EmojiImages(provider:(com.mcal.emoji.Emoji)->UiImage?){scene.emojiImages=provider}
    public fun OnTextFieldFocus(observer:(String?)->Unit){scene.onTextFieldFocus=observer}
    public val viewportHeight:Float get()=scene.viewportHeight
    public val windowSize:com.mcal.ui.geometry.Size get()=scene.windowSize

    public fun FocusOnEnter(tag:String):Unit {val requested=remember("initial-focus-$tag"){false};if(!requested.value){requested.value=true;scene.focusAfterLayout(tag)}}

    internal fun invalidateScene() = scene.invalidate()

    internal fun lazyPager(
        state: com.mcal.ui.pager.PagerState,
        modifier: Modifier,
        pageSize: com.mcal.ui.pager.PageSize,
        gap: Float,
        enabled: Boolean,
        horizontal: Boolean,
        content: LazyListScope.() -> Unit,
    ) {
        val identity = modifier.testTag ?: autoKey()
        children.add(scene.lazyList(identity, modifier, gap, state.list,
            LazyListScope().apply(content),
            if (horizontal) UiNode.Axis.Horizontal else UiNode.Axis.Vertical,
            state, pageSize, enabled))
    }

    internal fun refreshGroup(
        modifier: Modifier,
        state: PullToRefreshState,
        content: UiScope.() -> Unit,
        indicator: UiScope.() -> Unit,
    ) {
        val key = modifier.testTag ?: autoKey()
        val scope = UiScope(scene, theme, childPath(key), textStyle, textColor)
        scope.Box(Modifier.fillMaxSize(), content)
        scope.Box(Modifier.fillMaxWidth(), indicator)
        children.add(UiNode.Refresh(key, modifier, scope.children.toList(), state))
    }

    internal val children = ArrayList<UiNode>()
    private var position = 0
    private val stateKeys = HashSet<String>()

    private fun autoKey(): String = "$path${position++}"

    private fun childPath(key: String): String = if (key.startsWith('@')) "$key/" else "$path$key/"

    public inline fun <reified T> remember(key: String, noinline initial: () -> T): UiState<T> =
        rememberTyped(key, typeOf<T>(), initial)

    @PublishedApi
    internal fun <T> rememberTyped(key: String, type: KType, initial: () -> T): UiState<T> {
        require(stateKeys.add(key)) { "Duplicate state key: $key" }
        // A conditional sibling can change an ordinary Kotlin call's ordinal.
        // Never reinterpret a previously boxed value as an unrelated Native object.
        return scene.remember("$path:state:$key:$type", initial)
    }

    public inline fun <reified T> remember(noinline calculation: () -> T): T =
        rememberValue(typeOf<T>(), calculation)

    @PublishedApi
    internal fun <T> rememberValue(type:KType, calculation: () -> T): T =
        rememberTyped(autoKey(), type, calculation).value

    /** Disposes when the keys change, this declaration leaves composition, or the scene closes. */
    public fun DisposableEffect(key: String, vararg keys: Any?, effect: () -> AutoCloseable) {
        scene.effect("$path:effect:$key", keys.toList(), effect)
    }

    public fun LaunchedEffect(
        key: String,
        vararg keys: Any?,
        minimum: com.mcal.lifecycle.LifecycleState = com.mcal.lifecycle.LifecycleState.Started,
        block: suspend kotlinx.coroutines.CoroutineScope.() -> Unit,
    ) {
        scene.launchedEffect("$path:effect:$key", keys.toList(), minimum, block)
    }

    public inline fun <reified T> rememberSaveable(
        key: String,
        saver: com.mcal.ui.runtime.UiSaver<T>,
        noinline initial: () -> T,
    ): UiState<T> = rememberSaveableTyped(key, typeOf<T>(), saver, initial)

    @PublishedApi
    internal fun <T> rememberSaveableTyped(key: String, type: KType, saver: com.mcal.ui.runtime.UiSaver<T>, initial: () -> T): UiState<T> {
        require(stateKeys.add(key)) { "Duplicate state key: $key" }
        return scene.rememberSaveable("$path:state:$key:$type", saver, initial)
    }

    public fun rememberLazyListState(
        initialFirstVisibleItemIndex: Int = 0,
        initialFirstVisibleItemScrollOffset: Float = 0f,
    ): LazyListState = rememberLazyListState(autoKey(), initialFirstVisibleItemIndex, initialFirstVisibleItemScrollOffset)

    public fun rememberLazyListState(
        key: String,
        initialFirstVisibleItemIndex: Int = 0,
        initialFirstVisibleItemScrollOffset: Float = 0f,
    ): LazyListState {
        require(stateKeys.add(key)) { "Duplicate state key: $key" }
        return scene.rememberListState("$path:state:$key:LazyListState") {
            LazyListState(initialFirstVisibleItemIndex, initialFirstVisibleItemScrollOffset)
        }
    }

    public fun Column(
        modifier: UiModifier = UiModifier(),
        verticalArrangement: com.mcal.ui.layout.SpacedArrangement,
        content: UiScope.() -> Unit,
    ): Unit = Column(modifier, verticalArrangement.spacing.value, content)

    public fun Column(
        modifier: UiModifier = UiModifier(),
        verticalArrangement: com.mcal.ui.layout.SpacedArrangement =
            com.mcal.ui.layout.Arrangement.spacedBy(com.mcal.ui.unit.Dp(12f)),
        horizontalAlignment: com.mcal.ui.layout.UiHorizontalAlignment,
        content: UiScope.() -> Unit,
    ): Unit =
        group(
            modifier.testTag ?: autoKey(),
            modifier,
            UiNode.Axis.Vertical,
            verticalArrangement.spacing.value,
            horizontalAlignment = horizontalAlignment,
            content = content,
        )

    public fun Row(
        modifier: UiModifier = UiModifier(),
        horizontalArrangement: com.mcal.ui.layout.SpacedArrangement,
        verticalAlignment: UiVerticalAlignment = UiVerticalAlignment.Top,
        content: UiScope.() -> Unit,
    ): Unit =
        Row(modifier, horizontalArrangement.spacing.value, verticalAlignment, content = content)

    public fun Switch(
        checked: Boolean,
        onCheckedChange: (Boolean) -> Unit,
        modifier: UiModifier = UiModifier().width(52f).height(48f),
        enabled: Boolean = true,
    ) {
        val fitted =
            if (modifier.width == null && !modifier.fillWidth && modifier.weight == 0f)
                modifier.width(52f)
            else modifier
        children.add(
            UiNode.Toggle(
                modifier.testTag ?: autoKey(),
                fitted,
                modifier.contentDescription.orEmpty(),
                checked,
                enabled,
                onCheckedChange,
                compact = true,
            ),
        )
    }

    public fun CircularSlider(value:Float,onValueChange:(Float)->Unit,modifier:UiModifier=UiModifier().size(240f),enabled:Boolean=true,showThumb:Boolean=true):Unit {
        children.add(UiNode.Slider(modifier.testTag ?: autoKey(),modifier,modifier.contentDescription.orEmpty(),value.coerceIn(0f,1f),0f..1f,0,enabled,onValueChange,showLabel=false,circular=true,showThumb=showThumb))
    }

    public fun Slider(
        value: Float,
        onValueChange: (Float) -> Unit,
        modifier: UiModifier = UiModifier().fillMaxWidth(),
        enabled: Boolean = true,
        valueRange: ClosedFloatingPointRange<Float> = 0f..1f,
        steps: Int = 0,
        style: UiSliderStyle? = null,
    ): Unit =
        slider(
            modifier.testTag ?: autoKey(),
            modifier.contentDescription.orEmpty(),
            value,
            valueRange,
            modifier,
            steps,
            enabled,
            null,
            onValueChange,
            showLabel = false,
            style = style,
        )

    private fun slotText(content: (UiScope.() -> Unit)?): String {
        if (content == null) return ""
        val nodes = UiScope(scene, theme, "$path@decoration/").compose(content).children
        fun text(node: UiNode): String =
            when (node) {
                is UiNode.Text -> node.text
                is UiNode.Group -> node.children.joinToString(" ", transform = ::text)
                else -> ""
            }
        return nodes.joinToString(" ", transform = ::text)
    }

    public fun TextField(
        value: String,
        onValueChange: (String) -> Unit,
        modifier: UiModifier = UiModifier().fillMaxWidth(),
        enabled: Boolean = true,
        readOnly: Boolean = false,
        label: (UiScope.() -> Unit)? = null,
        placeholder: (UiScope.() -> Unit)? = null,
        isError: Boolean = false,
        visualTransformation: com.mcal.ui.text.VisualTransformation =
            com.mcal.ui.text.VisualTransformation.None,
        singleLine: Boolean = true,
        minLines: Int = 1,
        maxLines: Int = Int.MAX_VALUE,
        onSubmit: () -> Unit = {},
    ) {
        emitTextField(
            value,
            onValueChange,
            modifier,
            enabled,
            slotText(label),
            slotText(placeholder),
            isError,
            visualTransformation,
            singleLine,
            minLines,
            maxLines,
            onSubmit,
            outlined = false,
            floatingLabel = label != null,
            readOnly = readOnly,
        )
    }

    public fun OutlinedTextField(
        value: String,
        onValueChange: (String) -> Unit,
        modifier: UiModifier = UiModifier().fillMaxWidth(),
        enabled: Boolean = true,
        readOnly: Boolean = false,
        label: (UiScope.() -> Unit)? = null,
        placeholder: (UiScope.() -> Unit)? = null,
        isError: Boolean = false,
        visualTransformation: com.mcal.ui.text.VisualTransformation =
            com.mcal.ui.text.VisualTransformation.None,
        singleLine: Boolean = true,
        minLines: Int = 1,
        maxLines: Int = Int.MAX_VALUE,
        onSubmit: () -> Unit = {},
    ) {
        emitTextField(
            value,
            onValueChange,
            modifier,
            enabled,
            slotText(label),
            slotText(placeholder),
            isError,
            visualTransformation,
            singleLine,
            minLines,
            maxLines,
            onSubmit,
            outlined = true,
            floatingLabel = label != null,
            readOnly = readOnly,
        )
    }

    public fun BasicTextField(
        value: String,
        onValueChange: (String) -> Unit,
        modifier: UiModifier = UiModifier().fillMaxWidth(),
        enabled: Boolean = true,
        readOnly: Boolean = false,
        singleLine: Boolean = true,
        onSubmit: () -> Unit = {},
    ) {
        emitTextField(
            value,
            onValueChange,
            modifier,
            enabled,
            "",
            "",
            false,
            com.mcal.ui.text.VisualTransformation.None,
            singleLine,
            1,
            Int.MAX_VALUE,
            onSubmit,
            outlined = false,
            floatingLabel = false,
            readOnly = readOnly,
        )
    }

    public fun BasicTextField(
        value: com.mcal.ui.text.input.TextFieldValue,
        onValueChange: (com.mcal.ui.text.input.TextFieldValue) -> Unit,
        modifier: UiModifier = UiModifier().fillMaxWidth(),
        enabled: Boolean = true,
        readOnly: Boolean = false,
        singleLine: Boolean = true,
        onSubmit: () -> Unit = {},
    ) {
        emitTextField(
            value.text,
            {},
            modifier,
            enabled,
            "",
            "",
            false,
            com.mcal.ui.text.VisualTransformation.None,
            singleLine,
            1,
            Int.MAX_VALUE,
            onSubmit,
            outlined = false,
            floatingLabel = false,
            readOnly = readOnly,
            editingValue = value,
            onEditingChange = onValueChange,
        )
    }

    public fun OutlinedTextField(
        value: com.mcal.ui.text.input.TextFieldValue,
        onValueChange: (com.mcal.ui.text.input.TextFieldValue) -> Unit,
        modifier: UiModifier = UiModifier().fillMaxWidth(),
        enabled: Boolean = true,
        readOnly: Boolean = false,
        label: (UiScope.() -> Unit)? = null,
        placeholder: (UiScope.() -> Unit)? = null,
        isError: Boolean = false,
        singleLine: Boolean = true,
        onSubmit: () -> Unit = {},
    ) {
        emitTextField(
            value.text,
            {},
            modifier,
            enabled,
            slotText(label),
            slotText(placeholder),
            isError,
            com.mcal.ui.text.VisualTransformation.None,
            singleLine,
            1,
            Int.MAX_VALUE,
            onSubmit,
            outlined = true,
            floatingLabel = label != null,
            readOnly = readOnly,
            editingValue = value,
            onEditingChange = onValueChange,
        )
    }

    public fun TextField(
        value: com.mcal.ui.text.input.TextFieldValue,
        onValueChange: (com.mcal.ui.text.input.TextFieldValue) -> Unit,
        modifier: UiModifier = UiModifier().fillMaxWidth(),
        enabled: Boolean = true,
        readOnly: Boolean = false,
        label: (UiScope.() -> Unit)? = null,
        placeholder: (UiScope.() -> Unit)? = null,
        isError: Boolean = false,
        singleLine: Boolean = true,
        onSubmit: () -> Unit = {},
    ) {
        emitTextField(
            value.text,
            {},
            modifier,
            enabled,
            slotText(label),
            slotText(placeholder),
            isError,
            com.mcal.ui.text.VisualTransformation.None,
            singleLine,
            1,
            Int.MAX_VALUE,
            onSubmit,
            outlined = false,
            floatingLabel = label != null,
            readOnly = readOnly,
            editingValue = value,
            onEditingChange = onValueChange,
        )
    }

    private fun emitTextField(
        value: String,
        onValueChange: (String) -> Unit,
        modifier: UiModifier,
        enabled: Boolean,
        label: String,
        placeholder: String,
        isError: Boolean,
        visualTransformation: com.mcal.ui.text.VisualTransformation,
        singleLine: Boolean,
        minLines: Int,
        maxLines: Int,
        onSubmit: () -> Unit,
        outlined: Boolean,
        floatingLabel: Boolean,
        editingValue: com.mcal.ui.text.input.TextFieldValue? = null,
        onEditingChange: ((com.mcal.ui.text.input.TextFieldValue) -> Unit)? = null,
        readOnly: Boolean = false,
    ) {
        require(minLines > 0 && maxLines >= minLines)
        children.add(
            UiNode.TextField(
                modifier.testTag ?: autoKey(),
                modifier,
                label,
                value,
                enabled,
                onValueChange,
                onSubmit,
                isError,
                placeholder,
                visualTransformation = visualTransformation,
                singleLine = singleLine,
                minLines = minLines,
                maxLines = maxLines,
                outlined = outlined,
                floatingLabel = floatingLabel,
                editingValue = editingValue,
                onEditingChange = onEditingChange,
                readOnly = readOnly,
            ),
        )
    }

    public fun LazyColumn(
        modifier: UiModifier = UiModifier(),
        state: LazyListState? = null,
        verticalArrangement: com.mcal.ui.layout.SpacedArrangement,
        content: LazyListScope.() -> Unit,
    ): Unit = LazyColumn(modifier, state, verticalArrangement.spacing.value, content = content)

    public fun LazyRow(
        modifier: UiModifier = UiModifier(),
        state: LazyListState? = null,
        horizontalArrangement: com.mcal.ui.layout.SpacedArrangement,
        content: LazyListScope.() -> Unit,
    ): Unit = LazyRow(modifier, state, horizontalArrangement.spacing.value, content = content)

    public fun LazyColumn(
        modifier: UiModifier = UiModifier(),
        state: LazyListState? = null,
        gap: Float = 12f,
        key: String? = null,
        content: LazyListScope.() -> Unit,
    ) {
        require(gap.isFinite() && gap >= 0f)
        val identity = modifier.testTag ?: key ?: autoKey()
        val listState = state ?: scene.rememberListState("$path:state:lazy:$identity:LazyListState") { LazyListState() }
        children.add(
            scene.lazyList(
                identity,
                modifier,
                gap,
                listState,
                LazyListScope().apply(content),
                UiNode.Axis.Vertical,
            ),
        )
    }

    public fun LazyRow(
        modifier: UiModifier = UiModifier(),
        state: LazyListState? = null,
        gap: Float = 12f,
        key: String? = null,
        content: LazyListScope.() -> Unit,
    ) {
        require(gap.isFinite() && gap >= 0f)
        val identity = modifier.testTag ?: key ?: autoKey()
        val listState = state ?: scene.rememberListState("$path:state:lazy:$identity:LazyListState") { LazyListState() }
        children.add(
            scene.lazyList(
                identity,
                modifier,
                gap,
                listState,
                LazyListScope().apply(content),
                UiNode.Axis.Horizontal,
            ),
        )
    }

    /** A modal glass popover anchored in window coordinates, outside a pane's clipping/layout. */
    public fun DropdownMenu(
        expanded:Boolean,
        onDismissRequest:()->Unit,
        anchorTag:String,
        modifier:UiModifier=UiModifier().width(288f).height(320f),
        content:UiScope.()->Unit,
    ){
        if(!expanded)return
        val identity=modifier.testTag ?: autoKey()
        val width=minOf(modifier.width ?: 288f,(scene.windowSize.width-16f).coerceAtLeast(0f))
        val height=minOf(modifier.height ?: 320f,(scene.viewportHeight-16f).coerceAtLeast(0f))
        val anchor=scene.anchorBounds(anchorTag)
        val x=((anchor?.right ?: scene.windowSize.width)-width).coerceIn(8f,maxOf(8f,scene.windowSize.width-width-8f))
        val below=(anchor?.bottom ?: scene.viewportHeight*.35f)+6f
        val above=(anchor?.y ?: 8f)-height-6f
        val y=(if(below+height<=scene.viewportHeight-8f)below else if(above>=8f)above else below).coerceIn(8f,maxOf(8f,scene.viewportHeight-height-8f))
        val root=UiScope(scene,theme,childPath(identity))
        root.ScrollColumn(UiModifier().fillWidth().weight(),gap=0f,content=content)
        addModal(UiNode.Dialog(identity,modifier.width(width).height(height).offset(x,y).padding(8f).liquidGlass(),root.children.toList(),"",onDismissRequest,height,0))
    }

    /** A focus-trapped contextual menu with an independent reaction capsule and a scrollable action panel. */
    public fun ContextMenu(
        onDismissRequest:()->Unit,
        anchorTag:String,
        itemCount:Int,
        label:String,
        modifier:UiModifier=UiModifier().width(304f),
        header:(UiScope.()->Unit)?=null,
        content:UiScope.()->Unit,
    ) {
        require(itemCount>0)
        val identity=modifier.testTag ?: autoKey()
        val width=minOf(modifier.width ?: 304f,(scene.windowSize.width-32f).coerceAtLeast(0f))
        val height=minOf(itemCount*48f+16f+(if(header!=null)64f else 0f),(scene.viewportHeight-32f).coerceAtLeast(0f))
        val anchor=scene.anchorBounds(anchorTag)
        val x=(if(anchor==null)(scene.windowSize.width-width)/2 else if(anchor.x<scene.windowSize.width/2)anchor.x else anchor.right-width).coerceIn(16f,maxOf(16f,scene.windowSize.width-width-16f))
        val below=(anchor?.bottom ?: 16f)+8f
        val above=(anchor?.y ?: 16f)-height-8f
        val y=(if(anchor==null)(scene.viewportHeight-height)/2 else if(below+height<=scene.viewportHeight-16f)below else if(above>=16f)above else anchor.y).coerceIn(16f,maxOf(16f,scene.viewportHeight-height-16f))
        val root=UiScope(scene,theme,childPath(identity))
        if(header!=null)root.Surface(UiModifier().fillWidth().height(56f).liquidGlass(),radius=28f){Box(UiModifier().fillMaxSize().padding(4f),contentAlignment=com.mcal.ui.layout.Alignment.Center,content=header)}
        root.Surface(UiModifier().fillWidth().weight().liquidGlass(),radius=24f){ScrollColumn(UiModifier().fillMaxSize().padding(8f),gap=0f,content=content)}
        addModal(UiNode.Dialog(identity,modifier.width(width).height(height).offset(x,y),root.children.toList(),label,onDismissRequest,height,0x33000000,card=false,gap=8f))
    }

    /** Modal bottom sheet in window coordinates. It remains a sheet when the IME is visible. */
    public fun BottomSheet(
        onDismissRequest:()->Unit,
        height:Float,
        modifier:UiModifier=UiModifier(),
        content:UiScope.()->Unit,
    ) {
        val identity=modifier.testTag ?: autoKey()
        val width=minOf(scene.windowSize.width,520f)
        val h=minOf(height.coerceAtLeast(160f),scene.viewportHeight-12f).coerceAtLeast(0f)
        val root=UiScope(scene,theme,childPath(identity))
        root.Surface(UiModifier().fillMaxSize().liquidGlass(),color=theme.colors.surface,radius=28f){
            Column(UiModifier().fillMaxSize(),gap=0f){
                Spacer(UiModifier().height(13f))
                Box(UiModifier().fillWidth().height(4f),contentAlignment=com.mcal.ui.layout.Alignment.TopCenter){
                    Surface(UiModifier().width(36f).height(4f),color=theme.colors.onSurfaceVariant,radius=2f){}
                }
                Spacer(UiModifier().height(22f))
                Row(UiModifier().fillWidth().weight(),gap=0f){
                    Spacer(UiModifier().width(20f))
                    ScrollColumn("$identity/content",UiModifier().weight().fillMaxHeight(),gap=0f){content()}
                    Spacer(UiModifier().width(20f))
                }
                Spacer(UiModifier().height(62f))
            }
        }
        // The extra 28 px places the lower corner radii beyond the viewport.
        addModal(UiNode.Dialog(identity,modifier.width(width).height(h+28f).offset((scene.windowSize.width-width)/2f,scene.viewportHeight-h),root.children.toList(),"",onDismissRequest,h+28f,0x66000000,card=false,gap=0f))
    }

    public fun AlertDialog(
        onDismissRequest: () -> Unit,
        confirmButton: UiScope.() -> Unit,
        modifier: UiModifier = UiModifier().fillWidth().maxWidth(680f).centered(),
        dismissButton: (UiScope.() -> Unit)? = null,
        title: UiScope.() -> Unit,
        text: UiScope.() -> Unit,
    ) {
        val key = autoKey()
        val h = scene.viewportHeight
        val dialogHeight = minOf((h - 32f).coerceAtLeast(0f), maxOf(220f, h * .7f))
        val root = UiScope(scene, theme, childPath(key))
        val heading =
            UiScope(scene, theme, "${childPath(key)}title/", theme.typography.title).compose(title)
        root.ScrollColumn(
            "${childPath(key)}body",
            UiModifier().fillWidth().weight(),
        ) {
            children.add(
                UiNode.Group(
                    "${childPath(key)}title",
                    UiModifier().fillWidth(),
                    UiNode.Axis.Vertical,
                    4f,
                    heading.children.toList(),
                ),
            )
            text()
        }
        root.Row {
            if (dismissButton != null) Column(UiModifier().weight()) { dismissButton() }
            Column(UiModifier().weight()) { confirmButton() }
        }
        fun label(nodes: List<UiNode>): String =
            nodes
                .joinToString(" ") {
                    when (it) {
                        is UiNode.Text -> it.text
                        is UiNode.Group -> label(it.children)
                        else -> ""
                    }
                }
                .trim()
        addModal(
            UiNode.Dialog(
                key,
                modifier.copy(
                    padding = modifier.padding.takeIf { it > 0 } ?: if (h < 320f) 12f else 24f,
                ),
                root.children.toList(),
                label(heading.children),
                onDismissRequest,
                dialogHeight,
            ),
        )
    }

    public fun Column(
        modifier: UiModifier = UiModifier(),
        gap: Float = 12f,
        content: UiScope.() -> Unit,
    ): Unit = Column(modifier.testTag ?: autoKey(), modifier, gap, content)

    public fun Column(
        modifier: UiModifier = UiModifier(),
        gap: Float = 12f,
        horizontalAlignment: com.mcal.ui.layout.UiHorizontalAlignment,
        content: UiScope.() -> Unit,
    ): Unit = Column(modifier, com.mcal.ui.layout.Arrangement.spacedBy(com.mcal.ui.unit.Dp(gap)), horizontalAlignment, content)

    public fun Row(
        modifier: UiModifier = UiModifier(),
        gap: Float = 12f,
        verticalAlignment: UiVerticalAlignment = UiVerticalAlignment.Top,
        horizontalArrangement: UiHorizontalArrangement = UiHorizontalArrangement.Start,
        content: UiScope.() -> Unit,
    ): Unit =
        Row(
            modifier.testTag ?: autoKey(),
            modifier,
            gap,
            verticalAlignment,
            horizontalArrangement,
            content,
        )

    public fun Box(modifier: UiModifier = UiModifier(), content: UiScope.() -> Unit): Unit =
        Box(modifier.testTag ?: autoKey(), modifier, content)

    public fun Box(
        modifier: UiModifier = UiModifier(),
        contentAlignment: com.mcal.ui.layout.UiAlignment,
        content: UiScope.() -> Unit,
    ): Unit =
        group(
            modifier.testTag ?: autoKey(),
            modifier,
            UiNode.Axis.Overlay,
            0f,
            verticalAlignment = contentAlignment.vertical,
            horizontalAlignment = contentAlignment.horizontal,
            content = content,
        )

    public fun Card(
        modifier: UiModifier = UiModifier().padding(24f),
        gap: Float = 12f,
        content: UiScope.() -> Unit,
    ): Unit = Card(modifier.testTag ?: autoKey(), modifier, gap, content)

    public fun Text(
        text: String,
        modifier: UiModifier = if (centeredText) UiModifier().centered() else UiModifier(),
        style: UiTextStyle = textStyle,
        color: Int? = textColor,
        maxLines: Int = Int.MAX_VALUE,
    ): Unit = Text(modifier.testTag ?: autoKey(), text, modifier, style, color, maxLines)

    public fun Spacer(modifier: UiModifier = UiModifier()) {
        children.add(UiNode.Space(modifier.testTag ?: autoKey(), modifier))
    }

    public fun Text(
        text:com.mcal.ui.text.AnnotatedString,
        modifier:UiModifier=UiModifier(),
        style:UiTextStyle=textStyle,
        color:Int?=textColor,
        maxLines:Int=Int.MAX_VALUE,
        onSpanClick:((String?)->Unit)?=null,
    ) {
        require(maxLines>0)
        children.add(UiNode.Text(modifier.testTag ?: autoKey(),modifier,text.text,style,color,maxLines,text,onSpanClick))
    }

    /**
     * Non-interactive loading placeholder. All visible placeholders share one render-clock wave;
     * no coroutine, state writes or recomposition is needed for animation. Respects reduced motion.
     * Use the final content's dimensions to keep loading transitions stable.
     */
    public fun Skeleton(
        modifier: UiModifier = UiModifier().fillWidth().height(16f),
        radius: Float = 8f,
        color: Int? = null,
        highlightColor: Int? = null,
    ) {
        require(radius.isFinite() && radius >= 0f)
        children.add(UiNode.Skeleton(modifier.testTag ?: autoKey(), modifier, radius, color, highlightColor))
    }

    public fun Canvas(
        modifier: UiModifier,
        onDraw: com.mcal.ui.graphics.drawscope.DrawScope.() -> Unit,
    ) {
        children.add(UiNode.Drawing(modifier.testTag ?: autoKey(), modifier, onDraw))
    }

    public fun HorizontalDivider(
        modifier: UiModifier = UiModifier().fillWidth(),
        thickness: Float = 1f,
        color: Int? = null,
    ) {
        require(thickness.isFinite() && thickness > 0f)
        children.add(UiNode.Divider(autoKey(), modifier, false, thickness, color))
    }

    public fun VerticalDivider(
        modifier: UiModifier = UiModifier(),
        thickness: Float = 1f,
        color: Int? = null,
    ) {
        require(thickness.isFinite() && thickness > 0f)
        children.add(UiNode.Divider(autoKey(), modifier, true, thickness, color))
    }

    public fun Surface(
        modifier: UiModifier = UiModifier(),
        color: Int = theme.colors.surfaceContainer,
        radius: Float = theme.shapes.large,
        content: UiScope.() -> Unit,
    ) {
        require(radius.isFinite() && radius >= 0f)
        val key = modifier.testTag ?: autoKey()
        val scope =
            UiScope(scene, theme, childPath(key), textStyle, textColor, centeredText, tabWidth)
                .compose(content)
        children.add(
            UiNode.Group(
                key,
                modifier,
                UiNode.Axis.Overlay,
                0f,
                scope.children.toList(),
                surfaceColor = color,
                radius = radius,
            ),
        )
    }

    /** A description shown by the host on hover, including for disabled children. */
    public fun Tooltip(
        text: String,
        modifier: UiModifier = UiModifier().fillMaxWidth(),
        content: UiScope.() -> Unit,
    ) {
        val key = modifier.testTag ?: autoKey()
        val scope =
            UiScope(scene, theme, childPath(key), textStyle, textColor, centeredText, tabWidth)
                .compose(content)
        children.add(
            UiNode.Group(
                key,
                modifier,
                UiNode.Axis.Overlay,
                0f,
                scope.children.toList(),
                tooltip = text,
            ),
        )
    }

    public fun Icon(
        image: UiIcon,
        contentDescription: String? = null,
        modifier: UiModifier = UiModifier().width(24f).height(24f),
        tint: Int? = textColor,
    ) {
        children.add(
            UiNode.Icon(
                modifier.testTag ?: autoKey(),
                if (centeredText) modifier.centered() else modifier,
                image,
                contentDescription,
                tint,
            ),
        )
    }

    public fun Checkbox(
        checked: Boolean,
        onCheckedChange: (Boolean) -> Unit,
        modifier: UiModifier = UiModifier().width(48f).height(48f),
        enabled: Boolean = true,
        label: String = "",
    ) {
        children.add(
            UiNode.Choice(modifier.testTag ?: autoKey(), modifier, label, checked, false, enabled) {
                onCheckedChange(!checked)
            },
        )
    }

    public fun RadioButton(
        selected: Boolean,
        onClick: () -> Unit,
        modifier: UiModifier = UiModifier().width(48f).height(48f),
        enabled: Boolean = true,
        label: String = "",
    ) {
        children.add(
            UiNode.Choice(
                modifier.testTag ?: autoKey(),
                modifier,
                label,
                selected,
                true,
                enabled,
                onClick,
            ),
        )
    }

    public fun Button(
        onClick: () -> Unit,
        modifier: UiModifier = UiModifier().fillWidth(),
        enabled: Boolean = true,
        key: String? = null,
        content: UiScope.() -> Unit,
    ): Unit =
        button(
            modifier.testTag ?: key ?: autoKey(),
            modifier,
            enabled,
            UiButtonStyle.Filled,
            onClick,
            content,
        )

    public fun FilledTonalButton(
        onClick: () -> Unit,
        modifier: UiModifier = UiModifier().fillWidth(),
        enabled: Boolean = true,
        contentPadding: com.mcal.ui.layout.PaddingValues,
        content: UiScope.() -> Unit,
    ): Unit =
        button(
            modifier.testTag ?: autoKey(),
            modifier,
            enabled,
            UiButtonStyle.Tonal,
            onClick,
            content,
            contentInsets = contentPadding,
        )

    public fun FilledTonalButton(
        onClick: () -> Unit,
        modifier: UiModifier = UiModifier().fillWidth(),
        enabled: Boolean = true,
        key: String? = null,
        content: UiScope.() -> Unit,
    ): Unit =
        button(
            modifier.testTag ?: key ?: autoKey(),
            modifier,
            enabled,
            UiButtonStyle.Tonal,
            onClick,
            content,
        )

    public fun TextButton(
        onClick: () -> Unit,
        modifier: UiModifier = UiModifier().fillWidth(),
        enabled: Boolean = true,
        contentPadding: com.mcal.ui.layout.PaddingValues,
        content: UiScope.() -> Unit,
    ): Unit =
        button(
            modifier.testTag ?: autoKey(),
            modifier,
            enabled,
            UiButtonStyle.Text,
            onClick,
            content,
            contentInsets = contentPadding,
        )

    public fun TextButton(
        onClick: () -> Unit,
        modifier: UiModifier = UiModifier().fillWidth(),
        enabled: Boolean = true,
        key: String? = null,
        content: UiScope.() -> Unit,
    ): Unit =
        button(
            modifier.testTag ?: key ?: autoKey(),
            modifier,
            enabled,
            UiButtonStyle.Text,
            onClick,
            content,
        )

    public fun OutlinedButton(
        onClick: () -> Unit,
        modifier: UiModifier = UiModifier().fillWidth(),
        enabled: Boolean = true,
        contentPadding: com.mcal.ui.layout.PaddingValues,
        content: UiScope.() -> Unit,
    ): Unit =
        button(
            modifier.testTag ?: autoKey(),
            modifier,
            enabled,
            UiButtonStyle.Outlined,
            onClick,
            content,
            contentInsets = contentPadding,
        )

    public fun OutlinedButton(
        onClick: () -> Unit,
        modifier: UiModifier = UiModifier().fillWidth(),
        enabled: Boolean = true,
        key: String? = null,
        content: UiScope.() -> Unit,
    ): Unit =
        button(
            modifier.testTag ?: key ?: autoKey(),
            modifier,
            enabled,
            UiButtonStyle.Outlined,
            onClick,
            content,
        )

    public fun ElevatedButton(
        onClick: () -> Unit,
        modifier: UiModifier = UiModifier().fillWidth(),
        enabled: Boolean = true,
        key: String? = null,
        content: UiScope.() -> Unit,
    ): Unit =
        button(
            modifier.testTag ?: key ?: autoKey(),
            modifier,
            enabled,
            UiButtonStyle.Elevated,
            onClick,
            content,
        )

    public fun TabRow(
        modifier: UiModifier = UiModifier().fillWidth(),
        content: UiScope.() -> Unit,
    ) {
        val key = modifier.testTag ?: autoKey()
        val scope =
            UiScope(scene, theme, childPath(key), textStyle, textColor, centeredText)
                .compose(content)
        children.add(
            UiNode.TabStrip(
                key,
                modifier,
                scope.children.toList(),
                gap = if (theme.tabStyle == com.mcal.ui.theme.UiTabStyle.Attached) 0f else 4f,
            ),
        )
    }

    public fun ScrollableTabRow(
        modifier: UiModifier = UiModifier().fillWidth(),
        tabWidth: Float = 144f,
        content: UiScope.() -> Unit,
    ) {
        require(tabWidth.isFinite() && tabWidth > 0f)
        val key = modifier.testTag ?: autoKey()
        val scope =
            UiScope(scene, theme, childPath(key), textStyle, textColor, centeredText, tabWidth)
                .compose(content)
        children.add(
            UiNode.TabStrip(
                key,
                modifier,
                scope.children.toList(),
                scrollable = true,
                gap = if (theme.tabStyle == com.mcal.ui.theme.UiTabStyle.Attached) 0f else 4f,
            ),
        )
    }

    public fun Tab(
        selected: Boolean,
        onClick: () -> Unit,
        modifier: UiModifier = tabWidth?.let { UiModifier().width(it) } ?: UiModifier().weight(),
        enabled: Boolean = true,
        key: String? = null,
        content: UiScope.() -> Unit,
    ) {
        val sized =
            if (modifier.width == null && modifier.weight == 0f)
                tabWidth?.let { modifier.width(it) } ?: modifier.weight()
            else modifier
        button(
            modifier.testTag ?: key ?: autoKey(),
            sized,
            enabled,
            if (selected) UiButtonStyle.Tonal else UiButtonStyle.Text,
            onClick,
            content,
            selected = selected,
            contentPadding =
                if (theme.tabStyle == com.mcal.ui.theme.UiTabStyle.Attached) 4f else 12f,
        )
    }

    public fun IconButton(
        onClick: () -> Unit,
        modifier: UiModifier = UiModifier().width(48f).height(48f),
        enabled: Boolean = true,
        contentDescription: String = "",
        content: UiScope.() -> Unit,
    ) {
        val key = modifier.testTag ?: autoKey()
        button(
            key,
            modifier,
            enabled,
            UiButtonStyle.Text,
            onClick,
            content,
            contentDescription.takeIf { it.isNotBlank() },
            contentPadding = iconContentPadding(modifier),
            iconPadding = true,
        )
    }

    public fun NavigationBarItem(
        selected:Boolean,
        onClick:()->Unit,
        icon:UiScope.()->Unit,
        label:UiScope.()->Unit,
        modifier:UiModifier=UiModifier().weight().height(56f),
        enabled:Boolean=true,
    ) {
        button(modifier.testTag ?: autoKey(),modifier,enabled,if(selected)UiButtonStyle.Tonal else UiButtonStyle.Text,onClick,{
            Column(UiModifier().fillMaxWidth(),gap=3f,horizontalAlignment=UiHorizontalAlignment.CenterHorizontally){icon();label()}
        },selected=selected,tabIndicator=false,contentPadding=4f,radius=24f)
    }

    public fun NavigationDrawerItem(
        label: UiScope.() -> Unit,
        selected: Boolean,
        onClick: () -> Unit,
        modifier: UiModifier = UiModifier().fillWidth(),
        enabled: Boolean = true,
        key: String? = null,
    ) {
        button(
            modifier.testTag ?: key ?: autoKey(),
            modifier,
            enabled,
            if (selected) UiButtonStyle.Tonal else UiButtonStyle.Text,
            onClick,
            label,
            selected = selected,
            tabIndicator = false,
        )
    }

    public fun FilledTonalIconButton(
        onClick: () -> Unit,
        contentDescription: String = "",
        modifier: UiModifier = UiModifier().size(48f),
        enabled: Boolean = true,
        key: String? = null,
        content: UiScope.() -> Unit,
    ) {
        button(
            modifier.testTag ?: key ?: autoKey(),
            modifier,
            enabled,
            UiButtonStyle.Tonal,
            onClick,
            content,
            description = contentDescription.takeIf { it.isNotBlank() },
            contentPadding = iconContentPadding(modifier),
            iconPadding = true,
            radius = (modifier.height ?: 48f) / 2f,
        )
    }

    private fun iconContentPadding(modifier: UiModifier): Float {
        val size = minOf(modifier.width ?: 48f, modifier.height ?: 48f)
        return (size - minOf(24f, size * .75f)) / 2
    }

    private fun button(
        key: String,
        modifier: UiModifier,
        enabled: Boolean,
        kind: UiButtonStyle,
        onClick: () -> Unit,
        content: UiScope.() -> Unit,
        description: String? = null,
        selected: Boolean? = null,
        keepPointerFocus: Boolean = false,
        contentPadding: Float = 12f,
        radius: Float? = null,
        iconPadding: Boolean = false,
        tabIndicator: Boolean = true,
        contentInsets: com.mcal.ui.layout.PaddingValues? = null,
    ) {
        val color =
            if (!enabled) theme.colors.onSurfaceVariant
            else if (selected != null) {
                if (selected) {
                    if (theme.tabStyle == com.mcal.ui.theme.UiTabStyle.Attached)
                        theme.colors.onSurface
                    else theme.colors.primary
                } else theme.colors.onSurfaceVariant
            } else
                when (kind) {
                    UiButtonStyle.Filled -> theme.colors.onPrimary
                    UiButtonStyle.Tonal -> theme.colors.onPrimaryContainer
                    else -> theme.colors.primary
                }
        val scope =
            UiScope(scene, theme, childPath(key), theme.typography.label, color, true)
                .compose(content)
        fun label(node: UiNode): String =
            when (node) {
                is UiNode.Text -> node.text
                is UiNode.Icon -> node.description.orEmpty()
                is UiNode.Group ->
                    node.children.map(::label).filter { it.isNotBlank() }.joinToString(" ")
                else -> ""
            }
        fun inline(node: UiNode): Boolean =
            when (node) {
                is UiNode.Text,
                is UiNode.Icon,
                is UiNode.Space -> true
                is UiNode.Group ->
                    node.axis == UiNode.Axis.Horizontal && node.children.all(::inline)
                else -> false
            }
        val compact = scope.children.all(::inline)
        val height = modifier.height ?: if (compact && !modifier.fillHeight) 48f else null
        fun fit(node: UiNode): UiNode =
            when (node) {
                is UiNode.Text ->
                    UiNode.Text(
                        node.key,
                        node.modifier,
                        node.text,
                        node.style,
                        node.color,
                        minOf(
                            node.maxLines,
                            if (selected != null) 1
                            else
                                (((height ?: 48f) - 8f) / node.style.lineHeight)
                                    .toInt()
                                    .coerceAtLeast(1),
                        ),
                        node.annotated,
                        node.spanClick,
                    )
                is UiNode.Group ->
                    UiNode.Group(
                        node.key,
                        node.modifier,
                        node.axis,
                        node.gap,
                        node.children.map(::fit),
                        node.card,
                        node.scrollable,
                        node.surfaceColor,
                        node.radius,
                        node.verticalAlignment,
                        node.tooltip,
                        node.horizontalArrangement,
                    )
                else -> node
            }
        children.add(
            UiNode.Button(
                key,
                if (compact) modifier.copy(height = height) else modifier,
                description
                    ?: scope.children.map(::label).filter { it.isNotBlank() }.joinToString(" "),
                enabled,
                kind,
                onClick,
                UiNode.Group(
                    "${childPath(key)}slot",
                    UiModifier(),
                    UiNode.Axis.Horizontal,
                    8f,
                    if (compact) scope.children.map(::fit) else scope.children.toList(),
                    verticalAlignment = UiVerticalAlignment.CenterVertically,
                    horizontalArrangement = UiHorizontalArrangement.Center,
                ),
                selected,
                keepPointerFocus,
                contentPadding,
                radius,
                iconPadding,
                tabIndicator,
                contentInsets,
            ),
        )
    }

    public fun Switch(
        label: String,
        checked: Boolean,
        modifier: UiModifier = UiModifier().fillWidth(),
        enabled: Boolean = true,
        onCheckedChange: (Boolean) -> Unit,
    ): Unit =
        Switch(modifier.testTag ?: autoKey(), label, checked, modifier, enabled, onCheckedChange)

    public fun Slider(
        label: String,
        value: Float,
        range: ClosedFloatingPointRange<Float>,
        modifier: UiModifier = UiModifier().fillWidth(),
        steps: Int = 0,
        enabled: Boolean = true,
        key: String? = null,
        onStep: ((Boolean) -> Unit)? = null,
        onValueChange: (Float) -> Unit,
    ): Unit =
        Slider(
            key ?: autoKey(),
            label,
            value,
            range,
            modifier,
            steps,
            enabled,
            onStep,
            onValueChange,
        )

    public fun TextField(
        label: String,
        value: String,
        modifier: UiModifier = UiModifier().fillWidth(),
        enabled: Boolean = true,
        isError: Boolean = false,
        hint: String = label,
        visualTransformation: com.mcal.ui.text.VisualTransformation =
            com.mcal.ui.text.VisualTransformation.None,
        onSubmit: () -> Unit = {},
        singleLine: Boolean = true,
        minLines: Int = 1,
        maxLines: Int = Int.MAX_VALUE,
        onValueChange: (String) -> Unit,
    ): Unit =
        TextField(
            modifier.testTag ?: autoKey(),
            label,
            value,
            modifier,
            enabled,
            isError,
            hint,
            visualTransformation,
            onSubmit,
            singleLine,
            minLines,
            maxLines,
            onValueChange,
        )

    public fun ListItem(
        headline: String,
        supportingText: String,
        onClick: () -> Unit,
        modifier: UiModifier = UiModifier().fillWidth(),
        leadingImage: UiImage? = null,
        selected: Boolean = false,
        key: String? = null,
    ) {
        val identity = modifier.testTag ?: key ?: autoKey()
        val rowHeight = ((modifier.height ?: 98f) - 2f).coerceAtLeast(0f)
        button(
            identity,
            modifier,
            true,
            if (selected) UiButtonStyle.Tonal else UiButtonStyle.Outlined,
            onClick,
            {
                Row(
                    UiModifier().height(rowHeight),
                    gap = 0f,
                    verticalAlignment = UiVerticalAlignment.CenterVertically,
                ) {
                    if (leadingImage != null)
                        Image(
                            leadingImage,
                            modifier = UiModifier().width(rowHeight * 4f / 3f).height(rowHeight),
                            contentScale = com.mcal.ui.widget.UiContentScale.Crop,
                            cornerRadius = (theme.shapes.medium - 1f).coerceAtLeast(0f),
                        )
                    Column(UiModifier().weight().padding(12f), gap = 4f) {
                        Text(
                            headline,
                            modifier = UiModifier().fillWidth(),
                            style = theme.typography.body.copy(emphasized = true),
                            color = theme.colors.onSurface,
                            maxLines = 2,
                        )
                        Text(
                            supportingText,
                            modifier = UiModifier().fillWidth(),
                            style = theme.typography.caption,
                            color = theme.colors.onSurfaceVariant,
                            maxLines = 2,
                        )
                    }
                }
            },
            contentPadding = 1f,
            radius = theme.shapes.medium,
        )
    }

    public fun SearchField(
        value: String,
        onValueChange: (String) -> Unit,
        modifier: UiModifier = UiModifier().fillWidth(),
        hint: String = com.mcal.localization.StringResources.text("text.search",theme.locale),
        key: String? = null,
        clearLabel: String = com.mcal.localization.StringResources.text("action.clear_search",theme.locale),
        enabled: Boolean = true,
        onSearch: () -> Unit = {},
    ) {
        val identity = modifier.testTag ?: key ?: autoKey()
        val fieldHeight = ((modifier.height ?: 56f) - 8f).coerceAtLeast(0f)
        val clearSize = minOf(48f, fieldHeight)
        Surface(
            modifier.copy(height = modifier.height ?: 56f, padding = 4f, testTag = null),
            radius = theme.shapes.medium,
        ) {
            Row(
                UiModifier().fillWidth().fillMaxHeight(),
                gap = 4f,
                verticalAlignment = UiVerticalAlignment.CenterVertically,
            ) {
                Icon(
                    com.mcal.ui.widget.UiIcons.Search,
                    modifier = UiModifier().width(24f).height(24f),
                    tint = theme.colors.onSurfaceVariant,
                )
                children.add(
                    UiNode.TextField(
                        identity,
                        UiModifier().weight().height(fieldHeight),
                        hint,
                        value,
                        enabled,
                        onValueChange,
                        onSearch,
                        hint = hint,
                        outlined = false,
                        floatingLabel = false,
                    ),
                )
                if (value.isNotEmpty())
                    button(
                        autoKey(),
                        UiModifier().size(clearSize),
                        enabled,
                        UiButtonStyle.Text,
                        {
                            onValueChange("")
                            scene.focus(identity, reveal = false)
                        },
                        { Icon(com.mcal.ui.widget.UiIcons.Close) },
                        description = clearLabel,
                        keepPointerFocus = true,
                    )
                else Spacer(UiModifier().size(clearSize))
            }
        }
    }

    public fun LinearProgressIndicator(
        progress: Float,
        modifier: UiModifier = UiModifier().fillWidth(),
    ): Unit = LinearProgress(modifier.testTag ?: autoKey(), progress, modifier)

    public fun LinearProgressIndicator(
        progress: Float,
        modifier: UiModifier = UiModifier().fillWidth(),
        color: Int,
        trackColor: Int = theme.colors.primaryContainer,
    ) {
        require(progress.isFinite())
        children.add(
            UiNode.Progress(
                modifier.testTag ?: autoKey(),
                modifier,
                progress.coerceIn(0f, 1f),
                color,
                trackColor,
            ),
        )
    }

    public fun CircularProgressIndicator(
        progress: Float? = null,
        modifier: UiModifier = UiModifier().width(40f).height(40f),
    ) {
        require(progress == null || progress.isFinite() && progress in 0f..1f)
        children.add(UiNode.CircularProgress(autoKey(), modifier, progress))
    }

    public fun Image(
        image: UiImage,
        contentDescription: String? = null,
        modifier: UiModifier =
            UiModifier().width(image.width.toFloat()).height(image.height.toFloat()),
        tint: Int = -1,
        contentScale: com.mcal.ui.widget.UiContentScale = com.mcal.ui.widget.UiContentScale.Fit,
        cornerRadius: Float = 0f,
    ): Unit =
        Image(
            image,
            contentDescription,
            modifier,
            tint,
            contentScale,
            cornerRadius,
            com.mcal.ui.layout.Alignment.Center,
        )

    public fun Image(
        image: UiImage,
        contentDescription: String? = null,
        modifier: UiModifier =
            UiModifier().width(image.width.toFloat()).height(image.height.toFloat()),
        tint: Int = -1,
        contentScale: com.mcal.ui.widget.UiContentScale = com.mcal.ui.widget.UiContentScale.Fit,
        cornerRadius: Float = 0f,
        alignment: com.mcal.ui.layout.UiAlignment,
    ) {
        require(cornerRadius.isFinite() && cornerRadius >= 0f)
        children.add(
            UiNode.Image(
                modifier.testTag ?: autoKey(),
                if (centeredText) modifier.centered() else modifier,
                image,
                contentDescription,
                tint,
                contentScale,
                cornerRadius,
                alignment,
            ),
        )
    }

    /** Stable identity for a group emitted by an ordinary Kotlin loop. No layout node is added. */
    public fun <T> key(vararg keys: Any?, block: UiScope.() -> T): T {
        val identity = keys.toList()
        require(groupKeys.add(identity)) { "Duplicate group key: $identity" }
        val registry =
            keyRegistry
                ?: scene
                    .remember("$path:key-identities") { KeyGroups() }
                    .value
                    .also { keyRegistry = it }
        val token = stableKeyToken(identity) ?: registry.identities.getOrPut(identity) { registry.serial++ }.toString()
        val scope =
            UiScope(scene, theme, "$path@key:$token/", textStyle, textColor, centeredText, tabWidth)
        val result = scope.block()
        scope.finish()
        children.addAll(scope.children)
        return result
    }

    /** A stable, independently observed vertical content group with no spacing. */
    public fun RecomposeScope(key: String, content: UiScope.() -> Unit) {
        group(key, UiModifier(), UiNode.Axis.Vertical, 0f, content = content)
    }

    // Primitive keys survive process recreation and ordering changes; arbitrary object keys
    // retain normal in-memory identity for the lifetime of this composition.
    private fun stableKeyToken(keys: List<Any?>): String? {
        val parts = keys.map { key ->
            when (key) {
                null -> "n"
                is String -> "s$key"
                is Char -> "c$key"
                is Boolean -> "b$key"
                is Byte -> "y$key"
                is Short -> "h$key"
                is Int -> "i$key"
                is Long -> "l$key"
                is Float -> "f$key"
                is Double -> "d$key"
                else -> return null
            }
        }
        return "p" + parts.joinToString("z") { value ->
            value.map { it.code.toString(16).padStart(4, '0') }.joinToString("")
        }
    }

    private class KeyGroups {
        val identities = HashMap<List<Any?>, Int>()
        var serial = 0
    }

    private var keyRegistry: KeyGroups? = null
    private val groupKeys = HashSet<List<Any?>>()

    internal fun compose(content: UiScope.() -> Unit): UiScope {
        content()
        finish()
        if (theme != scene.theme) children.forEach { if (it.localTheme == null) it.localTheme = theme }
        return this
    }

    private fun finish() {
        keyRegistry?.identities?.keys?.retainAll(groupKeys)
    }

    public fun Column(
        key: String,
        modifier: UiModifier = UiModifier(),
        gap: Float = 12f,
        content: UiScope.() -> Unit,
    ): Unit = group(key, modifier, UiNode.Axis.Vertical, gap, content = content)

    public fun Row(
        key: String,
        modifier: UiModifier = UiModifier(),
        gap: Float = 12f,
        verticalAlignment: UiVerticalAlignment = UiVerticalAlignment.Top,
        horizontalArrangement: UiHorizontalArrangement = UiHorizontalArrangement.Start,
        content: UiScope.() -> Unit,
    ): Unit =
        group(
            key,
            modifier,
            UiNode.Axis.Horizontal,
            gap,
            verticalAlignment = verticalAlignment,
            horizontalArrangement = horizontalArrangement,
            content = content,
        )

    public fun Box(
        key: String,
        modifier: UiModifier = UiModifier(),
        content: UiScope.() -> Unit,
    ): Unit = group(key, modifier, UiNode.Axis.Overlay, 0f, content = content)

    public fun Card(
        key: String,
        modifier: UiModifier = UiModifier().padding(24f),
        gap: Float = 12f,
        content: UiScope.() -> Unit,
    ): Unit = group(key, modifier, UiNode.Axis.Vertical, gap, card = true, content = content)

    public fun ScrollColumn(
        modifier: UiModifier = UiModifier(),
        gap: Float = 12f,
        content: UiScope.() -> Unit,
    ): Unit = group(modifier.testTag ?: autoKey(), modifier, UiNode.Axis.Vertical, gap, scroll = true, content = content)

    public fun ScrollColumn(
        key: String,
        modifier: UiModifier = UiModifier(),
        gap: Float = 12f,
        content: UiScope.() -> Unit,
    ): Unit = group(key, modifier, UiNode.Axis.Vertical, gap, scroll = true, content = content)

    private fun group(
        key: String,
        modifier: UiModifier,
        axis: UiNode.Axis,
        gap: Float,
        card: Boolean = false,
        scroll: Boolean = false,
        verticalAlignment: UiVerticalAlignment = UiVerticalAlignment.Top,
        horizontalArrangement: UiHorizontalArrangement = UiHorizontalArrangement.Start,
        horizontalAlignment: com.mcal.ui.layout.UiHorizontalAlignment =
            com.mcal.ui.layout.UiHorizontalAlignment.Start,
        content: UiScope.() -> Unit,
    ) {
        require(gap.isFinite() && gap >= 0f)
        val nodes = scene.recomposeNodes(childPath(key)) {
            UiScope(
                    scene,
                    theme,
                    childPath(key),
                    textStyle,
                    textColor,
                    // Box starts at TopStart even when nested in a centered button content slot.
                    if (axis == UiNode.Axis.Overlay) false else centeredText,
                    tabWidth,
                )
                .compose(content).children.toList()
        }
        children.add(
            UiNode.Group(
                key,
                modifier,
                axis,
                gap,
                nodes,
                card,
                scroll,
                verticalAlignment = verticalAlignment,
                horizontalArrangement = horizontalArrangement,
                horizontalAlignment = horizontalAlignment,
            ),
        )
    }

    public fun Text(
        key: String,
        text: String,
        modifier: UiModifier = UiModifier(),
        style: UiTextStyle = theme.typography.body,
        color: Int? = null,
        maxLines: Int = Int.MAX_VALUE,
    ) {
        require(maxLines > 0)
        children.add(UiNode.Text(key, modifier, text, style, color, maxLines))
    }

    public fun Button(
        key: String,
        text: String,
        modifier: UiModifier = UiModifier().fillWidth(),
        enabled: Boolean = true,
        kind: UiButtonStyle = UiButtonStyle.Filled,
        onClick: () -> Unit,
    ) {
        children.add(UiNode.Button(key, modifier, text, enabled, kind, onClick))
    }

    public fun Switch(
        key: String,
        label: String,
        checked: Boolean,
        modifier: UiModifier = UiModifier().fillWidth(),
        enabled: Boolean = true,
        onChange: (Boolean) -> Unit,
    ) {
        children.add(UiNode.Toggle(key, modifier, label, checked, enabled, onChange))
    }

    public fun Slider(
        key: String,
        label: String,
        value: Float,
        range: ClosedFloatingPointRange<Float>,
        modifier: UiModifier = UiModifier().fillWidth(),
        steps: Int = 0,
        enabled: Boolean = true,
        onStep: ((Boolean) -> Unit)? = null,
        onChange: (Float) -> Unit,
    ): Unit =
        slider(
            key,
            label,
            value,
            range,
            modifier,
            steps,
            enabled,
            onStep,
            onChange,
            showLabel = true,
        )

    private fun slider(
        key: String,
        label: String,
        value: Float,
        range: ClosedFloatingPointRange<Float>,
        modifier: UiModifier,
        steps: Int,
        enabled: Boolean,
        onStep: ((Boolean) -> Unit)?,
        onChange: (Float) -> Unit,
        showLabel: Boolean,
        style: UiSliderStyle? = null,
    ) {
        require(
            range.start.isFinite() &&
                range.endInclusive.isFinite() &&
                range.start < range.endInclusive &&
                steps >= 0 &&
                value.isFinite(),
        )
        children.add(
            UiNode.Slider(
                key,
                modifier,
                label,
                value.coerceIn(range),
                range,
                steps,
                enabled,
                onChange,
                onStep,
                showLabel,
                style = style,
            ),
        )
    }

    public fun TextField(
        key: String,
        label: String,
        value: String,
        modifier: UiModifier = UiModifier().fillWidth(),
        enabled: Boolean = true,
        isError: Boolean = false,
        hint: String = label,
        visualTransformation: com.mcal.ui.text.VisualTransformation =
            com.mcal.ui.text.VisualTransformation.None,
        onSubmit: () -> Unit = {},
        singleLine: Boolean = true,
        minLines: Int = 1,
        maxLines: Int = Int.MAX_VALUE,
        onChange: (String) -> Unit,
    ) {
        require(minLines > 0 && maxLines >= minLines)
        children.add(
            UiNode.TextField(
                key,
                modifier,
                label,
                value,
                enabled,
                onChange,
                onSubmit,
                isError,
                hint,
                visualTransformation = visualTransformation,
                singleLine = singleLine,
                minLines = minLines,
                maxLines = maxLines,
            ),
        )
    }

    public fun LinearProgress(
        key: String,
        value: Float,
        modifier: UiModifier = UiModifier().fillWidth(),
    ) {
        require(value.isFinite())
        children.add(UiNode.Progress(key, modifier, value.coerceIn(0f, 1f)))
    }
}
