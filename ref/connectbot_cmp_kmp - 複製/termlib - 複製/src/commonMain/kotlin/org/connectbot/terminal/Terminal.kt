/*
 * ConnectBot Terminal
 * Copyright 2025 Kenny Root
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 */
package org.connectbot.terminal

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.splineBasedDecay
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.drag
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.pointer.PointerEvent
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.input.pointer.util.addPointerInputChange
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlin.math.ceil
import androidx.compose.ui.input.key.KeyEvent as ComposeKeyEvent

import org.connectbot.terminal.terminal_error_unknown_emulator
import org.jetbrains.compose.resources.stringResource
import org.connectbot.terminal.Res
import org.connectbot.terminal.terminal_selection_copy
import org.connectbot.terminal.terminal_selection_more_options
import org.connectbot.terminal.terminal_selection_more_options_description
import org.connectbot.terminal.terminal_selection_select_all
import org.connectbot.terminal.terminal_selection_share
import org.connectbot.terminal.terminal_selection_paste
import org.connectbot.terminal.terminal_selection_mode_character
import org.connectbot.terminal.terminal_selection_mode_word
import org.connectbot.terminal.terminal_selection_mode_line

private enum class GestureType {
    Undetermined,
    Scroll,
    Selection,
    Zoom,
    HandleDrag,
}

private const val CURSOR_BLINK_RATE_MS = 500L
private const val WAIT_FOR_SECOND_TOUCH_MS = 40L
private const val MAGNIFIER_SIZE_DP = 100
private const val MAGNIFIER_SCALE = 2.5f
private const val IME_SHOW_DELAY_MS = 100L
private const val UI_SETTLE_DELAY_MS = 100L
private const val KEYBOARD_SHOW_DELAY_MS = 50L
private val TERMINAL_BORDER_WIDTH = 2.dp
private const val MIN_ZOOM_SCALE = 0.5f
private const val MAX_ZOOM_SCALE = 3f
private val COPY_BUTTON_SIZE = 48.dp
private val COPY_BUTTON_OFFSET = 48.dp
private const val HANDLE_HIT_RADIUS = 80f
private val MAGNIFIER_VERTICAL_OFFSET = 40.dp
private val FINGER_HEIGHT_DP = 50.dp
private const val MAGNIFIER_CENTER_OFFSET_MULTIPLIER = 1.2f
private val MAGNIFIER_BORDER_WIDTH = 2.dp
private const val MAGNIFIER_BACKGROUND_ALPHA = 0.9f
private const val MAGNIFIER_ROW_RANGE = 3
private val SELECTION_HANDLE_WIDTH = 24.dp
private const val CURSOR_BLOCK_ALPHA = 0.7f
private const val CURSOR_LINE_ALPHA = 0.9f
private const val CURSOR_UNDERLINE_HEIGHT_RATIO = 0.15f
private const val CURSOR_BAR_WIDTH_RATIO = 0.15f
private const val FONT_SIZE_SEARCH_EPSILON = 0.1f
private const val CURLY_UNDERLINE_CYCLES_PER_CHAR = 2f
private const val CURLY_UNDERLINE_AMPLITUDE = 1.5f
private const val DOUBLE_UNDERLINE_SPACING = 2f

@Composable
fun Terminal(
    terminalEmulator: TerminalEmulator,
    modifier: Modifier = Modifier,
    fontFamily: FontFamily = FontFamily.Monospace,
    initialFontSize: TextUnit = 11.sp,
    minFontSize: TextUnit = 6.sp,
    maxFontSize: TextUnit = 30.sp,
    backgroundColor: Color = Color.Black,
    foregroundColor: Color = Color.White,
    selectionBackgroundColor: Color = Color(0xFFB3D7FF),
    selectionForegroundColor: Color = Color.Black,
    keyboardEnabled: Boolean = false,
    showSoftKeyboard: Boolean = true,
    focusRequester: FocusRequester = remember { FocusRequester() },
    onTerminalTap: () -> Unit = {},
    onImeVisibilityChanged: (Boolean) -> Unit = {},
    forcedSize: Pair<Int, Int>? = null,
    modifierManager: ModifierManager? = null,
    onSelectionControllerAvailable: ((SelectionController) -> Unit)? = null,
    onHyperlinkClick: (String) -> Unit = {},
    onComposeControllerAvailable: ((ComposeController) -> Unit)? = null,
    onPasteRequest: (() -> Unit)? = null,
    onShareRequest: ((String) -> Unit)? = null,
    rightAltMode: RightAltMode = RightAltMode.CharacterModifier,
    delKeyMode: DelKeyMode = DelKeyMode.Delete,
    onInterceptKey: ((ComposeKeyEvent) -> Boolean)? = null,
) {
    TerminalWithAccessibility(
        terminalEmulator = terminalEmulator,
        modifier = modifier,
        fontFamily = fontFamily,
        initialFontSize = initialFontSize,
        minFontSize = minFontSize,
        maxFontSize = maxFontSize,
        backgroundColor = backgroundColor,
        foregroundColor = foregroundColor,
        keyboardEnabled = keyboardEnabled,
        showSoftKeyboard = showSoftKeyboard,
        focusRequester = focusRequester,
        onTerminalTap = onTerminalTap,
        onImeVisibilityChanged = onImeVisibilityChanged,
        forcedSize = forcedSize,
        modifierManager = modifierManager,
        onSelectionControllerAvailable = onSelectionControllerAvailable,
        onHyperlinkClick = onHyperlinkClick,
        onComposeControllerAvailable = onComposeControllerAvailable,
        onScrollControllerAvailable = null,
        onPasteRequest = onPasteRequest,
        onShareRequest = onShareRequest,
        onInterceptKey = onInterceptKey,
        rightAltMode = rightAltMode,
        selectionBackgroundColor = selectionBackgroundColor,
        selectionForegroundColor = selectionForegroundColor,
        delKeyMode = delKeyMode,
    )
}

@Composable
internal fun TerminalWithAccessibility(
    terminalEmulator: TerminalEmulator,
    modifier: Modifier = Modifier,
    fontFamily: FontFamily = FontFamily.Monospace,
    initialFontSize: TextUnit = 11.sp,
    minFontSize: TextUnit = 6.sp,
    maxFontSize: TextUnit = 30.sp,
    backgroundColor: Color = Color.Black,
    foregroundColor: Color = Color.White,
    keyboardEnabled: Boolean = false,
    showSoftKeyboard: Boolean = true,
    focusRequester: FocusRequester = remember { FocusRequester() },
    onTerminalTap: () -> Unit = {},
    onImeVisibilityChanged: (Boolean) -> Unit = {},
    forcedSize: Pair<Int, Int>? = null,
    modifierManager: ModifierManager? = null,
    forceAccessibilityEnabled: Boolean? = null,
    onSelectionControllerAvailable: ((SelectionController) -> Unit)? = null,
    onHyperlinkClick: (String) -> Unit = {},
    onComposeControllerAvailable: ((ComposeController) -> Unit)? = null,
    onScrollControllerAvailable: ((ScrollController) -> Unit)? = null,
    onPasteRequest: (() -> Unit)? = null,
    onShareRequest: ((String) -> Unit)? = null,
    onInterceptKey: ((ComposeKeyEvent) -> Boolean)? = null,
    rightAltMode: RightAltMode = RightAltMode.CharacterModifier,
    selectionBackgroundColor: Color = Color(0xFFB3D7FF),
    selectionForegroundColor: Color = Color.Black,
    delKeyMode: DelKeyMode = DelKeyMode.Delete,
) {
    if (terminalEmulator !is TerminalEmulatorImpl) {
        Box(modifier = Modifier.fillMaxSize()) {
            Text(stringResource(Res.string.terminal_error_unknown_emulator))
        }
        return
    }

    val currentOnTerminalTap by rememberUpdatedState(onTerminalTap)
    val currentOnHyperlinkClick by rememberUpdatedState(onHyperlinkClick)
    val currentOnInterceptKey by rememberUpdatedState(onInterceptKey)

    val density = LocalDensity.current
    val haptic = LocalHapticFeedback.current
    val clipboardManager = LocalClipboardManager.current
    val keyboardController = LocalSoftwareKeyboardController.current
    val scope = rememberCoroutineScope()
    val textMeasurer = rememberTextMeasurer()

    val systemAccessibilityEnabled by rememberAccessibilityState()
    val accessibilityEnabled = forceAccessibilityEnabled ?: systemAccessibilityEnabled

    val screenState = rememberTerminalScreenState(terminalEmulator)

    val keyboardHandler = remember(terminalEmulator) {
        KeyboardHandler(terminalEmulator, modifierManager)
    }
    SideEffect {
        keyboardHandler.onInterceptKey = currentOnInterceptKey
    }

    var zoomScale by remember(terminalEmulator) { mutableStateOf(1f) }
    var zoomOffset by remember(terminalEmulator) { mutableStateOf(Offset.Zero) }
    var zoomOrigin by remember(terminalEmulator) { mutableStateOf(TransformOrigin.Center) }
    var isZooming by remember(terminalEmulator) { mutableStateOf(false) }
    var isUserScrolling by remember(terminalEmulator) { mutableStateOf(false) }
    var isDraggingHandle by remember(terminalEmulator) { mutableStateOf(false) }
    var calculatedFontSize by remember(terminalEmulator) { mutableStateOf(initialFontSize) }

    var showMagnifier by remember(terminalEmulator) { mutableStateOf(false) }
    var magnifierPosition by remember(terminalEmulator) { mutableStateOf(Offset.Zero) }

    var cursorBlinkVisible by remember(terminalEmulator) { mutableStateOf(true) }

    var isReviewMode by remember(terminalEmulator) { mutableStateOf(false) }
    val reviewFocusRequester = remember { FocusRequester() }

    val shouldShowIme = keyboardEnabled && showSoftKeyboard
    var imeInputViewRef by remember { mutableStateOf<Any?>(null) }

    DisposableEffect(imeInputViewRef) {
        onDispose {
        }
    }

    LaunchedEffect(shouldShowIme, imeInputViewRef) {
    }

    LaunchedEffect(keyboardEnabled) {
        if (keyboardEnabled && !isAndroid) {
            delay(UI_SETTLE_DELAY_MS)
            try {
                focusRequester.requestFocus()
            } catch (_: Exception) {}
        }
    }

    LaunchedEffect(isReviewMode) {
        if (isReviewMode) {
            keyboardController?.hide()
            delay(UI_SETTLE_DELAY_MS)
            try {
                reviewFocusRequester.requestFocus()
            } catch (_: Exception) {}
        } else {
            if (keyboardEnabled && shouldShowIme) {
                delay(UI_SETTLE_DELAY_MS)
                try {
                    focusRequester.requestFocus()
                } catch (_: Exception) {}
                delay(KEYBOARD_SHOW_DELAY_MS)
                keyboardController?.show()
            }
        }
    }

    LaunchedEffect(screenState) {
        snapshotFlow {
            val s = screenState.snapshot
            Triple(s.cursorVisible, s.cursorBlink, s.cursorRow to s.cursorCol)
        }.collectLatest { (visible, blink, _) ->
            if (visible) {
                cursorBlinkVisible = true
                if (blink) {
                    while (true) {
                        delay(CURSOR_BLINK_RATE_MS)
                        cursorBlinkVisible = !cursorBlinkVisible
                    }
                }
            } else {
                cursorBlinkVisible = false
            }
        }
    }

    val baseCharLayout = remember(fontFamily, calculatedFontSize) {
        textMeasurer.measure("M", style = TextStyle(fontFamily = fontFamily, fontSize = calculatedFontSize))
    }
    val baseCharWidth = baseCharLayout.size.width.toFloat()
    val baseCharHeight = baseCharLayout.size.height.toFloat()
    val baseCharBaseline = baseCharLayout.firstBaseline

    val scrollOffset = remember(terminalEmulator) { Animatable(0f) }
    val maxScroll by remember(terminalEmulator, baseCharHeight) {
        derivedStateOf { screenState.snapshot.scrollback.size * baseCharHeight }
    }
    LaunchedEffect(maxScroll) {
        scrollOffset.updateBounds(0f, maxScroll)
    }

    val selectionManager = remember(terminalEmulator) { SelectionManager() }
    val selectionController = remember(terminalEmulator, selectionManager, clipboardManager, screenState) {
        object : SelectionController {
            override val isSelectionActive: Boolean get() = selectionManager.mode != SelectionMode.NONE
            override fun startSelection(mode: SelectionMode) {
                if (selectionManager.mode == SelectionMode.NONE) {
                    val row = screenState.snapshot.cursorRow.coerceIn(0, screenState.snapshot.rows - 1)
                    val col = screenState.snapshot.cursorCol.coerceIn(0, screenState.snapshot.cols - 1)
                    selectionManager.startSelection(row, col, screenState.snapshot.cols, mode, screenState.snapshot, screenState.scrollbackPosition)
                }
            }
            override fun toggleSelection() {
                if (selectionManager.mode == SelectionMode.NONE) startSelection() else clearSelection()
            }
            override fun moveSelectionUp() = selectionManager.moveSelectionUp(screenState.snapshot.rows)
            override fun moveSelectionDown() = selectionManager.moveSelectionDown(screenState.snapshot.rows)
            override fun moveSelectionLeft() = selectionManager.moveSelectionLeft(screenState.snapshot.cols)
            override fun moveSelectionRight() = selectionManager.moveSelectionRight(screenState.snapshot.cols)
            override fun toggleSelectionMode() = selectionManager.toggleMode(screenState.snapshot.cols, screenState.snapshot, screenState.scrollbackPosition)
            override fun setSelectionMode(mode: SelectionMode) = selectionManager.setMode(mode, screenState.snapshot.cols, screenState.snapshot, screenState.scrollbackPosition)
            override fun selectAll() = selectionManager.selectAll(screenState.snapshot.rows, screenState.snapshot.cols)
            override fun finishSelection() = selectionManager.endSelection()
            override fun copySelection(): String {
                val text = selectionManager.getSelectedText(screenState.snapshot, screenState.scrollbackPosition)
                if (text.isNotEmpty()) {
                    clipboardManager.setText(AnnotatedString(text))
                    selectionManager.clearSelection()
                }
                return text
            }
            override fun clearSelection() = selectionManager.clearSelection()
        }
    }

    val composeMode = remember(terminalEmulator) { ComposeMode() }
    val composeController = remember(terminalEmulator, composeMode, keyboardHandler, selectionController) {
        object : ComposeController {
            override val isComposeModeActive: Boolean get() = composeMode.isActive
            override fun startComposeMode() {
                selectionController.clearSelection()
                composeMode.activate()
            }
            override fun stopComposeMode() {
                composeMode.commit()?.let { t ->
                    var i = 0
                    while (i < t.length) {
                        val cp = t.codePointAt(i)
                        terminalEmulator.dispatchCharacter(0, cp)
                        i += Character.charCount(cp)
                    }
                }
                composeMode.deactivate()
            }
            override fun toggleComposeMode() {
                if (composeMode.isActive) stopComposeMode() else startComposeMode()
            }
            override fun getComposedText(): String = composeMode.buffer
            override val pendingDeadChar: Int get() = keyboardHandler.pendingDeadChar
        }
    }

    LaunchedEffect(composeMode) { keyboardHandler.composeMode = composeMode }
    LaunchedEffect(selectionController) {
        keyboardHandler.selectionController = selectionController
        onSelectionControllerAvailable?.invoke(selectionController)
    }
    LaunchedEffect(keyboardHandler, rightAltMode, delKeyMode) {
        keyboardHandler.rightAltMode = rightAltMode
        keyboardHandler.delKeyMode = delKeyMode
    }
    LaunchedEffect(composeController) { onComposeControllerAvailable?.invoke(composeController) }

    val scrollController = remember(screenState, scrollOffset, scope, maxScroll) {
        object : ScrollController {
            override val scrollbackPosition: Int get() = screenState.scrollbackPosition
            override val maxScrollback: Int get() = screenState.snapshot.scrollback.size
            override fun scrollToBottom() {
                screenState.scrollToBottom()
                scope.launch { scrollOffset.snapTo(0f) }
            }
            override fun scrollToTop() {
                screenState.scrollToTop()
                scope.launch { scrollOffset.snapTo(maxScroll) }
            }
            override fun scrollBy(lines: Int) {
                val newPosition = (screenState.scrollbackPosition + lines).coerceIn(0, maxScrollback)
                screenState.scrollBy(newPosition - screenState.scrollbackPosition)
                scope.launch { scrollOffset.snapTo(newPosition * baseCharHeight) }
            }
        }
    }
    LaunchedEffect(scrollController) { onScrollControllerAvailable?.invoke(scrollController) }

    val tapTracker = remember(terminalEmulator) {
        object {
            var lastTimestamp = 0L
            var lastPosition = Offset.Zero
        }
    }

    LaunchedEffect(screenState, scrollOffset) {
        keyboardHandler.onInputProcessed = {
            screenState.scrollToBottom()
            scope.launch { scrollOffset.snapTo(0f) }
        }
    }
    val viewConfiguration = LocalViewConfiguration.current
    var availableWidth by remember { mutableStateOf(0) }
    var availableHeight by remember { mutableStateOf(0) }

    Box(
        modifier = modifier
            .fillMaxSize()
            .onSizeChanged {
                availableWidth = it.width
                availableHeight = it.height
            }
            .then(
                if (keyboardEnabled) {
                    val focusModifier = if (!isAndroid) Modifier.focusRequester(focusRequester) else Modifier
                    Modifier
                        .onKeyEvent { event ->
                            if (isReviewMode) {
                                when (event.key) {
                                    Key.DirectionUp, Key.DirectionDown, Key.DirectionLeft, Key.DirectionRight, Key.PageUp, Key.PageDown -> false
                                    else -> {
                                        isReviewMode = false
                                        keyboardHandler.onKeyEvent(event)
                                    }
                                }
                            } else {
                                keyboardHandler.onKeyEvent(event)
                            }
                        }
                        .then(focusModifier)
                        .focusable()
                } else {
                    Modifier
                }
            )
    ) {
        if (forcedSize != null) {
            val (forcedRows, forcedCols) = forcedSize
            LaunchedEffect(availableWidth, availableHeight, forcedRows, forcedCols) {
                if (availableWidth == 0 || availableHeight == 0) return@LaunchedEffect
                val optimalSize = findOptimalFontSize(
                    targetRows = forcedRows,
                    targetCols = forcedCols,
                    availableWidth = availableWidth,
                    availableHeight = availableHeight,
                    minSize = minFontSize.value,
                    maxSize = maxFontSize.value,
                    fontFamily = fontFamily,
                    density = density.density,
                    textMeasurer = textMeasurer
                )
                calculatedFontSize = optimalSize.sp
            }
        } else {
            LaunchedEffect(initialFontSize) {
                if (calculatedFontSize != initialFontSize) calculatedFontSize = initialFontSize
            }
        }

        LaunchedEffect(terminalEmulator, availableWidth, availableHeight, forcedSize, baseCharWidth, baseCharHeight) {
            if (availableWidth == 0 || availableHeight == 0 || baseCharWidth <= 0f || baseCharHeight <= 0f) return@LaunchedEffect
            val newCols = forcedSize?.second ?: (availableWidth / baseCharWidth).toInt().coerceAtLeast(1)
            val newRows = forcedSize?.first ?: (availableHeight / baseCharHeight).toInt().coerceAtLeast(1)
            if (newRows != terminalEmulator.dimensions.rows || newCols != terminalEmulator.dimensions.columns) {
                terminalEmulator.resize(newRows, newCols)
                if (selectionManager.mode != SelectionMode.NONE) selectionManager.clampToDimensions(newRows, newCols)
            }
        }

        val newCols = forcedSize?.second ?: (availableWidth / baseCharWidth).toInt().coerceAtLeast(1)
        val newRows = forcedSize?.first ?: (availableHeight / baseCharHeight).toInt().coerceAtLeast(1)

        LaunchedEffect(screenState) {
            snapshotFlow { screenState.snapshot.lines.size to screenState.snapshot.scrollback.size }
                .collect {
                    if (screenState.scrollbackPosition == 0) {
                        screenState.scrollToBottom()
                        scrollOffset.snapTo(0f)
                    }
                }
        }

        LaunchedEffect(screenState.scrollbackPosition) {
            val targetOffset = screenState.scrollbackPosition * baseCharHeight
            if (!isUserScrolling && !scrollOffset.isRunning && scrollOffset.value != targetOffset) {
                scrollOffset.snapTo(targetOffset)
            }
        }

        val terminalWidthPx = newCols * baseCharWidth
        val terminalHeightPx = newRows * baseCharHeight

        Box(
            modifier = (if (forcedSize != null && !isZooming && zoomScale == 1f) {
                Modifier.size(with(density) { terminalWidthPx.toDp() }, with(density) { terminalHeightPx.toDp() }).border(TERMINAL_BORDER_WIDTH, Color(0xFF4CAF50).copy(alpha = 0.6f))
            } else Modifier.fillMaxSize())
            .pointerInput(terminalEmulator, baseCharWidth, baseCharHeight) {
                val touchSlopSquared = viewConfiguration.touchSlop * viewConfiguration.touchSlop
                var scrollJob: Job? = null
                coroutineScope {
                    awaitEachGesture {
                        var gestureType: GestureType = GestureType.Undetermined
                        val down = awaitFirstDown(requireUnconsumed = false)
                        scrollJob?.cancel()

                        val isDoubleTap = (down.uptimeMillis - tapTracker.lastTimestamp) < viewConfiguration.doubleTapTimeoutMillis &&
                            (down.position - tapTracker.lastPosition).getDistanceSquared() < touchSlopSquared

                        if (isDoubleTap) {
                            gestureType = GestureType.Selection
                            val tapCol = (down.position.x / baseCharWidth).toInt()
                                .coerceIn(0, screenState.snapshot.cols - 1)
                            val tapRow = (down.position.y / baseCharHeight).toInt()
                                .coerceIn(0, screenState.snapshot.rows - 1)
                            selectionManager.startSelection(tapRow, tapCol, screenState.snapshot.cols, SelectionMode.WORD, screenState.snapshot, screenState.scrollbackPosition)
                            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                            showMagnifier = true
                            magnifierPosition = down.position
                            tapTracker.lastTimestamp = 0L
                        }

                        if (gestureType == GestureType.Undetermined && selectionManager.mode != SelectionMode.NONE && !selectionManager.isSelecting) {
                            val range = selectionManager.selectionRange
                            if (range != null) {
                                val (touchingStart, touchingEnd) = isTouchingHandle(down.position, range, baseCharWidth, baseCharHeight)
                                if (touchingStart || touchingEnd) {
                                    gestureType = GestureType.HandleDrag
                                    isDraggingHandle = true
                                    showMagnifier = true
                                    magnifierPosition = down.position
                                    var isMovingStart = touchingStart
                                    try {
                                        drag(down.id) { change ->
                                            val newCol = (change.position.x / baseCharWidth).toInt()
                                                .coerceIn(0, screenState.snapshot.cols - 1)
                                            val newRow = (change.position.y / baseCharHeight).toInt()
                                                .coerceIn(0, screenState.snapshot.rows - 1)
                                            selectionManager.selectionRange?.let { current ->
                                                val result = applyHandleDrag(current.startRow, current.startCol, current.endRow, current.endCol, isMovingStart, newRow, newCol)
                                                isMovingStart = result.isMovingStart
                                                selectionManager.updateSelectionStart(result.startRow, result.startCol)
                                                selectionManager.updateSelectionEnd(result.endRow, result.endCol)
                                                selectionManager.adjustSelectionForMode(screenState.snapshot.cols, screenState.snapshot, screenState.scrollbackPosition)
                                            }
                                            magnifierPosition = change.position
                                            change.consume()
                                        }
                                    } finally {
                                        isDraggingHandle = false
                                    }
                                    selectionManager.adjustSelectionForMode(screenState.snapshot.cols, screenState.snapshot, screenState.scrollbackPosition)
                                    showMagnifier = false
                                    return@awaitEachGesture
                                }
                            }
                        }

                        var longPressDetected = false
                        var gestureEnded = false
                        val longPressJob = if (gestureType == GestureType.Undetermined) {
                            launch {
                                delay(viewConfiguration.longPressTimeoutMillis)
                                if (gestureType == GestureType.Undetermined && selectionManager.mode == SelectionMode.NONE && !gestureEnded) {
                                    longPressDetected = true
                                    gestureType = GestureType.Selection
                                    val col = (down.position.x / baseCharWidth).toInt()
                                        .coerceIn(0, screenState.snapshot.cols - 1)
                                    val row = (down.position.y / baseCharHeight).toInt()
                                        .coerceIn(0, screenState.snapshot.rows - 1)
                                    selectionManager.startSelection(row, col, screenState.snapshot.cols, SelectionMode.CHARACTER)
                                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                    showMagnifier = true
                                    magnifierPosition = down.position
                                }
                            }
                        } else null

                        val velocityTracker = VelocityTracker()
                        val primaryPointerId = down.id
                        velocityTracker.addPosition(down.uptimeMillis, down.position)
                        var secondPointer: PointerInputChange? = null
                        val multiTouchTimeout = down.uptimeMillis + WAIT_FOR_SECOND_TOUCH_MS
                        var panAccumulator = Offset.Zero
                        var initialScrollOffset = 0f

                        try {
                            while (true) {
                                val event: PointerEvent = awaitPointerEvent(PointerEventPass.Main)
                                val change = event.changes.find { it.id == primaryPointerId } ?: event.changes.first()
                                velocityTracker.addPointerInputChange(change)
                                val dragAmount = change.positionChange()
                                panAccumulator += dragAmount
                                if (gestureType == GestureType.Undetermined && change.uptimeMillis <= multiTouchTimeout && event.changes.size > 1) {
                                    secondPointer = event.changes.firstOrNull { it.id != primaryPointerId && it.pressed }
                                    if (secondPointer != null) break
                                }
                                if (gestureType == GestureType.Undetermined && !longPressDetected) {
                                    val isGracePeriod = change.uptimeMillis <= multiTouchTimeout
                                    if (!isGracePeriod && panAccumulator.getDistanceSquared() > touchSlopSquared) {
                                        longPressJob?.cancel()
                                        gestureType = GestureType.Scroll
                                        isUserScrolling = true
                                        initialScrollOffset = scrollOffset.value - panAccumulator.y
                                        if (selectionManager.mode != SelectionMode.NONE) selectionManager.clearSelection()
                                    }
                                }
                                when (gestureType) {
                                    GestureType.Selection -> {
                                        if (selectionManager.isSelecting) {
                                            val dragCol = (change.position.x / baseCharWidth).toInt()
                                                .coerceIn(0, screenState.snapshot.cols - 1)
                                            val dragRow = (change.position.y / baseCharHeight).toInt()
                                                .coerceIn(0, screenState.snapshot.rows - 1)
                                            selectionManager.updateSelection(dragRow, dragCol)
                                            selectionManager.adjustSelectionForMode(screenState.snapshot.cols, screenState.snapshot, screenState.scrollbackPosition)
                                            magnifierPosition = change.position
                                        }
                                    }
                                    GestureType.Scroll -> {
                                        val currentMaxScroll = screenState.snapshot.scrollback.size * baseCharHeight
                                        val newOffset = (initialScrollOffset + panAccumulator.y).coerceIn(0f, currentMaxScroll)
                                        scrollJob?.cancel()
                                        scrollJob = launch { scrollOffset.snapTo(newOffset) }
                                        val scrolledLines = (newOffset / baseCharHeight).toInt()
                                        screenState.scrollBy(scrolledLines - screenState.scrollbackPosition)
                                    }
                                    else -> {}
                                }
                                if (event.changes.all { !it.pressed }) break
                                change.consume()
                            }
                        } finally {
                            isUserScrolling = false
                        }

                        if (secondPointer != null) {
                            longPressJob?.cancel()
                            gestureType = GestureType.Zoom
                            isZooming = true
                            val centerX = (down.position.x + secondPointer.position.x) / 2f
                            val centerY = (down.position.y + secondPointer.position.y) / 2f
                            zoomOrigin = TransformOrigin(centerX / size.width, centerY / size.height)
                            while (true) {
                                val event = awaitPointerEvent()
                                if (event.changes.all { !it.pressed }) break
                                if (event.changes.size > 1) {
                                    val gestureZoom = event.calculateZoom()
                                    val gesturePan = event.calculatePan()
                                    zoomOffset += gesturePan
                                    zoomScale = (zoomScale * gestureZoom).coerceIn(MIN_ZOOM_SCALE, MAX_ZOOM_SCALE)
                                    event.changes.forEach { it.consume() }
                                }
                            }
                            isZooming = false
                            zoomScale = 1f
                            zoomOffset = Offset.Zero
                            return@awaitEachGesture
                        }

                        gestureEnded = true
                        longPressJob?.cancel()
                        when (gestureType) {
                            GestureType.Scroll -> {
                                val velocity = velocityTracker.calculateVelocity()
                                scrollJob?.cancel()
                                scrollJob = launch {
                                    scrollOffset.animateDecay(velocity.y, splineBasedDecay(density)) {
                                        val scrolledLines = (value / baseCharHeight).toInt()
                                        screenState.scrollBy(scrolledLines - screenState.scrollbackPosition)
                                    }
                                }
                            }
                            GestureType.Selection -> {
                                showMagnifier = false
                                if (selectionManager.isSelecting) selectionManager.endSelection()
                            }
                            GestureType.Undetermined -> {
                                if (selectionManager.mode != SelectionMode.NONE) {
                                    selectionManager.clearSelection()
                                } else {
                                    val tapCol = (down.position.x / baseCharWidth).toInt()
                                        .coerceIn(0, screenState.snapshot.cols - 1)
                                    val tapRow = (down.position.y / baseCharHeight).toInt()
                                        .coerceIn(0, screenState.snapshot.rows - 1)
                                    val hyperlinkUrl = screenState.getHyperlinkUrlAt(tapRow, tapCol, terminalEmulator.autoDetectUrls)
                                    if (hyperlinkUrl != null) currentOnHyperlinkClick(hyperlinkUrl)
                                    else {
                                        if (keyboardEnabled) focusRequester.requestFocus()
                                        currentOnTerminalTap()
                                    }
                                }
                                tapTracker.lastTimestamp = down.uptimeMillis
                                tapTracker.lastPosition = down.position
                            }
                            else -> {}
                        }
                    }
                }
            }
        ) {
            Box(
                modifier = Modifier.fillMaxSize().background(backgroundColor)
                    .clearAndSetSemantics {}
                    .graphicsLayer {
                        translationX = zoomOffset.x * zoomScale
                        translationY = zoomOffset.y * zoomScale
                        scaleX = zoomScale
                        scaleY = zoomScale
                        transformOrigin = zoomOrigin
                    }
            ) {
                TerminalRows(
                    screenState = screenState,
                    charWidth = baseCharWidth,
                    charHeight = baseCharHeight,
                    charBaseline = baseCharBaseline,
                    textMeasurer = textMeasurer,
                    fontFamily = fontFamily,
                    fontSize = calculatedFontSize,
                    defaultFg = foregroundColor,
                    defaultBg = backgroundColor,
                    autoDetectUrls = terminalEmulator.autoDetectUrls,
                )

                Canvas(modifier = Modifier.fillMaxSize()) {
                    val snapshot = screenState.snapshot
                    if (selectionManager.mode != SelectionMode.NONE) {
                        for (row in 0 until snapshot.rows) {
                            val line = screenState.getVisibleLine(row)
                            drawTerminalLine(
                                line = line,
                                row = row,
                                charWidth = baseCharWidth,
                                charHeight = baseCharHeight,
                                charBaseline = baseCharBaseline,
                                textMeasurer = textMeasurer,
                                fontFamily = fontFamily,
                                fontSize = calculatedFontSize,
                                defaultFg = foregroundColor,
                                defaultBg = backgroundColor,
                                selectionManager = selectionManager,
                                autoDetectUrls = terminalEmulator.autoDetectUrls,
                                selectionBackgroundColor = selectionBackgroundColor,
                                selectionForegroundColor = selectionForegroundColor,
                                selectedOnly = true,
                            )
                        }
                    }

                    if (snapshot.cursorVisible && screenState.scrollbackPosition == 0 && cursorBlinkVisible) {
                        drawCursor(
                            row = snapshot.cursorRow,
                            col = snapshot.cursorCol,
                            charWidth = baseCharWidth,
                            charHeight = baseCharHeight,
                            foregroundColor = foregroundColor,
                            cursorShape = snapshot.cursorShape,
                            pendingDeadChar = composeController.pendingDeadChar,
                            charBaseline = baseCharBaseline,
                            textMeasurer = textMeasurer,
                            fontFamily = fontFamily,
                            fontSize = calculatedFontSize
                        )
                    }

                    if (composeMode.isActive && screenState.scrollbackPosition == 0) {
                        drawComposeOverlay(
                            buffer = composeMode.buffer,
                            cursorRow = snapshot.cursorRow,
                            cursorCol = snapshot.cursorCol,
                            totalCols = snapshot.cols,
                            charWidth = baseCharWidth,
                            charHeight = baseCharHeight,
                            charBaseline = baseCharBaseline,
                            textMeasurer = textMeasurer,
                            fontFamily = fontFamily,
                            fontSize = calculatedFontSize
                        )
                    }

                    if (selectionManager.mode != SelectionMode.NONE && !selectionManager.isSelecting) {
                        selectionManager.selectionRange?.let { range ->
                            val startPosition = range.getStartPosition()
                            drawSelectionHandle(startPosition.first, startPosition.second, baseCharWidth, baseCharHeight, false)
                            val endPosition = range.getEndPosition()
                            drawSelectionHandle(endPosition.first, endPosition.second, baseCharWidth, baseCharHeight, true)
                        }
                    }
                }
            }

            if (accessibilityEnabled) {
                AccessibilityOverlay(
                    screenState = screenState,
                    charHeight = baseCharHeight,
                    modifier = Modifier.fillMaxSize().focusRequester(reviewFocusRequester).focusable(),
                    onToggleReviewMode = { isReviewMode = !isReviewMode },
                    isReviewMode = isReviewMode,
                )
                if (!isReviewMode && keyboardEnabled) {
                    LiveOutputRegion(screenState = screenState, enabled = true, modifier = Modifier.fillMaxSize())
                }
            }
        }

        if (showMagnifier) {
            MagnifyingGlass(
                position = magnifierPosition,
                screenState = screenState,
                baseCharWidth = baseCharWidth,
                baseCharHeight = baseCharHeight,
                baseCharBaseline = baseCharBaseline,
                textMeasurer = textMeasurer,
                fontFamily = fontFamily,
                fontSize = calculatedFontSize,
                backgroundColor = backgroundColor,
                foregroundColor = foregroundColor,
                selectionManager = selectionManager,
                autoDetectUrls = terminalEmulator.autoDetectUrls,
                componentWidth = availableWidth,
                componentHeight = availableHeight,
                selectionBackgroundColor = selectionBackgroundColor,
                selectionForegroundColor = selectionForegroundColor,
            )
        }

        if (selectionManager.mode != SelectionMode.NONE && !selectionManager.isSelecting && !isDraggingHandle) {
            selectionManager.selectionRange?.let { range ->
                val endPosition = range.getEndPosition()
                val buttonRowWidthPx = with(density) { (COPY_BUTTON_SIZE * 2 + 8.dp).toPx() }
                val buttonHeightPx = with(density) { COPY_BUTTON_SIZE.toPx() }
                val buttonX = (endPosition.second * baseCharWidth).coerceAtMost(availableWidth - buttonRowWidthPx).coerceAtLeast(0f)
                val handleHeightPx = with(density) { SELECTION_HANDLE_WIDTH.toPx() }
                val marginPx = with(density) { 8.dp.toPx() }
                var buttonY = (endPosition.first + 1) * baseCharHeight + handleHeightPx + marginPx
                if (buttonY + buttonHeightPx > availableHeight) {
                    buttonY = endPosition.first * baseCharHeight - handleHeightPx - buttonHeightPx - marginPx
                }

                var overflowMenuExpanded by remember { mutableStateOf(false) }
                val moreOptionsDesc = stringResource(Res.string.terminal_selection_more_options_description)
                Box(modifier = Modifier.offset(with(density) { buttonX.toDp() }, with(density) { buttonY.coerceAtLeast(0f).toDp() })) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FloatingActionButton(
                            onClick = {
                                val selectedText = selectionManager.getSelectedText(screenState.snapshot, screenState.scrollbackPosition)
                                clipboardManager.setText(AnnotatedString(selectedText))
                                selectionManager.clearSelection()
                            },
                            modifier = Modifier.size(COPY_BUTTON_SIZE),
                            containerColor = Color.White,
                            contentColor = Color.Black,
                        ) {
                            Text(stringResource(Res.string.terminal_selection_copy), style = MaterialTheme.typography.labelSmall)
                        }
                        Box {
                            FloatingActionButton(
                                onClick = {
                                    overflowMenuExpanded = true
                                },
                                modifier = Modifier.size(COPY_BUTTON_SIZE).semantics { contentDescription = moreOptionsDesc; role = Role.Button },
                                containerColor = Color.White,
                                contentColor = Color.Black,
                            ) {
                                Text(stringResource(Res.string.terminal_selection_more_options), style = MaterialTheme.typography.labelSmall)
                            }
                            DropdownMenu(expanded = overflowMenuExpanded, onDismissRequest = {
                                overflowMenuExpanded = false
                            }) {
                                DropdownMenuItem(text = { Text(stringResource(Res.string.terminal_selection_select_all)) }, onClick = { selectionController.selectAll(); overflowMenuExpanded = false })
                                DropdownMenuItem(text = { Text(stringResource(Res.string.terminal_selection_share)) }, onClick = {
                                    val selectedText = selectionManager.getSelectedText(screenState.snapshot, screenState.scrollbackPosition)
                                    onShareRequest?.invoke(selectedText)
                                    overflowMenuExpanded = false
                                })
                                if (onPasteRequest != null) {
                                    DropdownMenuItem(text = { Text(stringResource(Res.string.terminal_selection_paste)) }, onClick = { selectionManager.clearSelection(); onPasteRequest(); overflowMenuExpanded = false })
                                }
                                DropdownMenuItem(text = {
                                    val modeLabel = when (selectionManager.mode) {
                                        SelectionMode.CHARACTER -> stringResource(Res.string.terminal_selection_mode_character)
                                        SelectionMode.WORD -> stringResource(Res.string.terminal_selection_mode_word)
                                        else -> stringResource(Res.string.terminal_selection_mode_line)
                                    }
                                    Text(modeLabel)
                                }, onClick = { selectionController.toggleSelectionMode() })
                            }
                        }
                    }
                }
            }
        }

        TerminalIme(
            enabled = keyboardEnabled,
            keyboardHandler = keyboardHandler,
            focusRequester = focusRequester,
            modifier = Modifier.size(1.dp),
            onImeInputViewCreated = { imeInputViewRef = it }
        )
    }
}

@Composable
private fun TerminalRows(
    screenState: TerminalScreenState,
    charWidth: Float,
    charHeight: Float,
    charBaseline: Float,
    textMeasurer: TextMeasurer,
    fontFamily: FontFamily,
    fontSize: TextUnit,
    defaultFg: Color,
    defaultBg: Color,
    autoDetectUrls: Boolean,
) {
    val density = LocalDensity.current
    val rowHeight = with(density) { charHeight.toDp() }
    val snapshot = screenState.snapshot
    val hyperlinkMasks = remember(snapshot.sequenceNumber, screenState.scrollbackPosition, autoDetectUrls) {
        if (!autoDetectUrls) emptyList()
        else List(snapshot.rows) { row -> BooleanArray(snapshot.cols) { col -> screenState.getHyperlinkUrlAt(row, col, true) != null } }
    }

    for (row in 0 until snapshot.rows) {
        val line = screenState.getVisibleLine(row)
        key(row, line.lastModified, line.semanticSegments, screenState.scrollbackPosition) {
            Canvas(modifier = Modifier.fillMaxWidth().height(rowHeight).offset(y = with(density) { (row * charHeight).toDp() })) {
                drawTerminalLine(line, 0, charWidth, charHeight, charBaseline, textMeasurer, fontFamily, fontSize, defaultFg, defaultBg, null, autoDetectUrls, hyperlinkMasks.getOrNull(row))
            }
        }
    }
}

private fun DrawScope.drawTerminalLine(
    line: TerminalLine,
    row: Int,
    charWidth: Float,
    charHeight: Float,
    charBaseline: Float,
    textMeasurer: TextMeasurer,
    fontFamily: FontFamily,
    fontSize: TextUnit,
    defaultFg: Color,
    defaultBg: Color,
    selectionManager: SelectionManager?,
    autoDetectUrls: Boolean = false,
    hyperlinkMask: BooleanArray? = null,
    selectionBackgroundColor: Color = Color(0xFFB3D7FF),
    selectionForegroundColor: Color = Color.Black,
    selectedOnly: Boolean = false,
) {
    val y = row * charHeight
    var x = 0f

    line.cells.forEachIndexed { col, cell ->
        val cellWidth = charWidth * cell.width
        val isSelected = selectionManager?.isCellSelected(row, col, line) == true
        if (selectedOnly && !isSelected) {
            x += cellWidth
            return@forEachIndexed
        }

        val isHyperlink = hyperlinkMask?.getOrNull(col) ?: (line.getHyperlinkUrlAt(col, autoDetectUrls) != null)
        val baseFgColor = if (cell.reverse) cell.bgColor else cell.fgColor
        val bgColor = if (cell.reverse) cell.fgColor else cell.bgColor
        val finalBgColor = if (isSelected) selectionBackgroundColor else bgColor

        if (finalBgColor != defaultBg || isSelected) {
            drawRect(color = finalBgColor, topLeft = Offset(x, y), size = Size(cellWidth, charHeight))
        }

        if ((cell.char != ' ' && cell.char != '\u0000') || cell.combiningChars.isNotEmpty()) {
            val fgColor = if (isSelected) selectionForegroundColor else baseFgColor
            val text = if (cell.combiningChars.isEmpty()) cell.char.toString() else buildString { append(cell.char); cell.combiningChars.forEach { append(it) } }

            val style = TextStyle(
                color = fgColor,
                fontSize = fontSize,
                fontFamily = fontFamily,
                fontWeight = if (cell.bold) FontWeight.Bold else FontWeight.Normal,
                fontStyle = if (cell.italic) FontStyle.Italic else FontStyle.Normal,
                textDecoration = if (cell.underline == 1 || isHyperlink) TextDecoration.Underline else TextDecoration.None
            )

            drawText(
                textMeasurer = textMeasurer,
                text = text,
                topLeft = Offset(x, y + charBaseline - (fontSize.toPx() * 0.8f)),
                style = style
            )

            if (cell.underline == 2) {
                val baseY = y + charBaseline + 2f
                drawLine(fgColor, Offset(x, baseY), Offset(x + cellWidth, baseY))
                drawLine(fgColor, Offset(x, baseY + DOUBLE_UNDERLINE_SPACING), Offset(x + cellWidth, baseY + DOUBLE_UNDERLINE_SPACING))
            }

            if (cell.underline == 3) {
                val wavelength = charWidth / CURLY_UNDERLINE_CYCLES_PER_CHAR
                val amplitude = CURLY_UNDERLINE_AMPLITUDE
                val halfWave = wavelength / 2
                val baseY = y + charBaseline + 3f
                val path = Path().apply {
                    moveTo(x, baseY - amplitude)
                    var curX = x
                    var down = true
                    while (curX < x + cellWidth) {
                        curX += halfWave
                        if (curX > x + cellWidth) curX = x + cellWidth
                        lineTo(curX, if (down) baseY + amplitude else baseY - amplitude)
                        down = !down
                    }
                }
                drawPath(path, fgColor, style = androidx.compose.ui.graphics.drawscope.Stroke(width = 1f))
            }
        }
        x += cellWidth
    }
}

private fun DrawScope.drawSelectionHandle(row: Int, col: Int, charWidth: Float, charHeight: Float, pointingDown: Boolean, color: Color = Color.White) {
    val handleWidthPx = SELECTION_HANDLE_WIDTH.toPx()
    val handleX = col * charWidth + charWidth / 2
    val handleY = if (pointingDown) (row + 1) * charHeight else row * charHeight
    val circleRadius = handleWidthPx / 2
    val circleY = if (pointingDown) handleY + circleRadius else handleY - circleRadius
    drawCircle(color, circleRadius, Offset(handleX, circleY))
}

private fun DrawScope.drawCursor(row: Int, col: Int, charWidth: Float, charHeight: Float, foregroundColor: Color, cursorShape: CursorShape = CursorShape.BLOCK, pendingDeadChar: Int = 0, charBaseline: Float = 0f, textMeasurer: TextMeasurer? = null, fontFamily: FontFamily = FontFamily.Monospace, fontSize: TextUnit = 11.sp) {
    val x = col * charWidth
    val y = row * charHeight
    when (cursorShape) {
        CursorShape.BLOCK -> drawRect(foregroundColor, Offset(x, y), Size(charWidth, charHeight), alpha = CURSOR_BLOCK_ALPHA)
        CursorShape.UNDERLINE -> {
            val h = charHeight * CURSOR_UNDERLINE_HEIGHT_RATIO
            drawRect(foregroundColor, Offset(x, y + charHeight - h), Size(charWidth, h), alpha = CURSOR_LINE_ALPHA)
        }
        CursorShape.BAR_LEFT -> {
            val w = charWidth * CURSOR_BAR_WIDTH_RATIO
            drawRect(foregroundColor, Offset(x, y), Size(w, charHeight), alpha = CURSOR_LINE_ALPHA)
        }
    }
    if (pendingDeadChar != 0 && textMeasurer != null) {
        val accentColor = if (cursorShape == CursorShape.BLOCK && foregroundColor.luminance() > 0.5f) Color.Black else Color.White
        val cpText = String(intArrayOf(pendingDeadChar), 0, 1)
        drawText(textMeasurer, cpText, Offset(x, y + charBaseline - (fontSize.toPx() * 0.8f)), TextStyle(color = accentColor, fontSize = fontSize, fontFamily = fontFamily))
    }
}

private val COMPOSE_OVERLAY_BACKGROUND = Color(0xFF2E7D32).copy(alpha = 0.85f)
private const val COMPOSE_CURSOR_BAR_WIDTH = 2f

private fun DrawScope.drawComposeOverlay(buffer: String, cursorRow: Int, cursorCol: Int, totalCols: Int, charWidth: Float, charHeight: Float, charBaseline: Float, textMeasurer: TextMeasurer, fontFamily: FontFamily, fontSize: TextUnit) {
    if (buffer.isEmpty()) return
    val x = cursorCol * charWidth
    val y = cursorRow * charHeight
    val availableCols = totalCols - cursorCol
    val displayText = if (buffer.length > availableCols) "..." + buffer.takeLast(availableCols - 3) else buffer
    val layout = textMeasurer.measure(displayText, TextStyle(fontFamily = fontFamily, fontSize = fontSize))
    val displayWidth = layout.size.width.toFloat()

    drawRect(COMPOSE_OVERLAY_BACKGROUND, Offset(x, y), Size(displayWidth.coerceAtLeast(charWidth), charHeight))
    drawText(textMeasurer, displayText, Offset(x, y + charBaseline - (fontSize.toPx() * 0.8f)), TextStyle(color = Color.White, fontSize = fontSize, fontFamily = fontFamily))
    drawRect(Color.White, Offset(x + displayWidth, y), Size(COMPOSE_CURSOR_BAR_WIDTH, charHeight), alpha = CURSOR_LINE_ALPHA)
}

private fun isTouchingHandle(pos: Offset, range: SelectionRange, charWidth: Float, charHeight: Float): Pair<Boolean, Boolean> {
    val handleRadius = charHeight * 0.4f
    val startPos = Offset(range.startCol * charWidth + charWidth / 2, range.startRow * charHeight - handleRadius)
    val endPos = Offset(range.endCol * charWidth + charWidth / 2, (range.endRow + 1) * charHeight + handleRadius)
    return Pair((pos - startPos).getDistance() < HANDLE_HIT_RADIUS, (pos - endPos).getDistance() < HANDLE_HIT_RADIUS)
}

private fun magnifierOffset(pos: Offset, sizePx: Float, vertPx: Float, fingerPx: Float, width: Int, height: Int): Offset {
    val cx = (pos.x - sizePx / 2).coerceIn(0f, (width - sizePx).coerceAtLeast(0f))
    val above = pos.y - vertPx - sizePx
    return if (above >= 0f) Offset(cx, above) else Offset(cx, (pos.y + fingerPx + vertPx).coerceAtMost((height - sizePx).coerceAtLeast(0f)))
}

@Composable
private fun MagnifyingGlass(
    position: Offset,
    screenState: TerminalScreenState,
    baseCharWidth: Float,
    baseCharHeight: Float,
    baseCharBaseline: Float,
    textMeasurer: TextMeasurer,
    fontFamily: FontFamily,
    fontSize: TextUnit,
    backgroundColor: Color,
    foregroundColor: Color,
    selectionManager: SelectionManager,
    autoDetectUrls: Boolean = false,
    componentWidth: Int = 0,
    componentHeight: Int = 0,
    selectionBackgroundColor: Color = Color(0xFFB3D7FF),
    selectionForegroundColor: Color = Color.Black,
) {
    val density = LocalDensity.current
    val sizePx = with(density) { MAGNIFIER_SIZE_DP.dp.toPx() }
    val vertPx = with(density) { MAGNIFIER_VERTICAL_OFFSET.toPx() }
    val fingerPx = with(density) { FINGER_HEIGHT_DP.toPx() }
    val mPos = magnifierOffset(position, sizePx, vertPx, fingerPx, componentWidth, componentHeight)
    val centerOffset = Offset(position.x - (sizePx / MAGNIFIER_SCALE) * MAGNIFIER_CENTER_OFFSET_MULTIPLIER, position.y - (sizePx / MAGNIFIER_SCALE) * MAGNIFIER_CENTER_OFFSET_MULTIPLIER)

    Box(modifier = Modifier.offset(with(density) { mPos.x.toDp() }, with(density) { mPos.y.toDp() }).size(MAGNIFIER_SIZE_DP.dp).border(MAGNIFIER_BORDER_WIDTH, Color.Gray, CircleShape).background(Color.White.copy(alpha = MAGNIFIER_BACKGROUND_ALPHA), CircleShape).clip(CircleShape)) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            drawRect(backgroundColor, size = size)
            translate(-centerOffset.x * MAGNIFIER_SCALE, -centerOffset.y * MAGNIFIER_SCALE) {
                scale(MAGNIFIER_SCALE, MAGNIFIER_SCALE) {
                    val centerRow = (position.y / baseCharHeight).toInt().coerceIn(0, screenState.snapshot.rows - 1)
                    for (ro in -MAGNIFIER_ROW_RANGE..MAGNIFIER_ROW_RANGE) {
                        val row = (centerRow + ro).coerceIn(0, screenState.snapshot.rows - 1)
                        drawTerminalLine(screenState.getVisibleLine(row), row, baseCharWidth, baseCharHeight, baseCharBaseline, textMeasurer, fontFamily, fontSize, foregroundColor, backgroundColor, selectionManager, autoDetectUrls, null, selectionBackgroundColor, selectionForegroundColor)
                    }
                }
            }
        }
    }
}

private fun calculateDimensions(rows: Int, cols: Int, fontSize: Float, fontFamily: FontFamily, density: Float, textMeasurer: TextMeasurer): Pair<Float, Float> {
    val layout = textMeasurer.measure("M", style = TextStyle(fontFamily = fontFamily, fontSize = fontSize.sp))
    return (cols * layout.size.width.toFloat()) to (rows * layout.size.height.toFloat())
}

private fun findOptimalFontSize(targetRows: Int, targetCols: Int, availableWidth: Int, availableHeight: Int, minSize: Float, maxSize: Float, fontFamily: FontFamily, density: Float, textMeasurer: TextMeasurer): Float {
    var min = minSize
    var max = maxSize
    while (max - min > FONT_SIZE_SEARCH_EPSILON) {
        val mid = (min + max) / 2f
        val (w, h) = calculateDimensions(targetRows, targetCols, mid, fontFamily, density, textMeasurer)
        if (w <= availableWidth && h <= availableHeight) min = mid else max = mid
    }
    return min.coerceIn(minSize, maxSize)
}

internal fun applyHandleDrag(startRow: Int, startCol: Int, endRow: Int, endCol: Int, isMovingStart: Boolean, newRow: Int, newCol: Int): HandleDragResult {
    val anchorRow = if (isMovingStart) endRow else startRow
    val anchorCol = if (isMovingStart) endCol else startCol
    val updatedStartRow = if (isMovingStart) newRow else startRow
    val updatedStartCol = if (isMovingStart) newCol else startCol
    val updatedEndRow = if (isMovingStart) endRow else newRow
    val updatedEndCol = if (isMovingStart) endCol else newCol
    val crossed = if (isMovingStart) newRow > anchorRow || (newRow == anchorRow && newCol > anchorCol) else newRow < anchorRow || (newRow == anchorRow && newCol < anchorCol)
    return if (!crossed) HandleDragResult(updatedStartRow, updatedStartCol, updatedEndRow, updatedEndCol, isMovingStart)
    else if (!isMovingStart) HandleDragResult(newRow, newCol, anchorRow, anchorCol, true)
    else HandleDragResult(anchorRow, anchorCol, newRow, newCol, false)
}

internal data class HandleDragResult(val startRow: Int, val startCol: Int, val endRow: Int, val endCol: Int, val isMovingStart: Boolean)
