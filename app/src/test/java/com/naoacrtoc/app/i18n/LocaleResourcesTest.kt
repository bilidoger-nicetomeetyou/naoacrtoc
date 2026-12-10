package com.naoacrtoc.app.i18n

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element

/**
 * 中英资源回归锁：[I18N]
 *
 * 只读 `app/src/main/res` 与清单，不依赖 Android 运行时。锁三件事：
 * 1. 两套资源键集一致、无重复键；
 * 2. 同一键的格式占位符一致（漏翻 `%1$s` 会崩溃或显示错位）；
 * 3. 默认资源保持英文，语言声明仍为 `en` + `zh-CN`，清单仍接入 localeConfig。
 */
class LocaleResourcesTest {

    private val resDir = locate("src/main/res")

    @Test
    fun `english and chinese resources use the same keys`() {
        val en = strings("values")
        val zh = strings("values-zh")

        assertEquals("translation key set drifted", en.keys.sorted(), zh.keys.sorted())
        assertTrue("english resources are empty", en.isNotEmpty())
    }

    @Test
    fun `format placeholders match per key`() {
        val en = strings("values")
        val zh = strings("values-zh")

        for (key in en.keys) {
            assertEquals(
                "format placeholders differ for $key",
                placeholders(en.getValue(key)),
                placeholders(zh.getValue(key)),
            )
        }
    }

    @Test
    fun `default resources are english`() {
        val en = strings("values")
        val cjk = Regex("[\\u4e00-\\u9fff]")

        val leaks = en.filterValues { cjk.containsMatchIn(it) }.keys
        assertTrue("default strings still contain Chinese: $leaks", leaks.isEmpty())
    }

    @Test
    fun `locale config declares english and simplified chinese`() {
        val doc = parse(resDir.resolve("xml/locales_config.xml"))
        val nodes = doc.getElementsByTagName("locale")
        val names = (0 until nodes.length).map {
            (nodes.item(it) as Element).getAttributeNS(ANDROID_NS, "name")
        }

        assertEquals(listOf("en", "zh-CN"), names)
    }

    @Test
    fun `manifest wires the locale config`() {
        val manifest = requireNotNull(resDir.parentFile).resolve("AndroidManifest.xml").readText()
        assertTrue(
            "AndroidManifest.xml must declare android:localeConfig",
            manifest.contains("android:localeConfig=\"@xml/locales_config\""),
        )
    }

    private fun strings(folder: String): Map<String, String> {
        val doc = parse(resDir.resolve("$folder/strings.xml"))
        val nodes = doc.getElementsByTagName("string")
        val values = LinkedHashMap<String, String>()
        for (i in 0 until nodes.length) {
            val element = nodes.item(i) as Element
            val name = element.getAttribute("name")
            assertTrue("duplicate string key: $name", values.put(name, element.textContent) == null)
        }
        return values
    }

    private fun placeholders(value: String): List<String> =
        Regex("""%(?:\d+\$)?(?:\.\d+)?[dfsu]""").findAll(value).map { it.value }.sorted().toList()

    private fun parse(file: File) =
        DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
            .newDocumentBuilder()
            .parse(file)

    private fun locate(relative: String): File {
        val candidates = listOf(
            File(relative),
            File("app/$relative"),
        )
        return candidates.firstOrNull { it.isDirectory }
            ?: error("cannot locate $relative (cwd=${File(".").absolutePath})")
    }

    private companion object {
        const val ANDROID_NS = "http://schemas.android.com/apk/res/android"
    }
}
