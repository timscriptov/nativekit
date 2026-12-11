package com.mcal.ui.layout

import com.mcal.ui.Modifier
import com.mcal.ui.geometry.UiRect
import com.mcal.ui.render.UiTextMeasurer
import com.mcal.ui.theme.UiTheme
import com.mcal.ui.widget.UiNode

internal class UiLayout(
    private val text: UiTextMeasurer,
    private val theme: UiTheme,
    private val scroll: MutableMap<String, Float>,
    private val rtl: Boolean,
) {
    private class Measure(
        val node: UiNode,
        val width: Float,
        val height: Float,
        val children: List<Measure> = emptyList(),
        val lines: List<String> = emptyList(),
        val contentHeight: Float = height,
        val contentWidth: Float = width,
        val childOffsets: List<Float>? = null,
        val truncated: Boolean = false,
        val richText:UiRichText?=null,
    )

    private var viewportHeight = 0f

    fun layout(root: UiNode, viewport: UiRect, minimumContentHeight: Float = 0f): UiPlacement {
        viewportHeight = maxOf(viewport.height, minimumContentHeight)
        if (minimumContentHeight > viewport.height) {
            val measured =
                measure(
                    root,
                    viewport.width,
                    forcedHeight = minimumContentHeight,
                    availableHeight = minimumContentHeight,
                )
            val wrapper =
                UiNode.Group(
                    "@ui:viewport-scroll",
                    Modifier,
                    UiNode.Axis.Vertical,
                    0f,
                    listOf(root),
                    scrollable = true,
                )
            return place(
                Measure(
                    wrapper,
                    viewport.width,
                    viewport.height,
                    listOf(measured),
                    contentHeight = measured.height,
                ),
                viewport.x,
                viewport.y,
                viewport,
            )
        }
        return place(measure(root, viewport.width), viewport.x, viewport.y, viewport)
    }

    private fun measure(
        node: UiNode,
        availableWidth: Float,
        forcedHeight: Float? = null,
        availableHeight: Float = viewportHeight,
        fillAssignedWidth: Boolean = false,
    ): Measure {
        val theme = node.localTheme ?: this.theme
        val m = node.modifier
        fun rich(width:Float)=if(node is UiNode.Text)node.annotated?.let{UiRichText.layout(it,node.style,width,text,node.maxLines)}else null
        val heightOverride = if (m.heightRequired) m.height else forcedHeight
        val naturalWidth =
            when {
                m.widthRequired && m.width != null -> m.width
                fillAssignedWidth -> availableWidth
                m.width != null -> m.width
                node is UiNode.Group && m.wrapsWidth -> intrinsicWidth(node)
                node is UiNode.Space && !m.fillWidth && m.weight == 0f -> 0f
                node is UiNode.Divider && node.vertical -> node.thickness
                node is UiNode.Text && !m.fillWidth ->
                    rich(Float.MAX_VALUE)?.width?.plus(m.padding*2) ?: node.text
                        .split('\n')
                        .maxOfOrNull { text.width(it, node.style) }
                        ?.plus(m.padding * 2) ?: 0f
                else -> availableWidth
            }
        val width =
            minOf(
                    naturalWidth,
                    if (m.widthRequired) Float.MAX_VALUE else availableWidth,
                    m.maxWidth,
                )
                .coerceAtLeast(0f)
        val innerWidth = (width - m.padding * 2).coerceAtLeast(0f)
        if (node is UiNode.LazyList)
            return measureLazy(
                node,
                width,
                heightOverride ?: m.height ?: availableHeight,
                heightOverride == null && m.height == null && !m.fillHeight,
            )
        if (node is UiNode.Group) {
            val widths = FloatArray(node.children.size) { innerWidth }
            if (node.axis == UiNode.Axis.Horizontal && node.children.isNotEmpty()) {
                var remaining = (innerWidth - node.gap * (node.children.size - 1)).coerceAtLeast(0f)
                var fixed = 0f
                node.children.forEachIndexed { index, child ->
                    if (
                        child.modifier.width != null ||
                            child.modifier.weight == 0f && !child.modifier.fillWidth
                    ) {
                        widths[index] =
                            measure(child, innerWidth, availableHeight = availableHeight).width
                        fixed += widths[index]
                    }
                }
                remaining = (remaining - fixed).coerceAtLeast(0f)
                val totalWeight =
                    node.children
                        .filter {
                            it.modifier.width == null &&
                                (it.modifier.weight > 0f || it.modifier.fillWidth)
                        }
                        .sumOf { (it.modifier.weight.takeIf { v -> v > 0f } ?: 1f).toDouble() }
                        .toFloat()
                node.children.forEachIndexed { i, child ->
                    widths[i] =
                        if (
                            child.modifier.width != null ||
                                child.modifier.weight == 0f && !child.modifier.fillWidth
                        )
                            widths[i]
                        else if (totalWeight > 0f)
                            remaining * (child.modifier.weight.takeIf { it > 0f } ?: 1f) /
                                totalWeight
                        else 0f
                }
            }
            val desiredHeight =
                heightOverride ?: m.height ?: availableHeight.takeIf { m.fillHeight }
            var children =
                if (
                    node.axis == UiNode.Axis.Vertical &&
                        desiredHeight != null &&
                        !node.scrollable &&
                        node.children.any { it.modifier.height == null && it.modifier.weight > 0f }
                ) {
                    val measured = arrayOfNulls<Measure>(node.children.size)
                    var fixedHeight = 0f
                    var totalWeight = 0f
                    node.children.forEachIndexed { i, child ->
                        if (child.modifier.height == null && child.modifier.weight > 0f)
                            totalWeight += child.modifier.weight
                        else {
                            val value =
                                measure(
                                    child,
                                    widths[i],
                                    availableHeight =
                                        (desiredHeight - m.padding * 2).coerceAtLeast(0f),
                                )
                            measured[i] = value
                            fixedHeight += value.height
                        }
                    }
                    val remaining =
                        (desiredHeight -
                                m.padding * 2 -
                                node.gap * (node.children.size - 1).coerceAtLeast(0) -
                                fixedHeight)
                            .coerceAtLeast(0f)
                    node.children.forEachIndexed { i, child ->
                        if (measured[i] == null)
                            measured[i] =
                                measure(
                                    child,
                                    widths[i],
                                    remaining * child.modifier.weight / totalWeight,
                                )
                    }
                    measured.map { checkNotNull(it) }
                } else
                    node.children.mapIndexed { i, child ->
                        measure(
                            child,
                            widths[i],
                            availableHeight =
                                ((desiredHeight ?: availableHeight) - m.padding * 2).coerceAtLeast(
                                    0f,
                                ),
                            fillAssignedWidth =
                                node.axis == UiNode.Axis.Horizontal &&
                                    child.modifier.width == null &&
                                    (child.modifier.weight > 0f || child.modifier.fillWidth),
                        )
                    }
            if (node.axis == UiNode.Axis.Horizontal) {
                val crossHeight =
                    ((desiredHeight?.minus(m.padding * 2))
                            ?: children.maxOfOrNull { it.height }
                            ?: 0f)
                        .coerceAtLeast(0f)
                children = children.map { child ->
                    if (
                        child.node is UiNode.Divider &&
                            child.node.vertical &&
                            child.node.modifier.height == null
                    )
                        measure(child.node, child.width, crossHeight, crossHeight)
                    else child
                }
            }
            val contentHeight =
                when (node.axis) {
                    UiNode.Axis.Vertical ->
                        children.sumOf { it.height.toDouble() }.toFloat() +
                            node.gap * (children.size - 1).coerceAtLeast(0)
                    else -> children.maxOfOrNull { it.height } ?: 0f
                } + m.padding * 2
            if (node is UiNode.Dialog && desiredHeight == null) {
                val boundedHeight =
                    contentHeight.coerceIn(minOf(220f, node.maximumHeight), node.maximumHeight)
                if (boundedHeight != contentHeight)
                    return measure(node, availableWidth, boundedHeight, availableHeight)
            }
            return Measure(
                node,
                width,
                desiredHeight ?: if(node.scrollable) minOf(contentHeight,availableHeight) else contentHeight,
                children,
                contentHeight = contentHeight,
                contentWidth =
                    if (node.axis == UiNode.Axis.Horizontal)
                        children.sumOf { it.width.toDouble() }.toFloat() +
                            node.gap * (children.size - 1).coerceAtLeast(0) +
                            m.padding * 2
                    else width,
            )
        }
        if (node is UiNode.Button && node.content != null) {
            val desiredHeight =
                heightOverride ?: m.height ?: availableHeight.takeIf { m.fillHeight }
            // Resolve IconButton padding against measured constraints, including fillMaxSize.
            val size = minOf(innerWidth, desiredHeight ?: 48f)
            val padding =
                if (node.iconPadding) (size - minOf(24f, size * .75f)) / 2 else node.contentPadding
            val values = node.contentInsets
            val horizontalPadding = values?.let { it.start.value + it.end.value } ?: padding * 2
            val verticalPadding = values?.let { it.top.value + it.bottom.value } ?: padding * 2
            val slot =
                measure(
                    node.content,
                    (innerWidth - horizontalPadding).coerceAtLeast(0f),
                    availableHeight =
                        ((desiredHeight ?: availableHeight) - verticalPadding).coerceAtLeast(0f),
                )
            val height = desiredHeight ?: maxOf(48f, slot.height + verticalPadding + m.padding * 2)
            return Measure(node, width, height, listOf(slot))
        }
        val richText=rich(innerWidth)
        val wrapped =
            when (node) {
                is UiNode.Text -> richText?.lines?.map{line->line.runs.joinToString(""){it.text}} ?: wrap(node.text, node.style, innerWidth)
                is UiNode.Button ->
                    wrap(node.label, theme.typography.label, (innerWidth - 24f).coerceAtLeast(0f))
                else -> emptyList()
            }
        val maxLines =
            when (node) {
                is UiNode.Text -> node.maxLines
                is UiNode.Button ->
                    (((heightOverride ?: m.height ?: 48f) - 8f) / theme.typography.label.lineHeight)
                        .toInt()
                        .coerceAtLeast(1)
                else -> Int.MAX_VALUE
            }
        val truncated = richText?.truncated==true || wrapped.size > maxLines
        val lines =
            if (!truncated) wrapped
            else
                wrapped.take(maxLines).toMutableList().also {
                    val style = if (node is UiNode.Text) node.style else theme.typography.label
                    val space =
                        if (node is UiNode.Button) (innerWidth - 24f).coerceAtLeast(0f)
                        else innerWidth
                    var last = it.last().trimEnd()
                    while (last.isNotEmpty() && text.width(last + "…", style) > space) {
                        val count =
                            if (
                                last.length > 1 &&
                                    last.last().isLowSurrogate() &&
                                    last[last.lastIndex - 1].isHighSurrogate()
                            )
                                2
                            else 1
                        last = last.dropLast(count)
                    }
                    it[it.lastIndex] = if (text.width("…", style) <= space) last + "…" else ""
                }
        val height =
            heightOverride
                ?: m.height
                ?: availableHeight.takeIf { m.fillHeight }
                ?: when (node) {
                    is UiNode.Text -> lines.size * node.style.lineHeight + m.padding * 2
                    is UiNode.Button -> 48f
                    is UiNode.Slider -> if (node.showLabel) 64f else 48f
                    is UiNode.TextField ->
                        if (node.singleLine) 56f
                        else
                            maxOf(
                                56f,
                                34f +
                                    UiEditableLines.wrap(
                                            node.visualTransformation.filter(node.value),
                                            (innerWidth - 24f).coerceAtLeast(1f),
                                            theme.typography.body,
                                            text,
                                        )
                                        .size
                                        .coerceIn(node.minLines, node.maxLines) *
                                        theme.typography.body.lineHeight,
                            )
                    is UiNode.Progress -> 8f
                    is UiNode.Skeleton -> 16f
                    is UiNode.Space,
                    is UiNode.Drawing -> 0f
                    is UiNode.Divider -> if (node.vertical) 0f else node.thickness
                    is UiNode.Icon -> 24f
                    is UiNode.Image -> node.image.height.toFloat()
                    is UiNode.CircularProgress -> 40f
                    else -> 48f
                }
        return Measure(node, width, height, lines = lines, truncated = truncated,richText=richText)
    }

    private fun place(item: Measure, originX: Float, originY: Float, clip: UiRect): UiPlacement {
        val node = item.node
        val x = originX + node.modifier.offsetX
        val y = originY + node.modifier.offsetY
        val bounds = UiRect(x, y, item.width, item.height)
        if (node is UiNode.Button && node.content != null) {
            val values = node.contentInsets
            val paddingX =
                values?.let { (it.start.value - it.end.value) * if (rtl) -.5f else .5f } ?: 0f
            val paddingY = values?.let { (it.top.value - it.bottom.value) / 2 } ?: 0f
            val children =
                item.children.map { child ->
                    place(
                        child,
                        x + (item.width - child.width) / 2 + paddingX,
                        y + (item.height - child.height) / 2 + paddingY,
                        clip.intersect(bounds),
                    )
                }
            return UiPlacement(node, bounds, clip, emptyList(), children)
        }
        if (node !is UiNode.Group)
            return UiPlacement(
                node,
                bounds,
                clip,
                item.lines,
                emptyList(),
                truncated = item.truncated,
                richText = item.richText,
            )
        val inner = bounds.inset(node.modifier.padding)
        val childClip =
            when {
                node.scrollable -> clip.intersect(inner)
                node.modifier.clipsToBounds -> clip.intersect(bounds)
                else -> clip
            }
        val horizontalScroll = node.scrollable && node.axis == UiNode.Axis.Horizontal
        val extent =
            if (node.scrollable) {
                if (horizontalScroll) (item.contentWidth - item.width).coerceAtLeast(0f)
                else (item.contentHeight - item.height).coerceAtLeast(0f)
            } else 0f
        val offset = (scroll[node.key] ?: 0f).coerceIn(0f, extent)
        if (node.scrollable) scroll[node.key] = offset
        val spare =
            if (node.axis == UiNode.Axis.Horizontal)
                (inner.width -
                        item.children.sumOf { it.width.toDouble() }.toFloat() -
                        node.gap * (item.children.size - 1).coerceAtLeast(0))
                    .coerceAtLeast(0f)
            else 0f
        val count = item.children.size
        val leading =
            when (node.horizontalArrangement) {
                UiHorizontalArrangement.Center -> spare / 2
                UiHorizontalArrangement.End -> spare
                UiHorizontalArrangement.SpaceAround -> if (count > 0) spare / (count * 2) else 0f
                UiHorizontalArrangement.SpaceEvenly -> spare / (count + 1)
                else -> 0f
            }
        val extraGap =
            when (node.horizontalArrangement) {
                UiHorizontalArrangement.SpaceBetween -> if (count > 1) spare / (count - 1) else 0f
                UiHorizontalArrangement.SpaceAround -> if (count > 0) spare / count else 0f
                UiHorizontalArrangement.SpaceEvenly -> spare / (count + 1)
                else -> 0f
            }
        var cx =
            if (rtl && node.axis == UiNode.Axis.Horizontal)
                inner.right - leading + if (horizontalScroll) offset else 0f
            else inner.x + leading - if (horizontalScroll) offset else 0f
        var cy = inner.y - if (horizontalScroll) 0f else offset
        val children =
            item.children.mapIndexed { index, child ->
                val childX =
                    when {
                        node.axis == UiNode.Axis.Horizontal && item.childOffsets != null ->
                            if (rtl) inner.right - item.childOffsets[index] - child.width
                            else inner.x + item.childOffsets[index]
                        node.axis == UiNode.Axis.Horizontal && rtl -> cx - child.width
                        node.axis == UiNode.Axis.Horizontal -> cx
                        child.node.modifier.centered -> inner.x + (inner.width - child.width) / 2
                        node.axis != UiNode.Axis.Horizontal &&
                            node.horizontalAlignment == UiHorizontalAlignment.CenterHorizontally ->
                            inner.x + (inner.width - child.width) / 2
                        node.axis != UiNode.Axis.Horizontal &&
                            node.horizontalAlignment == UiHorizontalAlignment.End ->
                            if (rtl) inner.x else inner.right - child.width
                        rtl -> inner.right - child.width
                        else -> inner.x
                    }
                val childY =
                    if (item.childOffsets != null && node.axis == UiNode.Axis.Vertical)
                        inner.y + item.childOffsets[index]
                    else if (node.axis == UiNode.Axis.Horizontal)
                        inner.y +
                            when (node.verticalAlignment) {
                                UiVerticalAlignment.Top -> 0f
                                UiVerticalAlignment.CenterVertically ->
                                    (inner.height - child.height) / 2
                                UiVerticalAlignment.Bottom -> inner.height - child.height
                            }
                    else if (node.axis == UiNode.Axis.Overlay && child.node.modifier.centered)
                        inner.y + (inner.height - child.height) / 2
                    else if (node.axis == UiNode.Axis.Overlay)
                        inner.y +
                            when (node.verticalAlignment) {
                                UiVerticalAlignment.Top -> 0f
                                UiVerticalAlignment.CenterVertically ->
                                    (inner.height - child.height) / 2
                                UiVerticalAlignment.Bottom -> inner.height - child.height
                            }
                    else cy
                val result = place(child, childX, childY, childClip)
                if (node.axis == UiNode.Axis.Horizontal)
                    cx += (child.width + node.gap + extraGap) * if (rtl) -1 else 1
                if (node.axis == UiNode.Axis.Vertical) cy += child.height + node.gap
                result
            }
        return UiPlacement(node, bounds, clip, emptyList(), children, extent)
    }

    private fun measureLazy(
        node: UiNode.LazyList,
        width: Float,
        height: Float,
        wrapCrossAxis: Boolean,
    ): Measure {
        val horizontal = node.axis == UiNode.Axis.Horizontal
        val runtime = node.runtime
        val state = runtime.state
        val count = runtime.provider.count
        val innerWidth = (width - node.modifier.padding * 2).coerceAtLeast(0f)
        val innerHeight = (height - node.modifier.padding * 2).coerceAtLeast(0f)
        val visibleSize = if (horizontal) innerWidth else innerHeight
        val pageSize = runtime.pager?.let {
            when (val size = runtime.pageSize) {
                com.mcal.ui.pager.PageSize.Fill -> visibleSize
                is com.mcal.ui.pager.PageSize.Fixed -> minOf(size.size, visibleSize)
            }.also { extent -> if (visibleSize > 0f) it.measure(extent + node.gap) }
        }
        val sizes = runtime.sizes(if (horizontal) innerHeight else innerWidth, node.gap, horizontal)
        state.totalItemsCount = count
        if (visibleSize == 0f && count > 0) return Measure(node, width, height)
        if (count == 0) {
            state.firstVisibleItemIndex = 0
            state.firstVisibleItemScrollOffset = 0f
            state.canScrollForward = false
            state.canScrollBackward = false
            scroll[node.key] = 0f
            state.firstVisibleItemKey = null
            state.positionChanged?.invoke(0, 0f)
            runtime.trim(emptySet())
            return Measure(node, width, if (horizontal && wrapCrossAxis) 0f else height)
        }
        var requested = (scroll[node.key] ?: 0f).toDouble()
        val pendingAnchor=state.pending
        pendingAnchor?.let { (index, offset) ->
            requested = sizes.offset(index.coerceAtMost(count - 1)) + offset
            state.pending = null
        }
        fun totalSize(): Double = if (pageSize != null) maxOf(sizes.total(), sizes.offset(count - 1) + visibleSize) else sizes.total()
        val extent = (totalSize() - visibleSize).coerceAtLeast(0.0)
        var offset = requested.coerceIn(0.0, extent)
        val measured = HashMap<Int, Measure>()
        fun item(index: Int): Measure =
            measured.getOrPut(index) {
                val content = runtime.item(index)
                val itemWidth = if (horizontal) pageSize ?: intrinsicWidth(content) else innerWidth
                val result = measure(content, itemWidth,
                    forcedHeight = if (pageSize != null && horizontal) innerHeight else pageSize,
                    availableHeight = innerHeight, fillAssignedWidth = pageSize != null)
                val bounded =
                    if (horizontal) {
                        if (result.width > 0f) result
                        else Measure(result.node, 1f, result.height, result.children)
                    } else if (result.height > 0f) result
                    else Measure(result.node, result.width, 1f, result.children)
                sizes.set(index, if (horizontal) bounded.width else bounded.height)
                bounded
            }
        fun measureEnd() {
            var covered = 0f
            var index = count - 1
            while (index >= 0 && covered < visibleSize) {
                val value = item(index)
                covered +=
                    (if (horizontal) value.width else value.height) +
                        if (index == count - 1) 0f else node.gap
                index--
            }
            if (index >= 0) item(index)
            offset = (totalSize() - visibleSize).coerceAtLeast(0.0)
        }
        if (pendingAnchor==null && requested > 0 && requested >= extent) measureEnd()
        else {
            // A saved offset may be larger than the estimated 64px row height.
            // Measure its real row before resolving/clamping the pixel position.
            val anchor = pendingAnchor?.first?.coerceAtMost(count-1) ?: sizes.indexAt(offset)
            val within = if(pendingAnchor!=null){
                val value=item(anchor)
                pendingAnchor.second.toDouble().coerceAtMost(((if(horizontal)value.width else value.height)+node.gap).coerceAtLeast(1f).toDouble()-1)
            }else offset - sizes.offset(anchor)
            var index = (anchor - 1).coerceAtLeast(0)
            var beyond = false
            while (index < count) {
                item(index)
                val relative = sizes.offset(index) - sizes.offset(anchor) - within
                if (relative >= visibleSize) {
                    if (beyond) break
                    beyond = true
                }
                index++
            }
            offset = sizes.offset(anchor) + within
            if (offset > (totalSize() - visibleSize).coerceAtLeast(0.0)) measureEnd()
        }
        runtime.pinnedIndex?.takeIf { it in 0 until count }?.let { item(it) }
        val indices = measured.keys.sorted()
        runtime.trim(indices.toSet())
        val contentSize = (totalSize() + node.modifier.padding * 2).toFloat()
        val measuredHeight =
            if (horizontal && wrapCrossAxis)
                minOf(
                    height,
                    (measured.values.maxOfOrNull { it.height } ?: 0f) + node.modifier.padding * 2,
                )
            else height
        scroll[node.key] = offset.toFloat()
        val first = sizes.indexAt(offset)
        state.firstVisibleItemIndex = first
        state.firstVisibleItemScrollOffset = (offset - sizes.offset(first)).toFloat()
        state.firstVisibleItemKey=runtime.provider.key(first)
        state.anchorOffset=state.firstVisibleItemScrollOffset
        state.positionChanged?.invoke(state.firstVisibleItemIndex,state.firstVisibleItemScrollOffset)
        state.canScrollBackward = offset > 0
        state.canScrollForward = offset < (totalSize() - visibleSize).coerceAtLeast(0.0)
        return Measure(
            node,
            width,
            measuredHeight,
            indices.map { measured.getValue(it) },
            contentHeight = if (horizontal) measuredHeight else contentSize,
            contentWidth = if (horizontal) contentSize else width,
            childOffsets = indices.map { (sizes.offset(it) - offset).toFloat() },
        )
    }

    /** Unbounded main-axis measurement for a horizontal lazy item; cross-axis remains bounded. */
    private fun intrinsicWidth(node: UiNode): Float {
        val theme = node.localTheme ?: this.theme
        node.modifier.width?.let {
            return minOf(it, node.modifier.maxWidth)
        }
        val content =
            when (node) {
                is UiNode.Text ->
                    node.annotated?.let{UiRichText.layout(it,node.style,Float.MAX_VALUE,text,node.maxLines).width}
                        ?: (node.text.split('\n').maxOfOrNull { text.width(it, node.style) } ?: 0f)
                is UiNode.Button ->
                    maxOf(
                        48f,
                        node.content
                            ?.let(::intrinsicWidth)
                            ?.plus(
                                node.contentInsets?.let { it.start.value + it.end.value }
                                    ?: node.contentPadding * 2,
                            ) ?: (text.width(node.label, theme.typography.label) + 24f),
                    )
                is UiNode.Group ->
                    if (node.axis == UiNode.Axis.Horizontal)
                        node.children.sumOf { intrinsicWidth(it).toDouble() }.toFloat() +
                            node.gap * (node.children.size - 1).coerceAtLeast(0)
                    else node.children.maxOfOrNull(::intrinsicWidth) ?: 0f
                is UiNode.Image -> node.image.width.toFloat()
                is UiNode.Space,
                is UiNode.Drawing -> 0f
                else -> 240f
            }
        return minOf(content + node.modifier.padding * 2, node.modifier.maxWidth)
    }

    private fun wrap(
        value: String,
        style: com.mcal.ui.theme.UiTextStyle,
        width: Float,
    ): List<String> = UiTextWrapping.wrap(value, style, width, text)
}
