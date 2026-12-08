package com.exyvolt.app.ui

import com.exyvolt.app.core.CoreTextKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Keeps default English (`res/values/strings.xml`) and Brazilian Portuguese
 * (`res/values-pt-rBR/strings.xml`) resources strictly in sync: key parity,
 * format-specifier parity, XML escaping, and declared per-app locales.
 */
class StringsParityTest {

    private data class StringEntry(
        val name: String,
        val value: String,
        val translatable: Boolean
    )

    private val defaultFile = File("src/main/res/values/strings.xml")
    private val ptBrFile = File("src/main/res/values-pt-rBR/strings.xml")
    private val localesFile = File("src/main/res/xml/locales_config.xml")

    private fun parseStrings(file: File): List<StringEntry> {
        assertTrue("Missing resource file: ${file.path}", file.isFile)
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file)
        val nodes = doc.getElementsByTagName("string")
        return buildList(nodes.length) {
            for (i in 0 until nodes.length) {
                val el = nodes.item(i) as Element
                val name = el.getAttribute("name")
                val translatable = el.getAttribute("translatable") != "false"
                add(StringEntry(name = name, value = el.textContent, translatable = translatable))
            }
        }
    }

    /** Extracts Java/Android printf-style specifiers (ignoring escaped `%%` and natural prose like `95% confidence`). */
    private fun extractFormatSpecifiers(raw: String): List<String> {
        val withoutEscapedPercent = raw.replace("%%", "")
        val regex = Regex("%(?:\\d+\\$)?[-#+0,(]*\\d*(?:\\.\\d+)?[bBhHsScCdoxXeEfgGaAtT]")
        return regex.findAll(withoutEscapedPercent).map { it.value }.sorted().toList()
    }

    @Test
    fun noDuplicateOrBlankKeysInEitherLocale() {
        for ((label, file) in listOf("en" to defaultFile, "pt-BR" to ptBrFile)) {
            val entries = parseStrings(file)
            assertTrue("$label strings.xml should not be empty", entries.isNotEmpty())
            val dupes = entries.groupingBy { it.name }.eachCount().filterValues { it > 1 }.keys
            assertTrue("$label has duplicate string keys: $dupes", dupes.isEmpty())
            val blanks = entries.filter { it.value.isBlank() }.map { it.name }
            assertTrue("$label has blank string values: $blanks", blanks.isEmpty())
        }
    }

    @Test
    fun translatableKeysMatchExactlyBetweenEnglishAndPortuguese() {
        val en = parseStrings(defaultFile)
        val pt = parseStrings(ptBrFile)

        val enTranslatable = en.filter { it.translatable }.map { it.name }.toSet()
        val enNonTranslatable = en.filterNot { it.translatable }.map { it.name }.toSet()
        val ptKeys = pt.map { it.name }.toSet()

        val missingInPt = (enTranslatable - ptKeys).sorted()
        val extraInPt = (ptKeys - enTranslatable).sorted()
        val duplicatedNonTranslatable = (ptKeys intersect enNonTranslatable).sorted()

        assertTrue("Keys missing in values-pt-rBR/strings.xml: $missingInPt", missingInPt.isEmpty())
        assertTrue("Non-translatable keys duplicated in values-pt-rBR/strings.xml: $duplicatedNonTranslatable", duplicatedNonTranslatable.isEmpty())
        assertTrue("Extra/orphan keys in values-pt-rBR/strings.xml: $extraInPt", extraInPt.isEmpty())
    }

    @Test
    fun formatSpecifiersAndPercentEscapingMatchAcrossLocales() {
        val enByName = parseStrings(defaultFile).associateBy { it.name }
        val ptByName = parseStrings(ptBrFile).associateBy { it.name }

        for ((name, ptEntry) in ptByName) {
            val enEntry = enByName[name] ?: continue
            val enSpecs = extractFormatSpecifiers(enEntry.value)
            val ptSpecs = extractFormatSpecifiers(ptEntry.value)
            assertEquals("Format specifiers mismatch for '$name'", enSpecs, ptSpecs)

            // Zero-arg strings are not passed through String.format, so `%%` would render literally.
            if (enSpecs.isEmpty()) {
                assertFalse("Zero-arg EN string '$name' contains literal %%", enEntry.value.contains("%%"))
                assertFalse("Zero-arg PT-BR string '$name' contains literal %%", ptEntry.value.contains("%%"))
            }
        }
    }

    @Test
    fun noUnescapedApostrophesInRawStringValues() {
        for ((label, file) in listOf("en" to defaultFile, "pt-BR" to ptBrFile)) {
            for (entry in parseStrings(file)) {
                val trimmed = entry.value.trim()
                val quoted = trimmed.length >= 2 && trimmed.startsWith("\"") && trimmed.endsWith("\"")
                if (quoted) continue
                // Every ASCII apostrophe outside double quotes must be escaped as \' for aapt2.
                val unescaped = Regex("(?<!\\\\)'").containsMatchIn(entry.value)
                assertFalse("$label string '${entry.name}' has unescaped apostrophe", unescaped)
            }
        }
    }

    @Test
    fun localesConfigDeclaresEnglishAndBrazilianPortuguese() {
        assertTrue("Missing ${localesFile.path}", localesFile.isFile)
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(localesFile)
        val nodes = doc.getElementsByTagName("locale")
        val names = buildSet {
            for (i in 0 until nodes.length) {
                val el = nodes.item(i) as Element
                add(el.getAttribute("android:name"))
            }
        }
        assertEquals(setOf("en", "pt-BR"), names)
    }

    @Test
    fun everyCoreTextKeyExistsInBothStringTables() {
        val enKeys = parseStrings(defaultFile).map { it.name }.toSet()
        val ptKeys = parseStrings(ptBrFile).map { it.name }.toSet()
        val expected = CoreTextKey.entries.map { "core_${it.name.lowercase()}" }
        val missingEn = expected.filter { it !in enKeys }
        val missingPt = expected.filter { it !in ptKeys }
        assertTrue("CoreTextKey missing in EN strings.xml: $missingEn", missingEn.isEmpty())
        assertTrue("CoreTextKey missing in PT-BR strings.xml: $missingPt", missingPt.isEmpty())
    }
}
