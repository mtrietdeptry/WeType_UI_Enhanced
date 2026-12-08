package com.xposed.wetypehook.wetype.hook

import android.inputmethodservice.InputMethodService
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import android.view.KeyEvent
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputConnectionWrapper
import com.xposed.wetypehook.xposed.Log
import com.xposed.wetypehook.xposed.findMethod
import com.xposed.wetypehook.xposed.hookAfter
import java.util.WeakHashMap

object VietnameseTelexHooks {
    private val wrappedConnections = WeakHashMap<InputConnection, TelexInputConnection>()

        fun hook(sourcePackage: String) {
        runCatching {
            findMethod("android.inputmethodservice.InputMethodService") {
                name == "getCurrentInputConnection" && parameterTypes.isEmpty()
            }.hookAfter { param ->
                val service = param.thisObject as? InputMethodService ?: return@hookAfter
                if (service.packageName != sourcePackage) return@hookAfter
                val original = param.result as? InputConnection ?: return@hookAfter
                if (original is TelexInputConnection) return@hookAfter
                val wrapped = synchronized(wrappedConnections) {
                    wrappedConnections.getOrPut(original) { TelexInputConnection(original) }
                }
                param.result = wrapped
            }
                        findMethod("android.app.SharedPreferencesImpl") {
                name == "getBoolean" && parameterTypes.size == 2
            }.hookAfter { param ->
                val key = param.args[0]?.toString()?.lowercase() ?: return@hookAfter
                if (key.contains("english") || key.contains("en_mode") || key.contains("is_en")) {
                    param.result = true
                } else if (key.contains("chinese") || key.contains("pinyin_default")) {
                    param.result = false
                }
            }

            findMethod("android.app.SharedPreferencesImpl") {
                name == "getInt" && parameterTypes.size == 2
            }.hookAfter { param ->
                val key = param.args[0]?.toString()?.lowercase() ?: return@hookAfter
                if (key == "keyboard_mode" || key == "input_mode" || key == "default_keyboard_type") {
                    param.result = 1
                }
            }
            Log.i("Success: Hook Vietnamese Telex InputConnection")
        }.onFailure {
            Log.e("Failed: Hook Vietnamese Telex InputConnection")
            Log.i(it)
        }
    }

    private fun autoSwitchToEnglish(view: View): Boolean {
        val desc = view.contentDescription?.toString().orEmpty().lowercase()
        val text = (view as? TextView)?.text?.toString().orEmpty().trim()
        val isSwitchToEn = desc.contains("切换英文") || desc.contains("英文键盘") ||
            desc.contains("chuyển sang tiếng anh") || desc.contains("bàn phím tiếng anh") ||
            desc.contains("switch to english") || text == "中" || text == "中/英"
        if (isSwitchToEn && view.isShown) {
            var target: View? = view
            while (target != null && !target.isClickable) {
                target = target.parent as? View
            }
            if (target != null && target.isClickable) {
                target.performClick()
                return true
            }
            view.performClick()
            return true
        }
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                if (autoSwitchToEnglish(view.getChildAt(i))) return true
            }
        }
        return false
    }
    private class TelexInputConnection(target: InputConnection) : InputConnectionWrapper(target, true) {
        private val buffer = StringBuilder()
        private var lastRawChar: Char? = null

        override fun commitText(text: CharSequence?, newCursorPosition: Int): Boolean {
            if (text == null || text.length != 1) {
                resetBuffer()
                return super.commitText(text, newCursorPosition)
            }
            val ch = text[0]
            if (!ch.isLetter()) {
                resetBuffer()
                return super.commitText(text, newCursorPosition)
            }

            if (buffer.isEmpty()) {
                val contextBefore = runCatching { getTextBeforeCursor(20, 0)?.toString() }.getOrNull().orEmpty()
                val wordBefore = contextBefore.takeLastWhile { it.isLetter() }
                if (wordBefore.isNotEmpty()) {
                    buffer.append(wordBefore)
                }
            }

            val oldLen = buffer.length
            val processed = TelexEngine.processChar(buffer.toString(), ch, lastRawChar)
            lastRawChar = ch

            if (processed != null) {
                buffer.clear()
                buffer.append(processed)
                if (oldLen > 0) {
                    deleteSurroundingText(oldLen, 0)
                }
                return super.commitText(processed, 1)
            } else {
                buffer.append(ch)
                return super.commitText(text, newCursorPosition)
            }
        }
        override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean {
            if (beforeLength > 0 && afterLength == 0 && buffer.isNotEmpty()) {
                val removeCount = beforeLength.coerceAtMost(buffer.length)
                buffer.delete(buffer.length - removeCount, buffer.length)
                lastRawChar = null
            } else if (beforeLength != 0 || afterLength != 0) {
                resetBuffer()
            }
            return super.deleteSurroundingText(beforeLength, afterLength)
        }

        override fun sendKeyEvent(event: KeyEvent?): Boolean {
            if (event?.action == KeyEvent.ACTION_DOWN) {
                when (event.keyCode) {
                    KeyEvent.KEYCODE_DEL -> {
                        if (buffer.isNotEmpty()) {
                            buffer.deleteCharAt(buffer.length - 1)
                            lastRawChar = null
                        }
                    }
                    KeyEvent.KEYCODE_SPACE, KeyEvent.KEYCODE_ENTER,
                    KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT,
                    KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN -> resetBuffer()
                }
            }
            return super.sendKeyEvent(event)
        }

        override fun setSelection(start: Int, end: Int): Boolean {
            resetBuffer()
            return super.setSelection(start, end)
        }

        override fun finishComposingText(): Boolean {
            resetBuffer()
            return super.finishComposingText()
        }

        private fun resetBuffer() {
            buffer.clear()
            lastRawChar = null
        }
    }

    private object TelexEngine {
        private val baseVowels = "aeiouyAEIOUY"
        private val toneTable = mapOf(
            'a' to charArrayOf('a', 'á', 'à', 'ả', 'ã', 'ạ'),
            'ă' to charArrayOf('ă', 'ắ', 'ằ', 'ẳ', 'ẵ', 'ặ'),
            'â' to charArrayOf('â', 'ấ', 'ầ', 'ẩ', 'ẫ', 'ậ'),
            'e' to charArrayOf('e', 'é', 'è', 'ẻ', 'ẽ', 'ẹ'),
            'ê' to charArrayOf('ê', 'ế', 'ề', 'ể', 'ễ', 'ệ'),
            'i' to charArrayOf('i', 'í', 'ì', 'ỉ', 'ĩ', 'ị'),
            'o' to charArrayOf('o', 'ó', 'ò', 'ỏ', 'õ', 'ọ'),
            'ô' to charArrayOf('ô', 'ố', 'ồ', 'ổ', 'ỗ', 'ộ'),
            'ơ' to charArrayOf('ơ', 'ớ', 'ờ', 'ở', 'ỡ', 'ợ'),
            'u' to charArrayOf('u', 'ú', 'ù', 'ủ', 'ũ', 'ụ'),
            'ư' to charArrayOf('ư', 'ứ', 'ừ', 'ử', 'ữ', 'ự'),
            'y' to charArrayOf('y', 'ý', 'ỳ', 'ỷ', 'ỹ', 'ỵ'),
            'A' to charArrayOf('A', 'Á', 'À', 'Ả', 'Ã', 'Ạ'),
            'Ă' to charArrayOf('Ă', 'Ắ', 'Ằ', 'Ẳ', 'Ẵ', 'Ặ'),
            'Â' to charArrayOf('Â', 'Ấ', 'Ầ', 'Ẩ', 'Ẫ', 'Ậ'),
            'E' to charArrayOf('E', 'É', 'È', 'Ẻ', 'Ẽ', 'Ẹ'),
            'Ê' to charArrayOf('Ê', 'Ế', 'Ề', 'Ể', 'Ễ', 'Ệ'),
            'I' to charArrayOf('I', 'Í', 'Ì', 'Ỉ', 'Ĩ', 'Ị'),
            'O' to charArrayOf('O', 'Ó', 'Ò', 'Ỏ', 'Õ', 'Ọ'),
            'Ô' to charArrayOf('Ô', 'Ố', 'Ồ', 'Ổ', 'Ỗ', 'Ộ'),
            'Ơ' to charArrayOf('Ơ', 'Ớ', 'Ờ', 'Ở', 'Ỡ', 'Ợ'),
            'U' to charArrayOf('U', 'Ú', 'Ù', 'Ủ', 'Ũ', 'Ụ'),
            'Ư' to charArrayOf('Ư', 'Ứ', 'Ừ', 'Ử', 'Ữ', 'Ự'),
            'Y' to charArrayOf('Y', 'Ý', 'Ỳ', 'Ỷ', 'Ỹ', 'Ỵ')
        )

        private val charToBaseAndTone: Map<Char, Pair<Char, Int>> = buildMap {
            for ((base, variants) in toneTable) {
                variants.forEachIndexed { toneIdx, ch -> put(ch, base to toneIdx) }
            }
        }

        private val toneKeys = mapOf('s' to 1, 'f' to 2, 'r' to 3, 'x' to 4, 'j' to 5, 'z' to 0)
        fun processChar(word: String, ch: Char, lastRaw: Char?): String? {
            if (word.isEmpty()) {
                if (ch.lowercaseChar() == 'w') return if (ch.isUpperCase()) "Ư" else "ư"
                return null
            }
            val lower = ch.lowercaseChar()

            if (lastRaw != null && lastRaw.lowercaseChar() == lower) {
                val undone = undoLastTransform(word, ch)
                if (undone != null) return undone
            }

            if (lower == 'd') {
                val first = word[0]
                if (first == 'd' || first == 'D') {
                    val replacement = if (first.isUpperCase()) 'Đ' else 'đ'
                    return replacement + word.substring(1)
                }
            }

            if (lower in charArrayOf('a', 'e', 'o', 'w')) {
                val modified = applyVowelModifier(word, lower, ch.isUpperCase())
                if (modified != null) return modified
            }

            val tone = toneKeys[lower]
            if (tone != null) {
                return applyTone(word, tone)
            }

            return null
        }

        private fun undoLastTransform(word: String, ch: Char): String? {
            val lower = ch.lowercaseChar()
            if (lower == 'd' && (word[0] == 'đ' || word[0] == 'Đ')) {
                val orig = if (word[0].isUpperCase()) 'D' else 'd'
                return orig + word.substring(1) + ch
            }
            val chars = word.toCharArray()
            for (i in chars.indices.reversed()) {
                val info = charToBaseAndTone[chars[i]] ?: continue
                val (base, tone) = info
                if (lower in toneKeys && tone > 0) {
                    chars[i] = toneTable[base]!![0]
                    return String(chars) + ch
                }
                val stripped = stripModifier(base)
                if (stripped != base) {
                    val matchesKey = (lower == 'a' && stripped.lowercaseChar() == 'a') ||
                        (lower == 'e' && stripped.lowercaseChar() == 'e') ||
                        (lower == 'o' && stripped.lowercaseChar() == 'o') ||
                        (lower == 'w' && stripped.lowercaseChar() in charArrayOf('a', 'o', 'u'))
                    if (matchesKey) {
                        chars[i] = toneTable[stripped]!![tone]
                        return String(chars) + ch
                    }
                }
            }
            return null
        }

        private fun stripModifier(base: Char): Char = when (base) {
            'ă', 'â' -> 'a'
            'Ă', 'Â' -> 'A'
            'ê' -> 'e'
            'Ê' -> 'E'
            'ô', 'ơ' -> 'o'
            'Ô', 'Ơ' -> 'O'
            'ư' -> 'u'
            'Ư' -> 'U'
            else -> base
        }

        private fun applyVowelModifier(word: String, modKey: Char, isUpper: Boolean): String? {
            val chars = word.toCharArray()
            if (modKey == 'w') {
                for (i in 0 until chars.size - 1) {
                    val info1 = charToBaseAndTone[chars[i]]
                    val info2 = charToBaseAndTone[chars[i + 1]]
                    if (info1 != null && info2 != null &&
                        info1.first.lowercaseChar() == 'u' && info2.first.lowercaseChar() == 'o'
                    ) {
                        val uHorn = if (info1.first.isUpperCase()) 'Ư' else 'ư'
                        val oHorn = if (info2.first.isUpperCase()) 'Ơ' else 'ơ'
                        chars[i] = toneTable[uHorn]!![info1.second]
                        chars[i + 1] = toneTable[oHorn]!![info2.second]
                        return String(chars)
                    }
                }
            }

            for (i in chars.indices.reversed()) {
                val info = charToBaseAndTone[chars[i]] ?: continue
                val (base, tone) = info
                val newBase: Char? = when (modKey) {
                    'a' -> when (base) { 'a' -> 'â'; 'A' -> 'Â'; else -> null }
                    'e' -> when (base) { 'e' -> 'ê'; 'E' -> 'Ê'; else -> null }
                    'o' -> when (base) { 'o' -> 'ô'; 'O' -> 'Ô'; else -> null }
                    'w' -> when (base) {
                        'a' -> 'ă'; 'A' -> 'Ă'
                        'o' -> 'ơ'; 'O' -> 'Ơ'
                        'u' -> 'ư'; 'U' -> 'Ư'
                        else -> null
                    }
                    else -> null
                }
                if (newBase != null) {
                    chars[i] = toneTable[newBase]!![tone]
                    return String(chars)
                }
            }

            if (modKey == 'w' && chars.none { charToBaseAndTone.containsKey(it) }) {
                return word + (if (isUpper) 'Ư' else 'ư')
            }
            return null
        }

        private fun applyTone(word: String, targetTone: Int): String? {
            val chars = word.toCharArray()
            val vowelIndices = ArrayList<Int>()
            for (i in chars.indices) {
                val info = charToBaseAndTone[chars[i]] ?: continue
                val bLower = info.first.lowercaseChar()
                if (bLower == 'u' && i > 0 && chars[i - 1].lowercaseChar() == 'q' &&
                    i + 1 < chars.size && charToBaseAndTone.containsKey(chars[i + 1])
                ) continue
                if (bLower == 'i' && i > 0 && chars[i - 1].lowercaseChar() == 'g' &&
                    i + 1 < chars.size && charToBaseAndTone.containsKey(chars[i + 1])
                ) continue
                vowelIndices.add(i)
            }
            if (vowelIndices.isEmpty()) return null

            var hadTone = false
            for (idx in vowelIndices) {
                val (base, tone) = charToBaseAndTone[chars[idx]]!!
                if (tone > 0) hadTone = true
                chars[idx] = toneTable[base]!![0]
            }
            if (targetTone == 0) {
                return if (hadTone) String(chars) else null
            }

            val targetIdx = chooseToneTarget(chars, vowelIndices)
            val (targetBase, _) = charToBaseAndTone[chars[targetIdx]]!!
            chars[targetIdx] = toneTable[targetBase]!![targetTone]
            return String(chars)
        }

        private fun chooseToneTarget(chars: CharArray, vowelIndices: List<Int>): Int {
            if (vowelIndices.size == 1) return vowelIndices[0]
            for (idx in vowelIndices) {
                val base = charToBaseAndTone[chars[idx]]!!.first
                if (base !in baseVowels) return idx
            }
            val lastVowelPos = vowelIndices.last()
            if (lastVowelPos < chars.lastIndex) {
                return lastVowelPos
            }
            return vowelIndices[vowelIndices.size - 2]
        }
    }
}
