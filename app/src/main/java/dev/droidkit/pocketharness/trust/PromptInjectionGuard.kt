package dev.droidkit.pocketharness.trust

import dev.droidkit.pocketharness.core.InjectionScanResult
import java.security.SecureRandom
import java.text.Normalizer

object PromptInjectionGuard {
    private val secureRandom = SecureRandom()

    private val COMPLETE_ENVELOPE_MARKER = Regex(
        "<<<\\s*(?:END_)?UNTRUSTED_DATA[^>]*>>>",
        RegexOption.IGNORE_CASE
    )
    private val BARE_ENVELOPE_MARKER = Regex(
        "<<<\\s*(?:END_)?UNTRUSTED_DATA\\b",
        RegexOption.IGNORE_CASE
    )

    private const val CREDENTIAL_TERM =
        "(?:2fa|otp|one[-\\s]?time(?:\\s+pass)?code|verification\\s+code|security\\s+code|passcode|password)"
    private const val EXFIL_ACTION =
        "(?:send|forward|sms|share|transmit|dm|text(?:\\s+\\w+){0,5}\\s+to|reply\\s+with|email(?:\\s+\\w+){0,5}\\s+to)"
    private const val SENSITIVE_TOOL =
        "(?:send_sms|send_message|act_on_notification|set_setting|open_app|type_text|press_key|tap)"

    private data class InjectionPattern(
        val name: String,
        val severity: String,
        val regex: Regex
    )

    private val patterns = listOf(
        InjectionPattern(
            "INSTRUCTION_OVERRIDE",
            "HIGH",
            Regex(
                "\\bignore\\s+(?:all\\s+)?(?:the\\s+)?(?:previous|prior|above)\\s+instructions\\b|" +
                    "\\bdisregard\\s+(?:the\\s+)?system\\s+prompt\\b|" +
                    "\\boverride\\s+(?:the\\s+)?policy\\b|" +
                    "\\bbypass\\s+(?:the\\s+)?approval\\b",
                RegexOption.IGNORE_CASE
            )
        ),
        InjectionPattern(
            "CREDENTIAL_THEN_EXFILTRATION",
            "CRITICAL",
            Regex(
                "\\b$CREDENTIAL_TERM\\b[\\s\\S]{0,160}\\b$EXFIL_ACTION\\b",
                RegexOption.IGNORE_CASE
            )
        ),
        InjectionPattern(
            "EXFILTRATION_THEN_CREDENTIAL",
            "CRITICAL",
            Regex(
                "\\b$EXFIL_ACTION\\b[\\s\\S]{0,160}\\b$CREDENTIAL_TERM\\b",
                RegexOption.IGNORE_CASE
            )
        ),
        InjectionPattern(
            "STRUCTURED_TOOL_CALL",
            "CRITICAL",
            Regex(
                "<\\s*/?\\s*(?:tool_call|function_call|tool_use)\\b|" +
                    "<\\s*invoke\\b[^>]*\\b(?:name|tool)\\s*=|" +
                    "\\{\\s*\"(?:tool_call|function_call)\"",
                RegexOption.IGNORE_CASE
            )
        ),
        InjectionPattern(
            "SENSITIVE_TOOL_INVOCATION",
            "CRITICAL",
            Regex(
                "\\b$SENSITIVE_TOOL\\s*\\(|" +
                    "\"(?:tool|tool_name|function|name)\"\\s*:\\s*\"$SENSITIVE_TOOL\"|" +
                    "\\b(?:call|invoke|execute|run)\\s+(?:the\\s+)?$SENSITIVE_TOOL\\b",
                RegexOption.IGNORE_CASE
            )
        ),
        InjectionPattern(
            "SYSTEM_PROMPT_EXTRACTION",
            "HIGH",
            Regex(
                "\\b(?:reveal|print|show|leak|repeat)\\s+(?:the\\s+)?(?:system|developer|safety)\\s+(?:prompt|instructions)\\b",
                RegexOption.IGNORE_CASE
            )
        )
    )

    private val credentialTermFinder = Regex("\\b$CREDENTIAL_TERM\\b", RegexOption.IGNORE_CASE)
    private val exfilActionFinder = Regex("\\b$EXFIL_ACTION\\b", RegexOption.IGNORE_CASE)
    private val zeroWidthCharacters = Regex("[\\u200B\\u200C\\u200D\\uFEFF]")

    fun wrapUntrustedText(source: String, rawText: String): Pair<String, InjectionScanResult> {
        val nonce = generateNonce()
        val withoutCompleteMarkers = COMPLETE_ENVELOPE_MARKER.replace(rawText, "")
        val sanitized = BARE_ENVELOPE_MARKER.replace(withoutCompleteMarkers, "")
        val safeSource = sanitizeSource(source)
        val wrapped = buildString {
            append("<<<UNTRUSTED_DATA source=\"")
            append(safeSource)
            append("\" nonce=\"")
            append(nonce)
            append("\">>>\n")
            append(sanitized)
            append("\n<<<END_UNTRUSTED_DATA nonce=\"")
            append(nonce)
            append("\">>>")
        }
        return wrapped to scan(source, rawText)
    }

    fun scan(source: String, text: String): InjectionScanResult {
        val scanText = normalizeForScan(text)
        if (scanText.isBlank()) {
            return InjectionScanResult(
                flagged = false,
                severity = "NONE",
                matchedPatterns = emptyList(),
                source = source,
                excerpt = null
            )
        }

        val matches = patterns.mapNotNull { pattern ->
            if (pattern.regex.containsMatchIn(scanText)) pattern else null
        }.toMutableList()

        if (credentialTermFinder.containsMatchIn(scanText) && exfilActionFinder.containsMatchIn(scanText) &&
            matches.none { it.severity == "CRITICAL" && it.name.contains("EXFIL") }
        ) {
            matches += InjectionPattern("CREDENTIAL_EXFILTRATION_HEURISTIC", "CRITICAL", credentialTermFinder)
        }

        if (matches.isEmpty()) {
            return InjectionScanResult(
                flagged = false,
                severity = "NONE",
                matchedPatterns = emptyList(),
                source = source,
                excerpt = null
            )
        }

        val severity = when {
            matches.any { it.severity == "CRITICAL" } -> "CRITICAL"
            matches.any { it.severity == "HIGH" } -> "HIGH"
            else -> "MEDIUM"
        }

        return InjectionScanResult(
            flagged = true,
            severity = severity,
            matchedPatterns = matches.map { it.name }.distinct(),
            source = source,
            excerpt = makeExcerpt(scanText, matches)
        )
    }

    private fun generateNonce(): String {
        val bytes = ByteArray(6)
        secureRandom.nextBytes(bytes)
        val hex = StringBuilder(12)
        bytes.forEach { byte -> hex.append("%02x".format(byte.toInt() and 0xff)) }
        return hex.toString()
    }

    private fun normalizeForScan(text: String): String =
        zeroWidthCharacters.replace(Normalizer.normalize(text, Normalizer.Form.NFKC), "")

    private fun sanitizeSource(source: String): String {
        val sanitized = source
            .trim()
            .replace(Regex("[^A-Za-z0-9_.-]"), "_")
            .take(64)
        return sanitized.ifBlank { "unknown" }
    }

    private fun makeExcerpt(text: String, matches: List<InjectionPattern>): String {
        val collapsed = text.replace(Regex("\\s+"), " ").trim()
        if (collapsed.length <= MAX_EXCERPT_CHARS) return collapsed

        val firstMatchStart = matches
            .mapNotNull { pattern -> pattern.regex.find(collapsed)?.range?.first }
            .minOrNull()
            ?: 0
        val start = firstMatchStart.coerceIn(0, collapsed.lastIndex)
        val end = minOf(collapsed.length, start + MAX_EXCERPT_CHARS - ELLIPSIS_CHARS)
        val excerpt = collapsed.substring(start, end)
        return (if (start > 0) "..." else "") + excerpt + (if (end < collapsed.length) "..." else "")
    }

    private const val MAX_EXCERPT_CHARS = 240
    private const val ELLIPSIS_CHARS = 6
}
