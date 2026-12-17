package io.github.zapretkvn.android.ui

import android.content.Context
import android.graphics.Typeface
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.EditText

/**
 * The field of the profile JSON editor: a plain Android [EditText], not a Compose text field (owner 2026-12-17 «JSON не даёт
 * редактировать: открываю — зависает и крашит»). Measured on the emulator with a profile built from the real test
 * subscription (`LargeProfileEditorInstrumentedTest`):
 * - the Compose field re-laid out the whole text on every key, about 0.6 s per key already at 280 servers (308 K characters);
 * - at three times that size it crashed: Compose autofill sent the whole value to the system `AutofillManager` over Binder,
 *   and 935 KB is over the transaction limit (`TransactionTooLargeException`).
 * [EditText] lays text out in blocks (`DynamicLayout`) and lets the app keep the text away from autofill, spelling
 * suggestions and the full-screen extract editor, which would each copy the whole text to another process.
 * Measured at 1.8 M characters (1680 real servers): no crash; a key costs 0.07 s with line wrap and 1.1-1.7 s without
 * (horizontal scrolling makes the field measure every line on each key), so a text above [NO_WRAP_LIMIT] is always wrapped.
 */
object JsonEditText {
    /** What screen readers say for the field (and how the UI tests find it). */
    const val DESCRIPTION = "Редактор JSON профиля"

    /** An EditText that never takes a length limit: Android puts a LengthFilter(5000) on it by itself (seen on API 36 when the
     *  input type changes), which cut a 300 K profile to 5000 characters before it reached the editor. */
    private class UnlimitedEditText(context: Context) : EditText(context) {
        override fun setFilters(filters: Array<out android.text.InputFilter>?) {
            super.setFilters(filters.orEmpty().filterNot { it is android.text.InputFilter.LengthFilter }.toTypedArray())
        }
    }

    fun create(context: Context, onChange: (String) -> Unit): EditText = UnlimitedEditText(context).apply {
        contentDescription = DESCRIPTION
        importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        imeOptions = EditorInfo.IME_FLAG_NO_EXTRACT_UI or EditorInfo.IME_FLAG_NO_FULLSCREEN
        typeface = Typeface.MONOSPACE
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        gravity = Gravity.TOP or Gravity.START
        background = null   // the screen draws the frame; the EditText underline would be a second line under it
        val pad = (8 * resources.displayMetrics.density).toInt()
        setPadding(pad, pad, pad, pad)
        isVerticalScrollBarEnabled = true
        addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                if (tag == SETTING) return   // our own setText, not the person's edit
                onChange(s?.toString().orEmpty())
            }
        })
    }

    /** Puts [text] into the field only when it differs (a person's own edit comes back unchanged), keeping the cursor where it can. */
    fun show(field: EditText, text: String, editable: Boolean, wrap: Boolean) {
        field.setHorizontallyScrolling(!(wrap || text.length > NO_WRAP_LIMIT))
        if (field.keyListener != null) editingListeners[field] = field.keyListener
        val wanted = if (editable) editingListeners[field] else null   // null = read-only, still scrollable and selectable
        if (field.keyListener !== wanted) {
            val type = field.inputType
            field.keyListener = wanted
            if (wanted != null) field.inputType = type or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        }
        if (field.text.length == text.length && field.text.toString() == text) return
        val cursor = field.selectionStart.coerceIn(0, text.length)
        field.tag = SETTING
        try {
            field.setText(text)
            field.setSelection(cursor)
        } finally {
            field.tag = null
        }
    }

    private const val SETTING = "kvn-json-setting"
    /** Above this many characters the «без переноса» choice is ignored: the measured key cost grows with the text without wrap. */
    const val NO_WRAP_LIMIT = 120_000
    private val editingListeners = java.util.WeakHashMap<EditText, android.text.method.KeyListener>()
}
