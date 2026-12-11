package com.mcal.ui

/** Immutable, renderer-independent layout description in logical density-independent units. */
public open class Modifier internal constructor(
    internal val width: Float? = null,
    internal val height: Float? = null,
    internal val maxWidth: Float = Float.MAX_VALUE,
    internal val padding: Float = 0f,
    internal val fillWidth: Boolean = false,
    internal val weight: Float = 0f,
    internal val centered: Boolean = false,
    internal val fillHeight: Boolean = false,
    internal val offsetX: Float = 0f,
    internal val offsetY: Float = 0f,
    internal val canFocus: Boolean = true,
    internal val onDrag2D: ((Float, Float) -> Unit)? = null,
    internal val testTag: String? = null,
    internal val contentDescription: String? = null,
    internal val onKeyEvent: ((com.mcal.ui.input.KeyEvent) -> Boolean)? = null,
    internal val hasLiquidGlass: Boolean = false,
) {
    public companion object : Modifier()

    // Set only by copy before publication; raw state stays inside the UI implementation.
    internal var onPointerSample:((Float,Float,Int)->Unit)?=null
        private set
    internal var onPressChange:((Boolean)->Unit)?=null
        private set
    internal var clickPadding: Float = 0f
        private set
    internal var onTap:(()->Unit)?=null
        private set
    internal var onLongClick:(()->Unit)?=null
        private set
    internal var onHorizontalSwipe:((Float)->Unit)?=null
        private set
    internal var onSwipeProgress:((Float)->Unit)?=null
        private set

    internal var interceptsInput:Boolean=false
        private set

    internal var clipsToBounds: Boolean = false
        private set

    internal var widthRequired: Boolean = false
        private set

    internal var heightRequired: Boolean = false
        private set
    internal var wrapsWidth: Boolean = false
        private set

    internal fun copy(
        onPointerSample:((Float,Float,Int)->Unit)?=this.onPointerSample,
        onPressChange:((Boolean)->Unit)?=this.onPressChange,
        onTap:(()->Unit)?=this.onTap,
        clickPadding:Float=this.clickPadding,
        onLongClick:(()->Unit)?=this.onLongClick,
        onHorizontalSwipe:((Float)->Unit)?=this.onHorizontalSwipe,
        onSwipeProgress:((Float)->Unit)?=this.onSwipeProgress,
        width: Float? = this.width,
        height: Float? = this.height,
        maxWidth: Float = this.maxWidth,
        padding: Float = this.padding,
        fillWidth: Boolean = this.fillWidth,
        weight: Float = this.weight,
        centered: Boolean = this.centered,
        fillHeight: Boolean = this.fillHeight,
        offsetX: Float = this.offsetX,
        offsetY: Float = this.offsetY,
        canFocus: Boolean = this.canFocus,
        onDrag2D: ((Float, Float) -> Unit)? = this.onDrag2D,
        testTag: String? = this.testTag,
        contentDescription: String? = this.contentDescription,
        onKeyEvent: ((com.mcal.ui.input.KeyEvent) -> Boolean)? = this.onKeyEvent,
        hasLiquidGlass: Boolean = this.hasLiquidGlass,
        interceptsInput:Boolean=this.interceptsInput,
        clipsToBounds: Boolean = this.clipsToBounds,
        widthRequired: Boolean = this.widthRequired,
        heightRequired: Boolean = this.heightRequired,
        wrapsWidth: Boolean = this.wrapsWidth,
    ): Modifier =
        Modifier(
                width = width,
                height = height,
                maxWidth = maxWidth,
                padding = padding,
                fillWidth = fillWidth,
                weight = weight,
                centered = centered,
                fillHeight = fillHeight,
                offsetX = offsetX,
                offsetY = offsetY,
                canFocus = canFocus,
                onDrag2D = onDrag2D,
                testTag = testTag,
                contentDescription = contentDescription,
                onKeyEvent = onKeyEvent,
                hasLiquidGlass = hasLiquidGlass,
            )
            .also {
                it.onPointerSample=onPointerSample
                it.onPressChange=onPressChange
                it.onTap=onTap
                it.clickPadding=clickPadding
                it.onLongClick=onLongClick
                it.onHorizontalSwipe=onHorizontalSwipe
                it.onSwipeProgress=onSwipeProgress
                it.interceptsInput=interceptsInput
                it.clipsToBounds = clipsToBounds
                it.widthRequired = widthRequired
                it.heightRequired = heightRequired
                it.wrapsWidth = wrapsWidth
            }

    override fun equals(other: Any?): Boolean =
        other is Modifier && onPointerSample==other.onPointerSample && onPressChange==other.onPressChange && onTap==other.onTap && clickPadding == other.clickPadding && onLongClick==other.onLongClick && onHorizontalSwipe==other.onHorizontalSwipe && onSwipeProgress==other.onSwipeProgress &&
            width == other.width &&
            height == other.height &&
            maxWidth == other.maxWidth &&
            padding == other.padding &&
            fillWidth == other.fillWidth &&
            weight == other.weight &&
            centered == other.centered &&
            fillHeight == other.fillHeight &&
            offsetX == other.offsetX &&
            offsetY == other.offsetY &&
            canFocus == other.canFocus &&
            onDrag2D == other.onDrag2D &&
            testTag == other.testTag &&
            contentDescription == other.contentDescription &&
            onKeyEvent == other.onKeyEvent &&
            hasLiquidGlass == other.hasLiquidGlass &&
            interceptsInput == other.interceptsInput && clipsToBounds == other.clipsToBounds &&
            widthRequired == other.widthRequired &&
            heightRequired == other.heightRequired && wrapsWidth == other.wrapsWidth

    override fun hashCode(): Int {
        var result = listOf(onPointerSample,onPressChange,onTap,onLongClick,onHorizontalSwipe,onSwipeProgress).hashCode()
        result = 31 * result + (width?.hashCode() ?: 0)
        result = 31 * result + (height?.hashCode() ?: 0)
        result = 31 * result + maxWidth.hashCode()
        result = 31 * result + padding.hashCode()
        result = 31 * result + clickPadding.hashCode()
        result = 31 * result + fillWidth.hashCode()
        result = 31 * result + weight.hashCode()
        result = 31 * result + centered.hashCode()
        result = 31 * result + fillHeight.hashCode()
        result = 31 * result + offsetX.hashCode()
        result = 31 * result + offsetY.hashCode()
        result = 31 * result + canFocus.hashCode()
        result = 31 * result + (onDrag2D?.hashCode() ?: 0)
        result = 31 * result + (testTag?.hashCode() ?: 0)
        result = 31 * result + (contentDescription?.hashCode() ?: 0)
        result = 31 * result + (onKeyEvent?.hashCode() ?: 0)
        result = 31 * result + hasLiquidGlass.hashCode()
        result = 31 * result + interceptsInput.hashCode()
        result = 31 * result + clipsToBounds.hashCode()
        result = 31 * result + widthRequired.hashCode()
        result = 31 * result + heightRequired.hashCode()
        result = 31 * result + wrapsWidth.hashCode()
        return result
    }

    init {
        require(offsetX.isFinite() && offsetY.isFinite())
        require(width == null || width.isFinite() && width >= 0f)
        require(height == null || height.isFinite() && height >= 0f)
        require(
            maxWidth.isFinite() &&
                maxWidth >= 0f &&
                padding.isFinite() &&
                padding >= 0f &&
                weight.isFinite() &&
                weight >= 0f,
        )
    }

    /** A pointer tap and hold share ownership with nested buttons and vertical scrolling. */
    /** Route descendant touches and keyboard focus to this container while retaining its visual layout. */
    public fun interceptInput(enabled:Boolean=true):Modifier=copy(interceptsInput=enabled)

    /** Normalized local coordinates and phase: down=0, move=1, up=2, cancel=3. Owns the gesture. */
    public fun pointerSurface(onSample:(Float,Float,Int)->Unit):Modifier=copy(onPointerSample=onSample)

    public fun clickable(onClick:()->Unit):Modifier=copy(onTap=onClick,clickPadding=padding)

    public fun onPressChanged(block:(Boolean)->Unit):Modifier=copy(onPressChange=block)

    public fun combinedClickable(onClick:()->Unit,onLongClick:()->Unit=onClick):Modifier=copy(onTap=onClick,onLongClick=onLongClick,clickPadding=padding)

    /** Receives logical horizontal distance on release; zero means below the commit threshold. */
    public fun swipeActions(onSwipe:(Float)->Unit,onProgress:(Float)->Unit={}):Modifier=copy(onHorizontalSwipe=onSwipe,onSwipeProgress=onProgress)

    /** This surface owns a two-dimensional drag after touch slop, including inside lists. */
    public fun draggable2D(onDelta: (Float, Float) -> Unit): Modifier = copy(onDrag2D = onDelta)

    public fun offset(x: Float, y: Float): Modifier = copy(offsetX = x, offsetY = y)

    public fun offset(x: com.mcal.ui.unit.Dp, y: com.mcal.ui.unit.Dp): Modifier =
        offset(x.value, y.value)

    public fun width(value: Float): Modifier = copy(width = value, widthRequired = false)

    public fun height(value: Float): Modifier = copy(height = value, heightRequired = false)

    /** Keep the requested size even when it exceeds the space offered by the parent. */
    public fun requiredWidth(value: Float): Modifier = copy(width = value, widthRequired = true)

    public fun requiredHeight(value: Float): Modifier = copy(height = value, heightRequired = true)

    public fun requiredSize(width: Float, height: Float): Modifier =
        copy(width = width, height = height, widthRequired = true, heightRequired = true)

    public fun requiredSize(value: Float): Modifier = requiredSize(value, value)

    public fun maxWidth(value: Float): Modifier = copy(maxWidth = value)

    public fun clipToBounds():Modifier=copy(clipsToBounds=true)

    public fun liquidGlass(enabled: Boolean = true): Modifier = copy(hasLiquidGlass = enabled)

    public fun padding(value: Float): Modifier = copy(padding = value)

    public fun fillWidth(): Modifier = copy(fillWidth = true, wrapsWidth = false)

    /** Measure a group from its contents so adjacent weighted content keeps the remaining width. */
    public fun wrapContentWidth(): Modifier = copy(fillWidth = false, wrapsWidth = true)

    public fun weight(value: Float = 1f): Modifier = copy(weight = value)

    public fun centered(): Modifier = copy(centered = true)

    public fun fillMaxWidth(): Modifier = copy(fillWidth = true, wrapsWidth = false)

    public fun fillMaxHeight(): Modifier = copy(fillHeight = true)

    public fun fillMaxSize(): Modifier = copy(fillWidth = true, fillHeight = true, wrapsWidth = false)

    public fun size(value: Float): Modifier =
        copy(width = value, height = value, widthRequired = false, heightRequired = false)

    public fun width(value: com.mcal.ui.unit.Dp): Modifier = width(value.value)

    public fun height(value: com.mcal.ui.unit.Dp): Modifier = height(value.value)

    public fun size(value: com.mcal.ui.unit.Dp): Modifier = size(value.value)

    public fun size(width: com.mcal.ui.unit.Dp, height: com.mcal.ui.unit.Dp): Modifier =
        width(width).height(height)

    public fun requiredWidth(value: com.mcal.ui.unit.Dp): Modifier = requiredWidth(value.value)

    public fun requiredHeight(value: com.mcal.ui.unit.Dp): Modifier = requiredHeight(value.value)

    public fun requiredSize(value: com.mcal.ui.unit.Dp): Modifier = requiredSize(value.value)

    public fun requiredSize(width: com.mcal.ui.unit.Dp, height: com.mcal.ui.unit.Dp): Modifier =
        requiredSize(width.value, height.value)

    public fun padding(value: com.mcal.ui.unit.Dp): Modifier = padding(value.value)

    public fun maxWidth(value: com.mcal.ui.unit.Dp): Modifier = maxWidth(value.value)
}
