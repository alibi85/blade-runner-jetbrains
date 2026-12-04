package io.github.alibi85.bladerunner.theme

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import javax.xml.parsers.DocumentBuilderFactory

class ThemeResourceTest {

    @Test
    fun pluginAndThemeResourcesExistAndParseCleanly() {
        val loader = javaClass.classLoader
        val pluginXml = loader.getResourceAsStream("META-INF/plugin.xml")
        val pluginIcon = loader.getResourceAsStream("META-INF/pluginIcon.svg")
        val themeJson = loader.getResourceAsStream("themes/blade-runner.theme.json")
        val schemeXml = loader.getResourceAsStream("themes/blade-runner.xml")

        assertNotNull("META-INF/plugin.xml missing", pluginXml)
        assertNotNull("META-INF/pluginIcon.svg missing", pluginIcon)
        assertNotNull("themes/blade-runner.theme.json missing", themeJson)
        assertNotNull("themes/blade-runner.xml missing", schemeXml)

        val dbf = DocumentBuilderFactory.newInstance()
        val pluginDoc = dbf.newDocumentBuilder().parse(pluginXml)
        assertEquals("idea-plugin", pluginDoc.documentElement.tagName)
        assertEquals(0, pluginDoc.getElementsByTagName("applicationConfigurable").length)
        assertEquals(1, pluginDoc.getElementsByTagName("action").length)

        val schemeDoc = dbf.newDocumentBuilder().parse(schemeXml)
        assertEquals("scheme", schemeDoc.documentElement.tagName)
        assertEquals("Blade Runner", schemeDoc.documentElement.getAttribute("name"))
        assertEquals("Darcula", schemeDoc.documentElement.getAttribute("parent_scheme"))

        val jsonText = themeJson!!.bufferedReader().readText()
        assertTrue(jsonText.contains("\"name\": \"Blade Runner\""))
        assertTrue(jsonText.contains("\"parentTheme\": \"Islands Dark\""))
        assertTrue(jsonText.contains("\"editorScheme\": \"/themes/blade-runner.xml\""))
        assertTrue(jsonText.contains("\"Editor\": \"#141A28\""))
    }
}
