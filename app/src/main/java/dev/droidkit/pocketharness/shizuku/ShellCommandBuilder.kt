package dev.droidkit.pocketharness.shizuku

import dev.droidkit.pocketharness.core.SettingNamespace

object ShellCommandBuilder {
    private val packageNameRegex = Regex("^[a-zA-Z0-9._]+$")
    private val activityNameRegex = Regex("^[a-zA-Z0-9._/$]+$")
    private val settingKeyRegex = Regex("^[a-zA-Z0-9._-]+$")
    private val keyTokenRegex = Regex("^[A-Za-z0-9_]+$")

    private val displayHashHeaderRegex = Regex("^\\s*Display\\s+#\\s*(\\d+)\\b")
    private val windowDisplayHeaderRegex = Regex("^\\s*Display:\\s*mDisplayId=(\\d+)\\b")
    private val resumedLineRegex = Regex("\\b(?:mResumedActivity|topResumedActivity|ResumedActivity)\\b\\s*[:=]")
    private val exactResumedActivityLineRegex = Regex("\\bResumedActivity\\b\\s*[:=]")
    private val topResumedActivityLineRegex = Regex("\\btopResumedActivity\\b\\s*[:=]")
    private val mResumedActivityLineRegex = Regex("\\bmResumedActivity\\b\\s*[:=]")
    private val focusedLineRegex = Regex("\\b(?:mCurrentFocus|mFocusedApp|mFocusedActivity)\\b\\s*[:=]")
    // Android's ICU regex engine rejects an unescaped '}' that java.util.regex accepts; that made this
    // object's static initializer throw on device only. Keep braces escaped in every pattern.
    private val componentPackageRegex = Regex("\\b(?:u\\d+\\s+)?([A-Za-z0-9_]+(?:\\.[A-Za-z0-9_]+)*)/[^\\s\\}\\]]+")
    private val explicitRecordDisplayRegex = Regex("\\s+d(\\d+)(?:\\s|\\}|\\]|\\)|$)")

    private val keyNameMap = mapOf(
        "HOME" to "KEYCODE_HOME",
        "BACK" to "KEYCODE_BACK",
        "ENTER" to "KEYCODE_ENTER",
        "RECENTS" to "KEYCODE_APP_SWITCH",
        "APP_SWITCH" to "KEYCODE_APP_SWITCH",
        "VOLUME_UP" to "KEYCODE_VOLUME_UP",
        "VOLUME_DOWN" to "KEYCODE_VOLUME_DOWN",
        "POWER" to "KEYCODE_POWER",
        "TAB" to "KEYCODE_TAB",
        "DEL" to "KEYCODE_DEL",
        "ESCAPE" to "KEYCODE_ESCAPE",
        "SEARCH" to "KEYCODE_SEARCH",
        "DPAD_UP" to "KEYCODE_DPAD_UP",
        "DPAD_DOWN" to "KEYCODE_DPAD_DOWN",
        "DPAD_LEFT" to "KEYCODE_DPAD_LEFT",
        "DPAD_RIGHT" to "KEYCODE_DPAD_RIGHT",
        "DPAD_CENTER" to "KEYCODE_DPAD_CENTER"
    )

    fun shellQuote(value: String): String {
        require(!value.contains('\u0000')) { "Shell arguments must not contain NUL bytes" }
        if (value.isEmpty()) return "''"
        return "'" + value.replace("'", "'\\''") + "'"
    }

    fun tap(x: Int, y: Int, displayId: Int = 0): String =
        inputCommand("tap $x $y", displayId)

    fun longPress(x: Int, y: Int, durationMs: Long = 800L, displayId: Int = 0): String {
        require(durationMs >= 0L) { "durationMs must be non-negative" }
        return inputCommand("swipe $x $y $x $y $durationMs", displayId)
    }

    fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long = 300L, displayId: Int = 0): String {
        require(durationMs >= 0L) { "durationMs must be non-negative" }
        return inputCommand("swipe $x1 $y1 $x2 $y2 $durationMs", displayId)
    }

    fun typeText(text: String, displayId: Int = 0): String {
        validateDisplayId(displayId)
        require(!text.contains('\u0000')) { "input text must not contain NUL bytes" }
        require(text.none { it != '\n' && it != '\r' && it.isISOControl() }) {
            "input text must not contain control characters other than newline"
        }
        if (text.isEmpty()) return inputCommand("text ${shellQuote(text)}", displayId)

        val normalized = text.replace("\r\n", "\n").replace('\r', '\n')
        val commands = mutableListOf<String>()
        val currentText = StringBuilder()

        fun flushText() {
            if (currentText.isNotEmpty()) {
                val rawText = currentText.toString()
                currentText.clear()
                splitLiteralPercentSequences(rawText).forEach { segment ->
                    val inputText = segment.replace(" ", "%s")
                    commands += inputCommand("text ${shellQuote(inputText)}", displayId)
                }
            }
        }

        for (char in normalized) {
            if (char == '\n') {
                flushText()
                commands += pressKey("ENTER", displayId)
            } else {
                currentText.append(char)
            }
        }
        flushText()

        return if (commands.isEmpty()) {
            inputCommand("text ''", displayId)
        } else {
            commands.joinToString(" && ")
        }
    }

    fun pressKey(keyCodeOrName: String, displayId: Int = 0): String {
        validateDisplayId(displayId)
        require(keyTokenRegex.matches(keyCodeOrName)) { "Invalid key code or key name" }
        val normalized = keyCodeOrName.uppercase()
        val keyToken = if (normalized.all(Char::isDigit)) {
            normalized
        } else {
            keyNameMap[normalized] ?: normalized
        }
        return inputCommand("keyevent $keyToken", displayId)
    }

    fun resolveActivityComponent(packageName: String, activityName: String): String {
        require(packageNameRegex.matches(packageName)) { "Invalid package name" }
        require(activityNameRegex.matches(activityName)) { "Invalid activity name" }
        if (activityName.contains('/')) {
            val componentPackage = activityName.substringBefore('/')
            val className = activityName.substringAfter('/', missingDelimiterValue = "")
            require(className.isNotBlank() && !className.contains('/')) { "Invalid activity component" }
            require(componentPackage == packageName) {
                "Activity component package must match the vetted packageName"
            }
            return "$componentPackage/$className"
        }
        return when {
            activityName.startsWith(".") || activityName.contains('.') -> "$packageName/$activityName"
            else -> "$packageName/.$activityName"
        }
    }

    fun openApp(packageName: String, displayId: Int = 0, activityName: String? = null): String {
        validateDisplayId(displayId)
        require(packageNameRegex.matches(packageName)) { "Invalid package name" }
        if (activityName != null) {
            val component = resolveActivityComponent(packageName, activityName)
            val displayArg = if (displayId > 0) " --display $displayId" else ""
            return "am start$displayArg -n ${shellToken(component)}"
        }

        if (displayId == 0) {
            return "monkey -p $packageName -c android.intent.category.LAUNCHER 1"
        }

        return "component=\$(cmd package resolve-activity --brief $packageName | tail -n 1)" +
            " && test -n \"\$component\"" +
            " && am start --display $displayId -n \"\$component\""
    }

    fun createAlarm(hour: Int, minute: Int, label: String): String {
        require(hour in 0..23) { "hour must be in 0..23" }
        require(minute in 0..59) { "minute must be in 0..59" }
        require(!label.contains('\u0000')) { "alarm label must not contain NUL bytes" }
        return "am start -W -a android.intent.action.SET_ALARM" +
            " --ei android.intent.extra.alarm.HOUR $hour" +
            " --ei android.intent.extra.alarm.MINUTES $minute" +
            " --es android.intent.extra.alarm.MESSAGE ${shellQuote(label)}" +
            " --ez android.intent.extra.alarm.SKIP_UI true"
    }

    fun getSetting(namespace: SettingNamespace, key: String): String {
        validateSettingKey(key)
        return "settings get ${namespace.cliName()} $key"
    }

    fun getSetting(namespace: String, key: String): String =
        getSetting(SettingNamespace.fromString(namespace), key)

    fun setSetting(namespace: SettingNamespace, key: String, value: String): String {
        validateSettingKey(key)
        return "settings put ${namespace.cliName()} $key ${shellQuote(value)}"
    }

    fun setSetting(namespace: String, key: String, value: String): String =
        setSetting(SettingNamespace.fromString(namespace), key, value)

    fun screencap(displayId: Int = 0): String {
        validateDisplayId(displayId)
        return if (displayId > 0) "screencap -d $displayId -p" else "screencap -p"
    }

    fun parseTopPackage(dumpsysOutput: String, displayId: Int = 0): String? {
        validateDisplayId(displayId)
        if (dumpsysOutput.isBlank()) return null

        val perDisplay = mutableMapOf<Int, DisplayCandidates>()
        val globalCandidates = DisplayCandidates()
        var currentDisplayId: Int? = null
        var sawDisplayHeader = false
        var sawExplicitRecordDisplay = false

        dumpsysOutput.lineSequence().forEach { line ->
            val headerDisplayId = parseDisplayHeader(line)
            if (headerDisplayId != null) {
                sawDisplayHeader = true
                currentDisplayId = headerDisplayId
                perDisplay.getOrPut(headerDisplayId) { DisplayCandidates() }
                return@forEach
            }

            if (currentDisplayId != null &&
                (line.startsWith("topResumedActivity=") || line.startsWith("ResumedActivity:"))
            ) {
                currentDisplayId = null
            }

            val isResumed = resumedLineRegex.containsMatchIn(line)
            val isFocused = focusedLineRegex.containsMatchIn(line)
            if (!isResumed && !isFocused) return@forEach

            val packageName = extractComponentPackage(line) ?: return@forEach
            val explicitRecordDisplayId = explicitRecordDisplayRegex.find(line)
                ?.groupValues
                ?.get(1)
                ?.toIntOrNull()
            if (explicitRecordDisplayId != null) sawExplicitRecordDisplay = true

            val candidates = (explicitRecordDisplayId ?: currentDisplayId)?.let { displayIdForLine ->
                perDisplay.getOrPut(displayIdForLine) { DisplayCandidates() }
            } ?: globalCandidates

            if (isResumed) {
                when {
                    exactResumedActivityLineRegex.containsMatchIn(line) ->
                        if (candidates.exactResumedPackage == null) candidates.exactResumedPackage = packageName
                    topResumedActivityLineRegex.containsMatchIn(line) ->
                        if (candidates.topResumedPackage == null) candidates.topResumedPackage = packageName
                    mResumedActivityLineRegex.containsMatchIn(line) ->
                        if (candidates.mResumedPackage == null) candidates.mResumedPackage = packageName
                }
            } else if (candidates.focusedPackage == null) {
                candidates.focusedPackage = packageName
            }
        }

        if (!sawDisplayHeader && !sawExplicitRecordDisplay) return globalCandidates.bestPackage()
        val displayCandidates = perDisplay[displayId]?.bestPackage()
        if (displayCandidates != null) return displayCandidates
        return if (displayId == 0) globalCandidates.bestPackage() else null
    }

    private fun inputCommand(action: String, displayId: Int): String {
        validateDisplayId(displayId)
        val displayArg = if (displayId > 0) " -d $displayId" else ""
        return "input$displayArg $action"
    }

    private fun splitLiteralPercentSequences(text: String): List<String> {
        val segments = mutableListOf<String>()
        var segmentStart = 0
        var index = 0
        while (index < text.length - 1) {
            if (text[index] == '%' && text[index + 1] == 's') {
                segments += text.substring(segmentStart, index + 1)
                segmentStart = index + 1
            }
            index++
        }
        segments += text.substring(segmentStart)
        return segments.filter { it.isNotEmpty() }
    }

    private fun validateDisplayId(displayId: Int) {
        require(displayId >= 0) { "displayId must be non-negative" }
    }

    private fun validateSettingKey(key: String) {
        require(settingKeyRegex.matches(key)) { "Invalid setting key" }
    }

    private fun shellToken(value: String): String =
        if (value.contains('$')) shellQuote(value) else value

    private fun parseDisplayHeader(line: String): Int? {
        displayHashHeaderRegex.find(line)?.let { return it.groupValues[1].toIntOrNull() }
        windowDisplayHeaderRegex.find(line)?.let { return it.groupValues[1].toIntOrNull() }
        return null
    }

    private fun extractComponentPackage(line: String): String? =
        componentPackageRegex.find(line)?.groupValues?.get(1)

    private class DisplayCandidates {
        var exactResumedPackage: String? = null
        var topResumedPackage: String? = null
        var mResumedPackage: String? = null
        var focusedPackage: String? = null

        fun bestPackage(): String? =
            exactResumedPackage ?: topResumedPackage ?: mResumedPackage ?: focusedPackage
    }
}
