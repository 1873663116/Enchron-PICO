package com.xiongzhipeng.enchron.designsystem

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.overscroll
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import com.pico.spatial.ui.design.LocalContentColor
import com.pico.spatial.ui.design.PicoTheme
import com.pico.spatial.ui.design.SegmentControlDefaults
import com.pico.spatial.ui.design.Text
import com.pico.spatial.ui.design.menu.rememberMenuPositionProvider
import com.pico.spatial.ui.design.windows.SpatialPopup
import com.pico.spatial.ui.design.windows.popup.HorizontalPlacement
import com.pico.spatial.ui.design.windows.popup.VerticalPlacement
import com.pico.spatial.ui.foundation.customscoll.rememberSpatialScrollBehavior
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

@Composable
fun Modifier.enchronVerticalScroll(state: ScrollState): Modifier {
    val spatialScroll = rememberSpatialScrollBehavior()
    return this
        .overscroll(spatialScroll)
        .verticalScroll(state = state, flingBehavior = spatialScroll)
}

@Composable
fun EnchronCircleIconButton(
    icon: EnchronIcon,
    contentDescription: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    size: Dp = DesignTokens.Interactive.regular,
    iconSize: Dp = DesignTokens.ButtonIcon.standardArtwork,
    transparent: Boolean = false,
    enabled: Boolean = true,
    iconRotationDegrees: Float = 0f,
    tag: String? = null
) {
    val effectiveAlpha = if (enabled) 1f else DesignTokens.Surface.disabledIconOpacity
    val bgColor = if (transparent) {
        Color.Transparent
    } else {
        SegmentControlDefaults.backgroundColor.copy(
            alpha = SegmentControlDefaults.backgroundColor.alpha * effectiveAlpha
        )
    }
    val tintColor = EnchronVibrant.primaryText.copy(
        alpha = EnchronVibrant.primaryText.alpha * effectiveAlpha
    )
    val borderColor = if (transparent) {
        Color.Transparent
    } else {
        DesignTokens.Surface.detailLightDivider.copy(
            alpha = DesignTokens.Surface.detailLightDivider.alpha * effectiveAlpha
        )
    }
    Box(
        modifier = modifier
            .size(size)
            .clip(CircleShape)
            .background(bgColor)
            .border(DesignTokens.Stroke.subtle, borderColor, CircleShape)
            .let { base ->
                if (enabled) {
                    base.enchronGazeHighlight().clickable(role = Role.Button, onClick = onClick)
                } else {
                    base
                }
            }
            .semantics {
                role = Role.Button
                if (tag != null) testTag = tag
            },
        contentAlignment = Alignment.Center
    ) {
        EnchronIconView(
            icon = icon,
            contentDescription = contentDescription,
            tint = tintColor,
            modifier = Modifier
                .size(iconSize)
                .let { base -> if (iconRotationDegrees != 0f) base.rotate(iconRotationDegrees) else base }
        )
    }
}

@Composable
fun EnchronTwinNavCapsule(
    canGoBack: Boolean,
    canGoForward: Boolean,
    onBack: () -> Unit,
    onForward: () -> Unit,
    modifier: Modifier = Modifier
) {
    Row(
        modifier = modifier
            .height(DesignTokens.Interactive.regular)
            .clip(CircleShape)
            .background(SegmentControlDefaults.backgroundColor)
            .border(DesignTokens.Stroke.subtle, DesignTokens.Surface.detailLightDivider, CircleShape),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier
                .size(DesignTokens.Interactive.regular)
                .alpha(if (canGoBack) 1f else DesignTokens.Interactive.viewModeInactiveOpacity)
                .clip(CircleShape)
                .let { base -> if (canGoBack) base.enchronGazeHighlight().clickable(role = Role.Button, onClick = onBack) else base }
                .semantics {
                    role = Role.Button
                    testTag = "FilesBackButton"
                },
            contentAlignment = Alignment.Center
        ) {
            EnchronIconView(
                icon = EnchronIcons.Back,
                contentDescription = stringResource(R.string.str_back_76900f),
                tint = EnchronVibrant.primaryText,
                modifier = Modifier.size(DesignTokens.ButtonIcon.standardArtwork)
            )
        }
        Box(
            modifier = Modifier
                .size(DesignTokens.Interactive.regular)
                .alpha(if (canGoForward) 1f else DesignTokens.Interactive.viewModeInactiveOpacity)
                .clip(CircleShape)
                .let { base -> if (canGoForward) base.enchronGazeHighlight().clickable(role = Role.Button, onClick = onForward) else base }
                .semantics {
                    role = Role.Button
                    testTag = "FilesForwardButton"
                },
            contentAlignment = Alignment.Center
        ) {
            EnchronIconView(
                icon = EnchronIcons.ChevronRight,
                contentDescription = stringResource(R.string.str_forward_f1c65e),
                tint = EnchronVibrant.primaryText,
                modifier = Modifier.size(DesignTokens.ButtonIcon.standardArtwork)
            )
        }
    }
}

@Composable
fun EnchronExpandableSearchField(
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
    modifier: Modifier = Modifier,
    tag: String? = null
) {
    var isEditing by remember { mutableStateOf(false) }
    var isFocused by remember { mutableStateOf(false) }
    var hasReceivedFocus by remember { mutableStateOf(false) }
    val hasQuery = value.isNotBlank()
    val isExpanded = isEditing || hasQuery
    val focusRequester = remember { FocusRequester() }
    val focusManager = LocalFocusManager.current

    fun openSearch() {
        hasReceivedFocus = false
        isFocused = false
        isEditing = true
    }

    fun closeSearch() {
        hasReceivedFocus = false
        isFocused = false
        isEditing = false
        focusManager.clearFocus(force = true)
    }

    val width by animateDpAsState(
        targetValue = if (isExpanded) {
            DesignTokens.Interactive.searchExpandedWidth
        } else {
            DesignTokens.Interactive.searchCollapsedSize
        },
        animationSpec = EnchronTransitions.selectionDpSpec,
        label = "ExpandableSearchWidth"
    )

    LaunchedEffect(isEditing) {
        if (isEditing) {
            delay(60L)
            runCatching { focusRequester.requestFocus() }
        }
    }

    val borderColor = if (isEditing && isFocused) {
        DesignTokens.Surface.focusBorder
    } else {
        DesignTokens.Surface.detailLightDivider
    }
    val borderWidth = if (isEditing && isFocused) DesignTokens.Stroke.bold else DesignTokens.Stroke.subtle

    Row(
        modifier = modifier
            .width(width)
            .height(DesignTokens.Interactive.searchCollapsedSize)
            .clip(CircleShape)
            .background(SegmentControlDefaults.backgroundColor)
            .border(borderWidth, borderColor, CircleShape)
            .padding(
                start = if (isExpanded) DesignTokens.Spacing.md else DesignTokens.Window.zero,
                end = DesignTokens.Window.zero
            )
            .let { base -> if (tag != null) base.semantics { testTag = tag } else base },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = if (isExpanded) Arrangement.End else Arrangement.Center
    ) {
        if (isExpanded) {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .padding(end = DesignTokens.Spacing.xxs),
                contentAlignment = Alignment.CenterStart
            ) {
                if (value.isEmpty()) {
                    Text(
                        text = placeholder,
                        style = PicoTheme.typography.bodyMedium,
                        color = EnchronVibrant.tertiaryText,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                BasicTextField(
                    value = value,
                    onValueChange = onValueChange,
                    singleLine = true,
                    textStyle = PicoTheme.typography.bodyMedium.copy(color = EnchronVibrant.primaryText),
                    cursorBrush = SolidColor(EnchronVibrant.primaryText),
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                    keyboardActions = KeyboardActions(onSearch = { closeSearch() }),
                    modifier = Modifier
                        .fillMaxWidth()
                        .focusRequester(focusRequester)
                        .onFocusChanged { focusState ->
                            isFocused = focusState.isFocused
                            if (focusState.isFocused) {
                                hasReceivedFocus = true
                            } else if (isEditing && hasReceivedFocus && value.isEmpty()) {
                                hasReceivedFocus = false
                                isEditing = false
                            }
                        }
                )
            }
            if (value.isNotEmpty()) {
                Box(
                    modifier = Modifier
                        .size(DesignTokens.Interactive.mini)
                        .clip(CircleShape)
                        .enchronGazeHighlight()
                        .clickable(role = Role.Button) {
                            onValueChange("")
                        },
                    contentAlignment = Alignment.Center
                ) {
                    EnchronIconView(
                        icon = EnchronIcons.Close,
                        contentDescription = stringResource(R.string.str_clear_search_3b7ea5),
                        tint = EnchronVibrant.secondaryText,
                        modifier = Modifier.size(DesignTokens.ButtonIcon.compactArtwork)
                    )
                }
            }
        }
        Box(
            modifier = Modifier
                .size(DesignTokens.Interactive.searchCollapsedSize)
                .clip(CircleShape)
                .enchronGazeHighlight()
                .clickable(role = Role.Button) {
                    if (isExpanded && value.isEmpty()) {
                        closeSearch()
                    } else if (!isExpanded) {
                        openSearch()
                    } else {
                        runCatching { focusRequester.requestFocus() }
                    }
                },
            contentAlignment = Alignment.Center
        ) {
            EnchronIconView(
                icon = EnchronIcons.Search,
                contentDescription = stringResource(R.string.str_search_49c266),
                tint = EnchronVibrant.primaryText,
                modifier = Modifier.size(DesignTokens.ButtonIcon.standardArtwork)
            )
        }
    }
}

@Composable
fun EnchronSidebarSplitLayout(
    sidebarVisible: Boolean,
    modifier: Modifier = Modifier,
    sidebar: @Composable () -> Unit,
    content: @Composable () -> Unit
) {
    Row(modifier = modifier.fillMaxSize()) {
        AnimatedVisibility(
            visible = sidebarVisible,
            enter = EnchronTransitions.sidebarEnter,
            exit = EnchronTransitions.sidebarExit
        ) {
            Box(
                modifier = Modifier
                    .width(DesignTokens.SourceSidebar.width)
                    .fillMaxHeight()
            ) {
                sidebar()
            }
        }
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxHeight()
        ) {
            content()
        }
    }
}

object SidebarSwipeMath {
    fun clampOffset(proposedPx: Float, actionWidthPx: Float): Float {
        if (actionWidthPx <= 0f) return 0f
        return proposedPx.coerceIn(-actionWidthPx, 0f)
    }

    fun shouldExpand(finalOffsetPx: Float, actionWidthPx: Float): Boolean {
        if (actionWidthPx <= 0f) return false
        return finalOffsetPx < -actionWidthPx * DesignTokens.SourceSidebar.swipeCommitThreshold
    }

    fun revealWidthPx(offsetPx: Float, actionWidthPx: Float): Float {
        if (actionWidthPx <= 0f) return 0f
        return (-offsetPx).coerceIn(0f, actionWidthPx)
    }
}

@Composable
fun EnchronSwipeToDeleteRow(
    enabled: Boolean,
    isExpanded: Boolean,
    deleteContentDescription: String,
    onSwipeBegan: () -> Unit,
    onExpandedChange: (Boolean) -> Unit,
    onDelete: () -> Unit,
    modifier: Modifier = Modifier,
    deleteTag: String? = null,
    shape: Shape = DesignTokens.ShapeToken.sourceSidebarRow,
    content: @Composable BoxScope.() -> Unit
) {
    val density = LocalDensity.current
    val actionWidthPx = with(density) { DesignTokens.SourceSidebar.swipeActionWidth.toPx() }
    val activationPx = with(density) { DesignTokens.SourceSidebar.swipeActivationDistance.toPx() }
    val scope = rememberCoroutineScope()
    val offsetAnim = remember { Animatable(0f) }
    var dragOffsetPx by remember { mutableStateOf<Float?>(null) }

    val latestEnabled by rememberUpdatedState(enabled)
    val latestExpanded by rememberUpdatedState(isExpanded)
    val latestOnSwipeBegan by rememberUpdatedState(onSwipeBegan)
    val latestOnExpandedChange by rememberUpdatedState(onExpandedChange)

    LaunchedEffect(enabled, isExpanded, actionWidthPx) {
        val target = if (enabled && isExpanded) -actionWidthPx else 0f
        if (!enabled) {
            dragOffsetPx = null
            offsetAnim.snapTo(0f)
        } else if (dragOffsetPx == null) {
            offsetAnim.animateTo(
                targetValue = target,
                animationSpec = EnchronTransitions.selectionFloatSpec
            )
        }
    }

    val currentOffsetPx = if (enabled) {
        SidebarSwipeMath.clampOffset(dragOffsetPx ?: offsetAnim.value, actionWidthPx)
    } else {
        0f
    }
    val revealWidthDp = with(density) {
        SidebarSwipeMath.revealWidthPx(currentOffsetPx, actionWidthPx).toDp()
    }

    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(IntrinsicSize.Min)
            .clip(shape)
            .let { base ->
                if (!enabled) {
                    base
                } else {
                    base.pointerInput(actionWidthPx, activationPx) {
                        awaitEachGesture {
                            val down = awaitFirstDown(
                                requireUnconsumed = false,
                                pass = PointerEventPass.Initial
                            )
                            val pointerId = down.id
                            val downPosition = down.position
                            val baseOffset = if (latestExpanded) -actionWidthPx else 0f
                            var swiping = false
                            var ignored = false
                            var lastClamped = baseOffset

                            try {
                                while (true) {
                                    val event = awaitPointerEvent(PointerEventPass.Initial)
                                    val change = event.changes.firstOrNull { it.id == pointerId } ?: break
                                    if (!change.pressed) {
                                        if (swiping) {
                                            change.consume()
                                        }
                                        break
                                    }
                                    val totalDx = change.position.x - downPosition.x
                                    val totalDy = change.position.y - downPosition.y

                                    if (!swiping && !ignored) {
                                        val absX = abs(totalDx)
                                        val absY = abs(totalDy)
                                        if (absX > activationPx && absX > absY) {
                                            if (!latestExpanded && totalDx > 0f) {
                                                ignored = true
                                            } else {
                                                swiping = true
                                                latestOnSwipeBegan()
                                                lastClamped = SidebarSwipeMath.clampOffset(
                                                    baseOffset + totalDx,
                                                    actionWidthPx
                                                )
                                                dragOffsetPx = lastClamped
                                                change.consume()
                                            }
                                        } else if (absY > activationPx && absY >= absX) {
                                            ignored = true
                                        }
                                    } else if (swiping) {
                                        lastClamped = SidebarSwipeMath.clampOffset(
                                            baseOffset + totalDx,
                                            actionWidthPx
                                        )
                                        dragOffsetPx = lastClamped
                                        change.consume()
                                    }
                                }
                            } finally {
                                if (swiping) {
                                    val shouldExpand = SidebarSwipeMath.shouldExpand(lastClamped, actionWidthPx)
                                    val target = if (shouldExpand) -actionWidthPx else 0f
                                    scope.launch {
                                        offsetAnim.snapTo(lastClamped)
                                        dragOffsetPx = null
                                        offsetAnim.animateTo(
                                            targetValue = target,
                                            animationSpec = EnchronTransitions.selectionFloatSpec
                                        )
                                    }
                                    if (latestEnabled) {
                                        latestOnExpandedChange(shouldExpand)
                                    }
                                } else {
                                    dragOffsetPx = null
                                }
                            }
                        }
                    }
                }
            }
    ) {
        if (enabled && (isExpanded || revealWidthDp > DesignTokens.Window.zero)) {
            Box(
                modifier = Modifier
                    .align(Alignment.CenterEnd)
                    .width(revealWidthDp)
                    .fillMaxHeight()
                    .background(DesignTokens.Surface.destructiveAction)
                    .let { base ->
                        if (isExpanded) {
                            base
                                .enchronGazeHighlight()
                                .clickable(role = Role.Button) {
                                    onExpandedChange(false)
                                    onDelete()
                                }
                        } else {
                            base
                        }
                    }
                    .semantics {
                        role = Role.Button
                        contentDescription = deleteContentDescription
                        if (deleteTag != null) testTag = deleteTag
                    },
                contentAlignment = Alignment.Center
            ) {
                EnchronIconView(
                    icon = EnchronIcons.Delete,
                    contentDescription = null,
                    tint = DesignTokens.Surface.selectionHeaderText,
                    modifier = Modifier.size(DesignTokens.ButtonIcon.standardArtwork)
                )
            }
        }

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .offset { IntOffset(currentOffsetPx.roundToInt(), 0) },
            content = content
        )
    }
}

@Composable
fun <T> EnchronSegmentedCapsule(
    items: List<T>,
    selectedIndex: Int,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
    height: Dp = DesignTokens.Interactive.segmentHeight,
    itemContent: @Composable (index: Int, item: T, selected: Boolean) -> Unit
) {
    if (items.isEmpty()) return
    val hasSelection = selectedIndex in items.indices
    val clampedIndex = selectedIndex.coerceIn(0, items.lastIndex)
    val trackColor = SegmentControlDefaults.backgroundColor
    val selectedPillColor = DesignTokens.Surface.segmentSelectedPillLight
    val selectedContentColor = EnchronVibrant.primaryText
    val unselectedContentColor = EnchronVibrant.primaryText
    val padding = DesignTokens.Interactive.segmentPadding
    val gap = DesignTokens.Interactive.segmentItemGap

    BoxWithConstraints(
        modifier = modifier
            .height(height)
            .clip(CircleShape)
            .background(trackColor)
            .padding(padding)
    ) {
        val count = items.size
        val totalGap = gap * (count - 1).coerceAtLeast(0)
        val itemWidth = ((maxWidth - totalGap) / count).coerceAtLeast(DesignTokens.Interactive.mini)
        val targetOffset = (itemWidth + gap) * clampedIndex
        val animatedOffset by animateDpAsState(
            targetValue = targetOffset,
            animationSpec = EnchronTransitions.selectionDpSpec,
            label = "SegmentedCapsuleOffset"
        )

        if (hasSelection) {
            Box(
                modifier = Modifier
                    .offset(x = animatedOffset)
                    .width(itemWidth)
                    .fillMaxHeight()
                    .clip(CircleShape)
                    .background(selectedPillColor)
            )
        }

        Row(
            modifier = Modifier.fillMaxSize(),
            horizontalArrangement = Arrangement.spacedBy(gap),
            verticalAlignment = Alignment.CenterVertically
        ) {
            items.forEachIndexed { index, item ->
                val isSelected = hasSelection && index == clampedIndex
                val contentAlpha by animateFloatAsState(
                    targetValue = if (isSelected) 1f else DesignTokens.Interactive.inactiveSelectionOpacity,
                    animationSpec = EnchronTransitions.selectionFloatSpec,
                    label = "SegmentedCapsuleAlpha_$index"
                )
                Box(
                    modifier = Modifier
                        .width(itemWidth)
                        .fillMaxHeight()
                        .clip(CircleShape)
                        .enchronGazeHighlight()
                        .clickable(role = Role.Tab) { onSelect(index) }
                        .semantics {
                            role = Role.Tab
                            selected = isSelected
                        },
                    contentAlignment = Alignment.Center
                ) {
                    androidx.compose.runtime.CompositionLocalProvider(
                        LocalContentColor provides if (isSelected) {
                            selectedContentColor
                        } else {
                            unselectedContentColor.copy(alpha = contentAlpha)
                        }
                    ) {
                        itemContent(index, item, isSelected)
                    }
                }
            }
        }
    }
}

@Composable
fun EnchronTextSegmentedCapsule(
    labels: List<String>,
    selectedIndex: Int,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier
) {
    EnchronSegmentedCapsule(
        items = labels,
        selectedIndex = selectedIndex,
        onSelect = onSelect,
        modifier = modifier
    ) { _, label, _ ->
        Text(
            text = label,
            style = PicoTheme.typography.labelLarge,
            color = LocalContentColor.current,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
fun EnchronSecondaryPopup(
    onDismissRequest: () -> Unit,
    horizontalPlacement: HorizontalPlacement = HorizontalPlacement.alignEnd(),
    verticalPlacement: VerticalPlacement = VerticalPlacement.below(offset = DesignTokens.Window.popupOffsetBelow),
    minWidth: Dp = DesignTokens.Window.popupMinWidth,
    minHeight: Dp = DesignTokens.Window.popupMinHeight,
    content: @Composable ColumnScope.() -> Unit
) {
    SpatialPopup(
        onDismissRequest = onDismissRequest,
        cornerRadius = DesignTokens.Menu.cornerRadius,
        defaultMinWidth = minWidth,
        defaultMinHeight = minHeight,
        popupPositionProvider = rememberMenuPositionProvider(
            horizontalPlacement = horizontalPlacement,
            verticalPlacement = verticalPlacement
        )
    ) {
        Column(
            modifier = Modifier
                .widthIn(min = minWidth)
                .padding(DesignTokens.Spacing.sm),
            verticalArrangement = Arrangement.spacedBy(DesignTokens.Spacing.sm)
        ) {
            content()
        }
    }
}

object PlaybackProgressGestureMath {
    fun fractionForX(
        x: Float,
        widthPx: Float,
        thumbDiameterPx: Float
    ): Float {
        val travel = (widthPx - thumbDiameterPx).coerceAtLeast(1f)
        return ((x - thumbDiameterPx * 0.5f) / travel).coerceIn(0f, 1f)
    }

    fun isDoubleTap(
        nowMs: Long,
        lastTapTimeMs: Long,
        downX: Float,
        lastTapX: Float,
        doubleTapTimeoutMs: Long,
        maxDistancePx: Float
    ): Boolean {
        if (lastTapTimeMs <= 0L || lastTapX.isNaN()) {
            return false
        }
        val elapsed = nowMs - lastTapTimeMs
        if (elapsed < 0L || elapsed > doubleTapTimeoutMs) {
            return false
        }
        return abs(downX - lastTapX) <= maxDistancePx
    }
}

@Composable
fun EnchronPlaybackProgressBar(
    positionUs: Long,
    durationUs: Long,
    enabled: Boolean,
    onSeekCommit: (Long) -> Unit,
    onDoubleTapTimeline: () -> Unit,
    modifier: Modifier = Modifier,
    shortcutsEnabled: Boolean = true,
    tag: String? = null
) {
    val safeDurationUs = durationUs.coerceAtLeast(1L)
    val liveFraction = (positionUs.toFloat() / safeDurationUs.toFloat()).coerceIn(0f, 1f)
    val density = LocalDensity.current
    val tapDragThresholdPx = with(density) { DesignTokens.ProgressBar.tapDragThreshold.toPx() }
    val thumbDiameterPx = with(density) { DesignTokens.ProgressBar.thumbDiameter.toPx() }
    val thumbGrabHalfPx = with(density) { (DesignTokens.ProgressBar.thumbGrabWidth * 0.5f).toPx() }
    val doubleTapMaxDistPx = max(thumbGrabHalfPx, with(density) { DesignTokens.ProgressBar.doubleTapMaxDistance.toPx() })
    val gestureScope = rememberCoroutineScope()
    val hoverGroup = rememberEnchronGazeHoverGroup()

    var isDragging by remember { mutableStateOf(false) }
    var dragFraction by remember { mutableFloatStateOf(liveFraction) }
    var pendingSeekTarget by remember { mutableStateOf<Float?>(null) }
    var trackWidthPx by remember { mutableFloatStateOf(1f) }

    LaunchedEffect(liveFraction, pendingSeekTarget) {
        val target = pendingSeekTarget ?: return@LaunchedEffect
        if (abs(liveFraction - target) <= 0.02f) {
            pendingSeekTarget = null
        }
    }

    LaunchedEffect(pendingSeekTarget) {
        if (pendingSeekTarget != null) {
            delay(1200L)
            pendingSeekTarget = null
        }
    }

    val displayedFraction = when {
        isDragging -> dragFraction
        pendingSeekTarget != null -> pendingSeekTarget!!
        else -> liveFraction
    }.coerceIn(0f, 1f)

    val latestFraction by rememberUpdatedState(displayedFraction)
    val latestDurationUs by rememberUpdatedState(safeDurationUs)
    val latestOnSeekCommit by rememberUpdatedState(onSeekCommit)
    val latestOnDoubleTap by rememberUpdatedState(onDoubleTapTimeline)
    val latestShortcutsEnabled by rememberUpdatedState(shortcutsEnabled)

    val displayPosUs = (displayedFraction * safeDurationUs.toDouble()).toLong().coerceIn(0L, safeDurationUs)
    val travelPx = (trackWidthPx - thumbDiameterPx).coerceAtLeast(1f)
    val thumbCenterPx = thumbDiameterPx * 0.5f + displayedFraction * travelPx

    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(DesignTokens.ProgressBar.hitHeight)
            .alpha(if (enabled) 1f else DesignTokens.Surface.disabledControlOpacity)
            .enchronGazeTrigger(hoverGroup, enabled = enabled)
            .onSizeChanged { trackWidthPx = it.width.toFloat().coerceAtLeast(1f) }
            .let { base -> if (tag != null) base.semantics { testTag = tag } else base }
            .pointerInput(enabled) {
                if (!enabled) return@pointerInput
                var lastTapTimeMs = 0L
                var lastTapX = Float.NaN
                var pendingSingleTapJob: Job? = null
                val effectiveSlop = max(tapDragThresholdPx, viewConfiguration.touchSlop * 0.5f)
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    down.consume()
                    val pointerId = down.id
                    val downPos = down.position
                    val travelAtDown = (size.width.toFloat() - thumbDiameterPx).coerceAtLeast(1f)
                    val thumbXAtDown = thumbDiameterPx * 0.5f + latestFraction * travelAtDown
                    val startedOnThumb = abs(downPos.x - thumbXAtDown) <= thumbGrabHalfPx
                    var dragStarted = false
                    var preSlopDx = 0f
                    var workingFraction = latestFraction

                    try {
                        while (true) {
                            val event = awaitPointerEvent()
                            val change = event.changes.firstOrNull { it.id == pointerId } ?: break
                            if (!change.pressed) {
                                change.consume()
                                break
                            }
                            val dx = change.positionChange().x
                            if (!dragStarted) {
                                preSlopDx += dx
                                if (abs(preSlopDx) >= effectiveSlop) {
                                    pendingSingleTapJob?.cancel()
                                    pendingSingleTapJob = null
                                    lastTapTimeMs = 0L
                                    lastTapX = Float.NaN
                                    dragStarted = true
                                    isDragging = true
                                    change.consume()
                                    val travel = (size.width.toFloat() - thumbDiameterPx).coerceAtLeast(1f)
                                    workingFraction = if (startedOnThumb) {
                                        (workingFraction + preSlopDx * SPATIAL_SCRUB_GAIN / travel).coerceIn(0f, 1f)
                                    } else {
                                        PlaybackProgressGestureMath.fractionForX(
                                            x = change.position.x,
                                            widthPx = size.width.toFloat(),
                                            thumbDiameterPx = thumbDiameterPx
                                        )
                                    }
                                    dragFraction = workingFraction
                                }
                            } else {
                                change.consume()
                                val travel = (size.width.toFloat() - thumbDiameterPx).coerceAtLeast(1f)
                                workingFraction = if (startedOnThumb) {
                                    (workingFraction + dx * SPATIAL_SCRUB_GAIN / travel).coerceIn(0f, 1f)
                                } else {
                                    PlaybackProgressGestureMath.fractionForX(
                                        x = change.position.x,
                                        widthPx = size.width.toFloat(),
                                        thumbDiameterPx = thumbDiameterPx
                                    )
                                }
                                dragFraction = workingFraction
                            }
                        }
                    } finally {
                        if (dragStarted) {
                            isDragging = false
                        }
                    }

                    if (dragStarted) {
                        val committed = workingFraction.coerceIn(0f, 1f)
                        pendingSeekTarget = committed
                        latestOnSeekCommit((committed * latestDurationUs.toDouble()).toLong())
                    } else if (!latestShortcutsEnabled) {
                        pendingSingleTapJob?.cancel()
                        pendingSingleTapJob = null
                        lastTapTimeMs = 0L
                        lastTapX = Float.NaN
                        val target = PlaybackProgressGestureMath.fractionForX(
                            x = downPos.x,
                            widthPx = size.width.toFloat(),
                            thumbDiameterPx = thumbDiameterPx
                        )
                        dragFraction = target
                        pendingSeekTarget = target
                        latestOnSeekCommit((target * latestDurationUs.toDouble()).toLong())
                    } else {
                        val now = System.currentTimeMillis()
                        if (PlaybackProgressGestureMath.isDoubleTap(
                                nowMs = now,
                                lastTapTimeMs = lastTapTimeMs,
                                downX = downPos.x,
                                lastTapX = lastTapX,
                                doubleTapTimeoutMs = viewConfiguration.doubleTapTimeoutMillis,
                                maxDistancePx = doubleTapMaxDistPx
                            )
                        ) {
                            pendingSingleTapJob?.cancel()
                            pendingSingleTapJob = null
                            lastTapTimeMs = 0L
                            lastTapX = Float.NaN
                            latestOnDoubleTap()
                        } else {
                            lastTapTimeMs = now
                            lastTapX = downPos.x
                            val target = PlaybackProgressGestureMath.fractionForX(
                                x = downPos.x,
                                widthPx = size.width.toFloat(),
                                thumbDiameterPx = thumbDiameterPx
                            )
                            pendingSingleTapJob?.cancel()
                            pendingSingleTapJob = gestureScope.launch {
                                delay(viewConfiguration.doubleTapTimeoutMillis)
                                lastTapTimeMs = 0L
                                lastTapX = Float.NaN
                                dragFraction = target
                                pendingSeekTarget = target
                                latestOnSeekCommit((target * latestDurationUs.toDouble()).toLong())
                            }
                        }
                    }
                }
            },
        contentAlignment = Alignment.CenterStart
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(DesignTokens.ProgressBar.trackHeight)
                .enchronGazeScaleY(
                    group = hoverGroup,
                    inactiveScaleY = DesignTokens.ProgressBar.inactiveScale,
                    activeScaleY = 1f,
                    durationMs = DesignTokens.AnimationToken.selectionSpringDurationMs,
                    forcedActive = isDragging
                )
        ) {
            PlaybackTrackCanvas(
                displayedFraction = displayedFraction,
                playedColor = DesignTokens.ProgressBar.playedColor,
                modifier = Modifier.fillMaxSize()
            )
            PlaybackTrackCanvas(
                displayedFraction = displayedFraction,
                playedColor = DesignTokens.ProgressBar.playedHoverColor,
                modifier = Modifier
                    .fillMaxSize()
                    .enchronGazeReveal(
                        group = hoverGroup,
                        durationMs = DesignTokens.AnimationToken.selectionSpringDurationMs,
                        forcedActive = isDragging
                    )
            )
        }

        Box(
            modifier = Modifier
                .offset {
                    IntOffset(
                        x = (thumbCenterPx - thumbDiameterPx * 0.5f).roundToInt(),
                        y = 0
                    )
                }
                .size(DesignTokens.ProgressBar.thumbDiameter)
                .enchronGazeScaleUniform(
                    group = hoverGroup,
                    inactiveScale = DesignTokens.ProgressBar.inactiveScale,
                    activeScale = 1f,
                    durationMs = DesignTokens.AnimationToken.selectionSpringDurationMs,
                    forcedActive = isDragging
                )
                .clip(CircleShape)
                .background(Color.White)
                .border(
                    width = DesignTokens.ProgressBar.thumbStrokeWidth,
                    color = DesignTokens.ProgressBar.thumbStroke,
                    shape = CircleShape
                )
        )

        val bubbleHalfEstimatePx = with(density) { 46.dp.toPx() }
        val clampedX = thumbCenterPx.coerceIn(
            bubbleHalfEstimatePx,
            (trackWidthPx - bubbleHalfEstimatePx).coerceAtLeast(bubbleHalfEstimatePx)
        )
        val yOffsetPx = with(density) { (-DesignTokens.ProgressBar.timeBubbleOffset).toPx() }
        Row(
            modifier = Modifier
                .offset {
                    IntOffset(
                        x = (clampedX - bubbleHalfEstimatePx).roundToInt(),
                        y = yOffsetPx.roundToInt()
                    )
                }
                .enchronGazeReveal(
                    group = hoverGroup,
                    durationMs = DesignTokens.AnimationToken.selectionSpringDurationMs,
                    forcedActive = isDragging
                )
                .clip(RoundedCornerShape(DesignTokens.ProgressBar.timeBubbleRadius))
                .background(EnchronVibrant.elevatedRowSurface)
                .border(
                    DesignTokens.Stroke.subtle,
                    DesignTokens.Surface.detailLightDivider,
                    RoundedCornerShape(DesignTokens.ProgressBar.timeBubbleRadius)
                )
                .padding(
                    horizontal = DesignTokens.ProgressBar.timeBubblePaddingH,
                    vertical = DesignTokens.ProgressBar.timeBubblePaddingV
                ),
            horizontalArrangement = Arrangement.spacedBy(DesignTokens.Spacing.xs),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = formatCompactTimeUs(displayPosUs),
                color = EnchronVibrant.headlineText,
                style = PicoTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace)
            )
            Text(
                text = formatCompactTimeUs(safeDurationUs),
                color = EnchronVibrant.secondaryText,
                style = PicoTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace)
            )
        }
    }
}

@Composable
private fun PlaybackTrackCanvas(
    displayedFraction: Float,
    playedColor: Color,
    modifier: Modifier = Modifier
) {
    Canvas(modifier = modifier) {
        val hPx = size.height
        val r = hPx * 0.5f
        val travel = (size.width - hPx).coerceAtLeast(1f)
        val fillWidth = (hPx * 0.5f + displayedFraction * travel).coerceIn(r, size.width)
        drawRoundRect(
            color = DesignTokens.ProgressBar.unplayedColor,
            topLeft = Offset.Zero,
            size = Size(size.width, hPx),
            cornerRadius = CornerRadius(r, r)
        )
        drawRoundRect(
            color = playedColor,
            topLeft = Offset.Zero,
            size = Size(fillWidth, hPx),
            cornerRadius = CornerRadius(r, r)
        )
    }
}

private const val SPATIAL_SCRUB_GAIN: Float = 0.65f

private fun formatCompactTimeUs(us: Long): String {
    val totalSec = (us / 1_000_000L).coerceAtLeast(0L)
    val h = totalSec / 3600L
    val m = (totalSec % 3600L) / 60L
    val s = totalSec % 60L
    return if (h > 0L) "%d:%02d:%02d".format(h, m, s) else "%02d:%02d".format(m, s)
}
