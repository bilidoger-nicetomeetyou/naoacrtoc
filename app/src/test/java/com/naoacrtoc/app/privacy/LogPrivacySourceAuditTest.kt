package com.naoacrtoc.app.privacy

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 静态隐私回归锁（BO-062）：
 * - 生产源码日志调用不得拼入原始转写/回复/TTS 句子/试听文本/预览文本；
 * - 日志调用不得读取 `.message` 或传入原始 Throwable；
 * - 离线崩溃报告指南存在、含脱敏与本地采集要点，且贡献/排障文档链接到它。
 */
class LogPrivacySourceAuditTest {

    private val repoRoot: File = locateRepoRoot()

    private val rawInterpolations = listOf(
        Regex("""\$(?:text|sentence|answer|finalAnswer|heard|say|phrase|input|out|r|q)\b"""),
        Regex(
            """\$\{(?:text|sentence|answer|finalAnswer|heard|say|phrase|input|out|r|q|sb|injected\.text|forcedUserText)\}""",
        ),
        Regex("""\$\{(?:injected\.text|forcedUserText)\}"""),
        Regex("""\$\{?(?:f|wav|dir|root|inject|file|path|outDir)\b(?!\.)"""),
    )

    private val absolutePathMarkers = listOf(
        ".absolutePath",
        ".canonicalPath",
        "ModelPaths.root(",
        "filesDir",
    )

    private val rawMarkers = listOf(
        "预览=",
        "答案全文",
        "听到: [\$",
        "回答: [\$",
        "识别: [\$",
        "输入: [\$",
        "输出: [\$",
        "将播放: [\$",
        "期望内容: [\$",
        "文本=[\$",
        "→ 「\$",
        "→ ASR[\$",
        "说=[\$",
        "听=[\$",
        "| [\$text]",
    )

    @Test
    fun `main source log calls never embed user text or raw throwables`() {
        val violations = mutableListOf<String>()
        for (relative in listOf("app/src/main/java", "core/src/main/java")) {
            val root = File(repoRoot, relative)
            assertTrue("missing source dir $root", root.isDirectory)
            root.walkTopDown()
                .filter { it.isFile && it.extension == "kt" }
                .forEach { file ->
                    val source = file.readText()
                    for ((line, call) in logCalls(source)) {
                        val where = "${file.relativeTo(repoRoot)}:$line"
                        if (call.contains(Regex("""\.message\b"""))) {
                            violations += "$where contains .message: ${oneLine(call)}"
                        }
                        if (call.contains("take(")) {
                            violations += "$where embeds a text preview: ${oneLine(call)}"
                        }
                        if (rawMarkers.any { call.contains(it) }) {
                            violations += "$where uses a raw text marker: ${oneLine(call)}"
                        }
                        if (rawInterpolations.any { it.containsMatchIn(call) }) {
                            violations += "$where interpolates raw text: ${oneLine(call)}"
                        }
                        if (absolutePathMarkers.any { call.contains(it) }) {
                            violations += "$where embeds an absolute path: ${oneLine(call)}"
                        }
                        if (Regex(""",\s*(?:e|it|t)\s*\)\s*$""").containsMatchIn(call)) {
                            violations += "$where passes a raw Throwable: ${oneLine(call)}"
                        }
                    }
                }
        }
        assertTrue("privacy log violations:\n" + violations.joinToString("\n"), violations.isEmpty())
    }

    @Test
    fun `native log calls never forward model paths or raw llama log text`() {
        val native = File(repoRoot, "llamacpp/src/main/cpp/llamacpp_jni.cpp")
        assertTrue("llamacpp_jni.cpp missing", native.isFile)
        val source = native.readText()
        assertFalse(source.contains("\"[%s] %s\", level"))
        assertFalse(source.contains("加载模型: %s"))
        assertFalse(source.contains("\"threadpool new=%p"))
        assertTrue(source.contains("log_len=%zu"))
        assertTrue(source.contains("text ? std::strlen(text) : 0"))
        assertTrue(source.contains("加载模型: n_ctx=%d threads=%d"))
        for ((line, call) in logMacroCalls(source)) {
            val where = "llamacpp/src/main/cpp/llamacpp_jni.cpp:$line"
            for (raw in listOf("path", "prompt", "\", text", ", text")) {
                assertFalse("$where logs raw native text/path: $call", call.contains(raw))
            }
        }
    }

    private fun logMacroCalls(source: String): List<Pair<Int, String>> {
        val clean = stripComments(source)
        val start = Regex("""\b(?:LOGI|LOGE)\s*\(\s*"[^"]*\"""")
        return start.findAll(clean).map { m ->
            var depth = 0
            var inString = false
            var escaped = false
            var i = m.range.first + m.value.indexOf('(')
            var end = -1
            while (i < clean.length) {
                val ch = clean[i]
                if (inString) {
                    if (escaped) escaped = false
                    else if (ch == '\\') escaped = true
                    else if (ch == '"') inString = false
                } else when (ch) {
                    '"' -> inString = true
                    '(' -> depth++
                    ')' -> {
                        depth--
                        if (depth == 0) {
                            end = i + 1
                            break
                        }
                    }
                }
                i++
            }
            val line = clean.substring(0, m.range.first).count { it == '\n' } + 1
            line to (if (end > 0) clean.substring(m.range.first, end) else m.value)
        }.toList()
    }

    @Test
    fun `app log wrapper never forwards a raw throwable`() {
        val appLog = File(repoRoot, "core/src/main/java/com/naoacrtoc/core/util/AppLog.kt")
        assertTrue(appLog.isFile)
        val source = appLog.readText()
        assertFalse(source.contains("Log.e(PREFIX, \"[\$tag] \$msg\", t)"))
        assertTrue(source.contains("LogPrivacy.errorCode(t)"))
        assertFalse(source.contains("t.message"))
        assertFalse(source.contains("t.toString"))
    }

    @Test
    fun `crash reporting guide is linked and documents offline privacy boundaries`() {
        val guide = File(repoRoot, "docs/crash-reporting.md")
        assertTrue("docs/crash-reporting.md missing", guide.isFile)
        val text = guide.readText().replace(Regex("\\s+"), " ")
        for (required in listOf(
            "no third-party crash reporting SDK",
            "no telemetry",
            "no automatic crash upload",
            "adb logcat",
            "Redaction checklist",
            "audio",
            "transcripts",
            "prompts",
            "keys",
            "absolute",
            "App version",
            "Device model",
            "Variant",
            "ABI",
            "Minimal steps",
            "Privacy checklist",
            "READ_LOGS",
        )) {
            assertTrue("crash guide missing '$required'", text.contains(required))
        }

        val contributing = File(repoRoot, "CONTRIBUTING.md").readText()
        assertTrue(contributing.contains("docs/crash-reporting.md"))

        val troubleshooting = File(repoRoot, "docs/TROUBLESHOOTING.md").readText()
        assertTrue(troubleshooting.contains("crash-reporting.md"))
    }

    private fun oneLine(call: String): String = call.replace(Regex("\\s+"), " ").take(260)

    /** Extract top-level log calls after stripping Kotlin comments; strings stay intact. */
    private fun logCalls(source: String): List<Pair<Int, String>> {
        val code = stripComments(source)
        val callStart = Regex("""\b(?:AppLog|Log)\.(?:v|d|i|w|e|wtf)\s*\(""")
        return callStart.findAll(code).mapNotNull { match ->
            val open = code.indexOf('(', match.range.first)
            if (open < 0) return@mapNotNull null
            var depth = 0
            var i = open
            var inString = false
            var inRawString = false
            var inChar = false
            var escaped = false
            var end = -1
            while (i < code.length) {
                if (inRawString) {
                    if (code.startsWith("\"\"\"", i)) {
                        inRawString = false
                        i += 3
                    } else {
                        i++
                    }
                    continue
                }
                val ch = code[i]
                if (inString) {
                    if (escaped) escaped = false
                    else if (ch == '\\') escaped = true
                    else if (ch == '"') inString = false
                    i++
                    continue
                }
                if (inChar) {
                    if (escaped) escaped = false
                    else if (ch == '\\') escaped = true
                    else if (ch == '\'') inChar = false
                    i++
                    continue
                }
                when {
                    code.startsWith("\"\"\"", i) -> {
                        inRawString = true
                        i += 3
                    }
                    ch == '"' -> {
                        inString = true
                        i++
                    }
                    ch == '\'' -> {
                        inChar = true
                        i++
                    }
                    ch == '(' -> {
                        depth++
                        i++
                    }
                    ch == ')' -> {
                        depth--
                        i++
                        if (depth == 0) {
                            end = i
                            break
                        }
                    }
                    else -> i++
                }
            }
            if (end < 0) return@mapNotNull null
            val line = code.substring(0, match.range.first).count { it == '\n' } + 1
            line to code.substring(match.range.first, end)
        }.toList()
    }

    private fun stripComments(source: String): String {
        val out = StringBuilder(source.length)
        var i = 0
        var inLine = false
        var blockDepth = 0
        var inString = false
        var inRawString = false
        var inChar = false
        var escaped = false
        while (i < source.length) {
            val ch = source[i]
            val next = source.getOrNull(i + 1)
            if (inLine) {
                if (ch == '\n') {
                    inLine = false
                    out.append(ch)
                } else {
                    out.append(' ')
                }
                i++
                continue
            }
            if (blockDepth > 0) {
                if (ch == '/' && next == '*') {
                    blockDepth++
                    out.append("  ")
                    i += 2
                } else if (ch == '*' && next == '/') {
                    blockDepth--
                    out.append("  ")
                    i += 2
                } else {
                    out.append(if (ch == '\n') ch else ' ')
                    i++
                }
                continue
            }
            if (inRawString) {
                if (source.startsWith("\"\"\"", i)) {
                    inRawString = false
                    out.append("\"\"\"")
                    i += 3
                } else {
                    out.append(ch)
                    i++
                }
                continue
            }
            if (inString) {
                out.append(ch)
                if (escaped) escaped = false
                else if (ch == '\\') escaped = true
                else if (ch == '"') inString = false
                i++
                continue
            }
            if (inChar) {
                out.append(ch)
                if (escaped) escaped = false
                else if (ch == '\\') escaped = true
                else if (ch == '\'') inChar = false
                i++
                continue
            }
            when {
                ch == '/' && next == '/' -> {
                    inLine = true
                    out.append("  ")
                    i += 2
                }
                ch == '/' && next == '*' -> {
                    blockDepth = 1
                    out.append("  ")
                    i += 2
                }
                source.startsWith("\"\"\"", i) -> {
                    inRawString = true
                    out.append("\"\"\"")
                    i += 3
                }
                ch == '"' -> {
                    inString = true
                    out.append(ch)
                    i++
                }
                ch == '\'' -> {
                    inChar = true
                    out.append(ch)
                    i++
                }
                else -> {
                    out.append(ch)
                    i++
                }
            }
        }
        return out.toString()
    }

    private fun locateRepoRoot(): File {
        var dir: File? = File(".").absoluteFile
        repeat(5) {
            val candidate = dir ?: return@repeat
            if (File(candidate, "settings.gradle.kts").isFile &&
                File(candidate, "app/src/main/java").isDirectory &&
                File(candidate, "core/src/main/java").isDirectory
            ) {
                return candidate
            }
            dir = candidate.parentFile
        }
        error("cannot locate repo root from ${File(".").absolutePath}")
    }
}
