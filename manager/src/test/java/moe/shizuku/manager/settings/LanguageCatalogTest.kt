package moe.shizuku.manager.settings

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import rikka.shizuku.manager.ShizukuLocales

class LanguageCatalogTest {
    @Test
    fun staleSelectionsFallBackWithoutLosingSupportedRegionalChoices() {
        for (tag in listOf(null, "", "SYSTEM", "fr", "garbage")) {
            assertEquals(ShizukuLocales.SYSTEM, ShizukuLocales.selection(tag))
        }
        for (tag in ShizukuLocales.languages) {
            assertEquals(tag, ShizukuLocales.selection(tag))
        }
        assertEquals("zh-HK", ShizukuLocales.selection("zh-hk"))
    }

    @Test
    fun platformAndManagerPickersOfferExactlyTheManagersTranslations() {
        val res = listOf(File("src/main/res"), File("manager/src/main/res"))
            .first { File(it, "xml/locales_config.xml").isFile }
        val doc = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
            .newDocumentBuilder().parse(File(res, "xml/locales_config.xml"))
        val nodes = doc.getElementsByTagName("locale")
        val declared = (0 until nodes.length).map {
            nodes.item(it).attributes.getNamedItemNS(
                "http://schemas.android.com/apk/res/android", "name"
            ).nodeValue
        }
        assertEquals(ShizukuLocales.languages, declared)
        val localeDir = Regex("""values-([a-z]{2,3})(?:-r([A-Z]{2}))?""")
        val translations = res.listFiles().orEmpty().mapNotNull {
            if (!File(it, "strings.xml").isFile) return@mapNotNull null
            val match = localeDir.matchEntire(it.name) ?: return@mapNotNull null
            listOf(match.groupValues[1], match.groupValues[2]).filter(String::isNotEmpty).joinToString("-")
        }
        assertTrue(File(res, "values/strings.xml").isFile) // Default manager copy is English.
        assertEquals((translations + "en").toSet(), declared.toSet())
    }
}
