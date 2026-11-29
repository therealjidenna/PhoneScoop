package com.jidenna.activitylog.service

import android.inputmethodservice.InputMethodService
import android.inputmethodservice.Keyboard
import android.inputmethodservice.KeyboardView
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.textservice.SentenceSuggestionsInfo
import android.view.textservice.SpellCheckerSession
import android.view.textservice.SpellCheckerSession.SpellCheckerSessionListener
import android.view.textservice.SuggestionsInfo
import android.view.textservice.TextInfo
import android.view.textservice.TextServicesManager
import android.widget.TextView
import com.jidenna.activitylog.R
import com.jidenna.activitylog.data.ActivityEntry
import com.jidenna.activitylog.data.AppDatabase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.util.Locale

class LoggingKeyboardService : InputMethodService(), KeyboardView.OnKeyboardActionListener {

    companion object {
        // Maps the placeholder key codes used in qwerty_emoji.xml to the
        // actual emoji string to commit. Keys here MUST match the
        // android:codes values in qwerty_emoji.xml exactly.
        private val EMOJI_MAP: Map<Int, String> = mapOf(
            -101 to "😀", -102 to "😃", -103 to "😄", -104 to "😁", -105 to "😆",
            -106 to "😅", -107 to "😂", -108 to "🤣", -109 to "😊", -110 to "😇",
            -111 to "👍", -112 to "👎", -113 to "👌", -114 to "✌️", -115 to "🤞",
            -116 to "👈", -117 to "👉", -118 to "👆", -119 to "👇", -120 to "🙏",
            -121 to "❤️", -122 to "🧡", -123 to "💛", -124 to "💚", -125 to "💙",
            -126 to "💜", -127 to "🖤", -128 to "🤍", -129 to "🤎", -130 to "💔",
            -131 to "🔥", -132 to "✨", -133 to "🎉", -134 to "🎊", -135 to "💯",
            -136 to "⭐", -137 to "🌟", -138 to "💫", -139 to "⚡", -140 to "☀️"
        )
    }

    private lateinit var keyboardView: KeyboardView
    private lateinit var lettersKeyboard: Keyboard
    private lateinit var symbolsKeyboard: Keyboard
    private lateinit var emojiKeyboard: Keyboard
    private var usingSymbols = false
    private var isShifted = false

    private val buffer = StringBuilder()
    private var currentField: String = "unknown"

    private var spellSession: SpellCheckerSession? = null
    private val currentWord = StringBuilder()
    private var pendingFix: String? = null
    private var pendingFixForWord: String? = null

    // Keep the editor info from the active field so onKey can check its action (Send/Go/Done)
    // and, below, whether the field is a password field.
    private var activeEditorInfo: EditorInfo? = null

    // --- Gboard-style suggestion bar ---
    private lateinit var suggester: WordSuggester
    private lateinit var learnedDictionary: LearnedDictionary
    private val serviceScope = CoroutineScope(Dispatchers.IO)
    private var suggestionViewsInitialized = false
    private lateinit var suggestionViews: List<TextView>
    private var lastCommittedWord: String = ""

    override fun onCreate() {
        super.onCreate()
        val tsm = getSystemService(TEXT_SERVICES_MANAGER_SERVICE) as? TextServicesManager
        spellSession = tsm?.newSpellCheckerSession(null, Locale.getDefault(), spellListener, true)
        suggester = WordSuggester(applicationContext)

        val db = AppDatabase.get(applicationContext)
        learnedDictionary = LearnedDictionary(db.learnedWordDao(), db.learnedBigramDao(), serviceScope)
        serviceScope.launch { learnedDictionary.load() }
    }

    override fun onDestroy() {
        spellSession?.close()
        spellSession = null
        super.onDestroy()
    }

    override fun onCreateInputView(): View {
        val root = layoutInflater.inflate(R.layout.keyboard_view, null)
        keyboardView = root.findViewById(R.id.keyboard_view)

        suggestionViews = listOf(
            root.findViewById(R.id.suggestion_1),
            root.findViewById(R.id.suggestion_2),
            root.findViewById(R.id.suggestion_3)
        )
        suggestionViews.forEach { tv ->
            tv.setOnClickListener {
                val word = tv.text.toString()
                if (word.isNotBlank()) applySuggestion(word)
            }
        }
        suggestionViewsInitialized = true

        lettersKeyboard = Keyboard(this, R.xml.qwerty)
        symbolsKeyboard = Keyboard(this, R.xml.qwerty_symbols)
        emojiKeyboard = Keyboard(this, R.xml.qwerty_emoji)
        usingSymbols = false
        isShifted = true
        keyboardView.keyboard = lettersKeyboard
        keyboardView.setOnKeyboardActionListener(this)
        return root
    }

    override fun onStartInputView(info: EditorInfo, restarting: Boolean) {
        super.onStartInputView(info, restarting)
        activeEditorInfo = info
        currentField = info.packageName ?: "unknown"
        usingSymbols = false
        isShifted = true
        if (::keyboardView.isInitialized) {
            keyboardView.keyboard = lettersKeyboard
            updateShiftKeys()
        }
        currentWord.clear()
        pendingFix = null
        pendingFixForWord = null
        lastCommittedWord = ""
        flushBuffer()
        updateSuggestionsBar()
    }

    override fun onFinishInputView(finishingInput: Boolean) {
        flushBuffer()
        super.onFinishInputView(finishingInput)
    }

    override fun onKey(primaryCode: Int, keyCodes: IntArray?) {
        val ic = currentInputConnection ?: return
        when (primaryCode) {
            Keyboard.KEYCODE_SHIFT -> {
                isShifted = !isShifted
                updateShiftKeys()
            }
            -2 -> {
                usingSymbols = !usingSymbols
                keyboardView.keyboard = if (usingSymbols) symbolsKeyboard else lettersKeyboard
            }
            -3 -> {
                // Open emoji panel
                keyboardView.keyboard = emojiKeyboard
            }
            -4 -> {
                // Back to letters from emoji panel
                usingSymbols = false
                keyboardView.keyboard = lettersKeyboard
                updateShiftKeys()
            }
            -99 -> {
                // Invisible centering spacer in qwerty.xml — not a real key.
            }
            Keyboard.KEYCODE_DELETE -> {
                ic.deleteSurroundingText(1, 0)
                if (buffer.isNotEmpty()) buffer.deleteCharAt(buffer.length - 1)
                if (currentWord.isNotEmpty()) currentWord.deleteCharAt(currentWord.length - 1)
                updateSuggestionsBar()
            }
            10 -> {
                applyAutocorrectIfAny(ic)
                val action = (activeEditorInfo?.imeOptions ?: EditorInfo.IME_ACTION_NONE) and EditorInfo.IME_MASK_ACTION
                // A field can be multi-line (a note, a comment box) yet still declare
                // an action like "Done" that it never really expects Enter to trigger.
                // Gboard treats a multi-line field as wanting a newline regardless of
                // its declared action, and only submits when the field is single-line
                // or explicitly has no multi-line flag. Match that here.
                val isMultiLine = (activeEditorInfo?.inputType ?: 0) and
                        android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE != 0
                if (currentWord.isNotEmpty()) commitWordLearning(currentWord.toString())
                if (!isMultiLine && action != EditorInfo.IME_ACTION_NONE && action != EditorInfo.IME_ACTION_UNSPECIFIED) {
                    ic.performEditorAction(action)
                    buffer.append('\n')
                    currentWord.clear()
                    flushBuffer()
                } else {
                    ic.commitText("\n", 1)
                    buffer.append('\n')
                    currentWord.clear()
                    flushBuffer()
                }
                updateSuggestionsBar()
            }
            32 -> {
                applyAutocorrectIfAny(ic)
                ic.commitText(" ", 1)
                buffer.append(' ')
                if (currentWord.isNotEmpty()) commitWordLearning(currentWord.toString())
                currentWord.clear()
                pendingFix = null
                pendingFixForWord = null
                updateSuggestionsBar()
            }
            else -> {
                val emoji = EMOJI_MAP[primaryCode]
                if (emoji != null) {
                    ic.commitText(emoji, 1)
                    buffer.append(emoji)
                    currentWord.clear()
                    pendingFix = null
                    pendingFixForWord = null
                } else {
                    val c = primaryCode.toChar()
                    ic.commitText(c.toString(), 1)
                    buffer.append(c)
                    if (c.isLetter()) {
                        currentWord.append(c)
                        requestSuggestions()
                        if (isShifted) {
                            isShifted = false
                            updateShiftKeys()
                        }
                    } else {
                        currentWord.clear()
                    }
                }
                updateSuggestionsBar()
            }
        }
    }

    /** Tapping a word in the suggestion bar commits it in place of the word being typed,
     *  followed by a trailing space, the same way Gboard's suggestion strip works. */
    private fun applySuggestion(word: String) {
        val ic = currentInputConnection ?: return
        val typed = currentWord.toString()
        if (typed.isNotEmpty()) {
            ic.deleteSurroundingText(typed.length, 0)
            if (buffer.length >= typed.length) buffer.setLength(buffer.length - typed.length)
        }
        ic.commitText("$word ", 1)
        buffer.append(word).append(' ')
        commitWordLearning(word)
        currentWord.clear()
        pendingFix = null
        pendingFixForWord = null
        updateSuggestionsBar()
    }

    /** True while the focused field is a password field — never learn or suggest
     *  from what's typed there, so a password can't resurface in the suggestion bar. */
    private fun isPasswordField(): Boolean {
        val type = activeEditorInfo?.inputType ?: return false
        val variation = type and android.text.InputType.TYPE_MASK_VARIATION
        return variation == android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD ||
                variation == android.text.InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD ||
                variation == android.text.InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD ||
                variation == android.text.InputType.TYPE_NUMBER_VARIATION_PASSWORD
    }

    /** Records [word] as the word just finished (and, if there was one, as following
     *  [lastCommittedWord]) in the learned dictionary, then makes it the new
     *  "previous word" for next-word prediction. Skipped entirely on password fields. */
    private fun commitWordLearning(word: String) {
        if (!isPasswordField()) {
            learnedDictionary.learnWord(word)
            if (lastCommittedWord.isNotBlank()) learnedDictionary.learnBigram(lastCommittedWord, word)
        }
        lastCommittedWord = word
    }

    /** Refreshes the three suggestion-bar slots: completions of the word being typed,
     *  or next-word predictions once a word has just been finished. Learned words
     *  (from your own typing) are tried before the bundled word list. The center
     *  slot (bold) is always the best guess, same layout as Gboard's strip. */
    private fun updateSuggestionsBar() {
        if (!suggestionViewsInitialized) return
        val word = currentWord.toString()

        val center: String
        val others: List<String>
        if (word.isNotEmpty()) {
            val fix = pendingFix?.takeIf { pendingFixForWord == word && it.isNotBlank() && it != word }
            val learned = learnedDictionary.topCompletions(word)
            val bundled = suggester.completionsFor(word)
            val completions = (learned + bundled).distinct().filter { it != word }
            center = fix ?: completions.firstOrNull() ?: word
            others = (listOf(word) + completions).filter { it != center }.distinct()
        } else {
            val learned = learnedDictionary.topNextWords(lastCommittedWord)
            val bundled = suggester.nextWordSuggestions(lastCommittedWord)
            val predicted = (learned + bundled).distinct()
            center = predicted.firstOrNull().orEmpty()
            others = predicted.drop(1)
        }

        val left = others.getOrNull(0).orEmpty()
        val right = others.getOrNull(1).orEmpty()
        suggestionViews[0].text = left
        suggestionViews[1].text = center
        suggestionViews[2].text = right
        suggestionViews.forEach { it.visibility = if (it.text.isNullOrEmpty()) View.INVISIBLE else View.VISIBLE }
    }

    /** Swap letter keys between upper/lower case based on isShifted. */
    private fun updateShiftKeys() {
        if (!::lettersKeyboard.isInitialized) return
        for (key in lettersKeyboard.keys) {
            val code = key.codes?.getOrNull(0) ?: continue
            if (code in 97..122 || code in 65..90) {
                val lower = code.toChar().lowercaseChar()
                val newChar = if (isShifted) lower.uppercaseChar() else lower
                key.codes[0] = newChar.code
                key.label = newChar.toString()
            }
        }
        if (::keyboardView.isInitialized) keyboardView.invalidateAllKeys()
    }

    private fun applyAutocorrectIfAny(ic: android.view.inputmethod.InputConnection) {
        val word = currentWord.toString()
        val fix = pendingFix
        if (word.isNotEmpty() && fix != null && fix != word && pendingFixForWord == word) {
            ic.deleteSurroundingText(word.length, 0)
            ic.commitText(fix, 1)
            if (buffer.length >= word.length) {
                buffer.setLength(buffer.length - word.length)
                buffer.append(fix)
            }
        }
    }

    private fun requestSuggestions() {
        val word = currentWord.toString()
        if (word.length < 2) return
        spellSession?.getSentenceSuggestions(arrayOf(TextInfo(word)), 3)
    }

    private val spellListener = object : SpellCheckerSessionListener {
        override fun onGetSuggestions(results: Array<out SuggestionsInfo>?) {}

        override fun onGetSentenceSuggestions(results: Array<out SentenceSuggestionsInfo>?) {
            val sentenceInfo = results?.firstOrNull() ?: return
            if (sentenceInfo.suggestionsCount == 0) return
            val info = sentenceInfo.getSuggestionsInfoAt(0) ?: return
            val isTypo = (info.suggestionsAttributes and SuggestionsInfo.RESULT_ATTR_LOOKS_LIKE_TYPO) != 0
            val word = currentWord.toString()
            if (isTypo && info.suggestionsCount > 0) {
                pendingFix = info.getSuggestionAt(0)
                pendingFixForWord = word
            } else {
                pendingFix = null
                pendingFixForWord = null
            }
            updateSuggestionsBar()
        }
    }

    private fun flushBuffer() {
        val text = buffer.toString().trim()
        buffer.clear()
        if (text.isEmpty()) return
        val field = currentField
        CoroutineScope(Dispatchers.IO).launch {
            AppDatabase.get(applicationContext).activityDao().insert(
                ActivityEntry(
                    type = "typed",
                    source = field,
                    content = text,
                    timestamp = System.currentTimeMillis()
                )
            )
        }
    }

    override fun onPress(primaryCode: Int) {}
    override fun onRelease(primaryCode: Int) {}
    override fun onText(text: CharSequence?) {}
    override fun swipeLeft() {}
    override fun swipeRight() {}
    override fun swipeDown() {}
    override fun swipeUp() {}
}
