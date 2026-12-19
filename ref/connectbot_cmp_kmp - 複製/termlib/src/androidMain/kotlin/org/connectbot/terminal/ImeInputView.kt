/*
 * ConnectBot Terminal
 * Copyright 2025 Kenny Root
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 */
package org.connectbot.terminal

import android.content.Context
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputMethodManager
import androidx.compose.ui.input.key.KeyEvent as ComposeKeyEvent

/**
 * A minimal invisible View that provides proper IME input handling for terminal emulation on Android.
 */
internal class ImeInputView(
    context: Context,
    private val keyboardHandler: KeyboardHandler,
    internal val inputMethodManager: InputMethodManager =
        context.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager,
    internal val onUpdateSelection: (view: View, selStart: Int, selEnd: Int, candidatesStart: Int, candidatesEnd: Int) -> Unit =
        { view, selStart, selEnd, candidatesStart, candidatesEnd ->
            inputMethodManager.updateSelection(view, selStart, selEnd, candidatesStart, candidatesEnd)
        },
    internal val onRestartInput: (view: View) -> Unit =
        { view -> inputMethodManager.restartInput(view) },
) : View(context) {

    init {
        isFocusable = true
        isFocusableInTouchMode = true
    }

    var isComposeModeActive: Boolean = false
        set(value) {
            if (field == value) return
            field = value
            if (windowToken != null) {
                onRestartInput(this)
            }
        }

    @Suppress("DEPRECATION")
    fun showIme() {
        if (requestFocus()) {
            inputMethodManager.showSoftInput(this, InputMethodManager.SHOW_FORCED)
        }
    }

    fun hideIme() {
        inputMethodManager.hideSoftInputFromWindow(windowToken, 0)
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        hideIme()
    }

    override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection {
        outAttrs.imeOptions = outAttrs.imeOptions or
            EditorInfo.IME_FLAG_NO_EXTRACT_UI or
            EditorInfo.IME_FLAG_NO_ENTER_ACTION or
            EditorInfo.IME_ACTION_NONE

        if (isComposeModeActive) {
            outAttrs.inputType = EditorInfo.TYPE_CLASS_TEXT
            outAttrs.initialSelStart = 0
            outAttrs.initialSelEnd = 0
        } else {
            outAttrs.inputType = EditorInfo.TYPE_NULL or
                EditorInfo.TYPE_TEXT_VARIATION_PASSWORD or
                EditorInfo.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD or
                EditorInfo.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        }

        return TerminalInputConnection(this, isComposeModeActive).also { activeConnection = it }
    }

    override fun onCheckIsTextEditor(): Boolean = true

    private var activeConnection: TerminalInputConnection? = null

    fun resetImeBuffer() {
        activeConnection?.editable?.clear()
        activeConnection?.resetComposition()
        onUpdateSelection(this, 0, 0, -1, -1)
    }

    private fun restartInputSoon() {
        onRestartInput(this)
    }

    private inner class TerminalInputConnection(
        targetView: View,
        private val fullEditor: Boolean,
    ) : BaseInputConnection(targetView, fullEditor) {

        private var composingText: String = ""
        private var awaitingPostEnterCommitReplay: Boolean = false
        private var postEnterSubmittedText: String? = null

        override fun setComposingText(text: CharSequence?, newCursorPosition: Int): Boolean {
            if (!fullEditor) return super.setComposingText(text, newCursorPosition)

            val newText = text?.toString() ?: ""
            if (awaitingPostEnterCommitReplay &&
                newText.isNotEmpty() &&
                postEnterSubmittedText != null &&
                newText == postEnterSubmittedText
            ) {
                super.setComposingText(text, newCursorPosition)
                awaitingPostEnterCommitReplay = false
                postEnterSubmittedText = null
                composingText = ""
                editable?.clear()
                onUpdateSelection(this@ImeInputView, 0, 0, -1, -1)
                restartInputSoon()
                return true
            }

            if (awaitingPostEnterCommitReplay && newText.isNotEmpty()) {
                awaitingPostEnterCommitReplay = false
                postEnterSubmittedText = null
            }
            super.setComposingText(text, newCursorPosition)

            if (newText == composingText) {
                return true
            }

            if (newText.isEmpty()) {
                if (composingText.isNotEmpty()) {
                    sendBackspaces(composingText.length)
                }
                composingText = ""
                return true
            }

            when {
                newText.startsWith(composingText) -> {
                    val delta = newText.substring(composingText.length)
                    sendTextInput(delta)
                }

                composingText.startsWith(newText) -> {
                    val deleteCount = composingText.length - newText.length
                    sendBackspaces(deleteCount)
                }

                else -> {
                    sendBackspaces(composingText.length)
                    sendTextInput(newText)
                }
            }

            composingText = newText
            return true
        }

        override fun finishComposingText(): Boolean {
            if (!fullEditor) return super.finishComposingText()

            super.finishComposingText()
            composingText = ""
            editable?.clear()
            return true
        }

        override fun deleteSurroundingText(leftLength: Int, rightLength: Int): Boolean {
            if (rightLength == 0 && leftLength == 0) {
                return sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DEL))
            }

            val bounded = leftLength.coerceIn(0, MAX_DELETE_SURROUNDING)
            for (i in 0 until bounded) {
                sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DEL))
            }

            if (bounded > 0 && composingText.isNotEmpty()) {
                val newLength = (composingText.length - bounded).coerceAtLeast(0)
                composingText = composingText.substring(0, newLength)
            }

            super.deleteSurroundingText(leftLength, rightLength)
            return true
        }

        override fun sendKeyEvent(event: KeyEvent): Boolean {
            if (fullEditor) {
                val isKeyDown = event.action == KeyEvent.ACTION_DOWN
                val postEnterSubmittedBeforeDispatch = if (isKeyDown && event.keyCode == KeyEvent.KEYCODE_ENTER) {
                    composingText.takeIf { it.isNotEmpty() }
                } else {
                    null
                }

                val result = this@ImeInputView.dispatchKeyEvent(event)
                if (isKeyDown) {
                    awaitingPostEnterCommitReplay = event.keyCode == KeyEvent.KEYCODE_ENTER
                    postEnterSubmittedText = postEnterSubmittedBeforeDispatch
                    editable?.clear()
                    onUpdateSelection(this@ImeInputView, 0, 0, -1, -1)
                }
                return result
            } else {
                if (event.action == KeyEvent.ACTION_DOWN) {
                    keyboardHandler.onKeyEvent(ComposeKeyEvent(event))
                }
                return true
            }
        }

        override fun commitText(text: CharSequence?, newCursorPosition: Int): Boolean {
            val committedText = text?.toString() ?: ""
            if (!fullEditor) {
                if (committedText.isNotEmpty()) {
                    sendTextInput(committedText)
                }
                return true
            }

            val previousComposingText = composingText
            super.commitText(text, newCursorPosition)

            if (awaitingPostEnterCommitReplay &&
                postEnterSubmittedText != null &&
                committedText == postEnterSubmittedText
            ) {
                awaitingPostEnterCommitReplay = false
                postEnterSubmittedText = null
                composingText = ""
                editable?.clear()
                onUpdateSelection(this@ImeInputView, 0, 0, -1, -1)
                restartInputSoon()
                return true
            }

            awaitingPostEnterCommitReplay = false
            postEnterSubmittedText = null
            if (committedText.isNotEmpty()) {
                if (previousComposingText.isNotEmpty()) {
                    sendBackspaces(previousComposingText.length)
                }
                keyboardHandler.onCommittedText(committedText)
            }
            composingText = ""
            editable?.clear()
            return true
        }

        private fun sendBackspaces(count: Int) {
            repeat(count.coerceAtLeast(0)) {
                sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DEL))
            }
        }

        private fun sendTextInput(text: String) {
            if (text.isNotEmpty()) {
                keyboardHandler.onTextInput(text.encodeToByteArray())
            }
        }

        fun resetComposition() {
            composingText = ""
        }
    }

    companion object {
        private const val MAX_DELETE_SURROUNDING = 4096
    }
}
