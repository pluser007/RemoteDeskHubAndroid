package com.remotedeskhub.android

import android.content.Context
import android.graphics.Color
import android.text.InputType
import android.util.AttributeSet
import android.view.KeyEvent
import android.view.inputmethod.CompletionInfo
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputConnectionWrapper
import androidx.appcompat.widget.AppCompatEditText

/**
 * Invisible but REAL editable view that acts as a soft-keyboard sink for remote desktop
 * sessions. OEM IMEs (HONOR MagicOS, Gboard, Sogou, etc.) refuse to show the keyboard for
 * a plain 1x1 View backed by a non-editable BaseInputConnection. Extending EditText gives
 * the IME a genuine Editable, while the InputConnection wrapper forwards every committed
 * character / key straight to the remote host and keeps the local buffer empty.
 */
class RemoteImeView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null
) : AppCompatEditText(context, attrs) {

    var onCommitText: ((String) -> Unit)? = null
    var onKeyEvent: ((KeyEvent) -> Unit)? = null

    init {
        isFocusable = true
        isFocusableInTouchMode = true
        isLongClickable = false
        background = null
        setTextColor(Color.TRANSPARENT)
        setCursorVisible(false)
        // 1x1 px is already invisible; keep alpha=1f because some OEM IMEs ignore views
        // whose alpha is near zero.
        alpha = 1f
        inputType = InputType.TYPE_CLASS_TEXT or
            InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS or
            InputType.TYPE_TEXT_FLAG_MULTI_LINE
        imeOptions = EditorInfo.IME_FLAG_NO_EXTRACT_UI or
            EditorInfo.IME_FLAG_NO_FULLSCREEN or
            EditorInfo.IME_FLAG_NO_ENTER_ACTION
    }

    override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection {
        val base = super.onCreateInputConnection(outAttrs)
        outAttrs.inputType = InputType.TYPE_CLASS_TEXT or
            InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS or
            InputType.TYPE_TEXT_FLAG_MULTI_LINE
        outAttrs.imeOptions = EditorInfo.IME_FLAG_NO_EXTRACT_UI or
            EditorInfo.IME_FLAG_NO_FULLSCREEN or
            EditorInfo.IME_FLAG_NO_ENTER_ACTION
        return object : InputConnectionWrapper(base, true) {
            override fun commitText(text: CharSequence?, newCursorPosition: Int): Boolean {
                val s = text?.toString().orEmpty()
                if (s.isNotEmpty()) onCommitText?.invoke(s)
                // Never store typed text locally.
                return true
            }

            override fun setComposingText(text: CharSequence?, newCursorPosition: Int): Boolean {
                // Swallow intermediate pinyin composition; final text arrives via commitText.
                return true
            }

            override fun finishComposingText(): Boolean {
                // Keep the local editable empty instead of committing the composition locally.
                return true
            }

            override fun commitCompletion(text: CompletionInfo?): Boolean {
                text?.text?.toString()?.let { onCommitText?.invoke(it) }
                return true
            }

            override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean {
                repeat(beforeLength.coerceAtLeast(0)) {
                    onKeyEvent?.invoke(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DEL))
                    onKeyEvent?.invoke(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_DEL))
                }
                repeat(afterLength.coerceAtLeast(0)) {
                    onKeyEvent?.invoke(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_FORWARD_DEL))
                    onKeyEvent?.invoke(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_FORWARD_DEL))
                }
                return true
            }

            override fun sendKeyEvent(event: KeyEvent): Boolean {
                onKeyEvent?.invoke(event)
                return true
            }
        }
    }
}
