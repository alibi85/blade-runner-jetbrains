package io.github.alibi85.bladerunner.distribution

import com.google.gson.JsonParser
import com.intellij.util.xmlb.XmlSerializer
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.State
import com.intellij.openapi.util.JDOMUtil
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.w3c.dom.Element
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.File
import java.lang.ref.WeakReference
import java.net.URL
import java.net.URLClassLoader
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.jar.JarFile
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.math.abs

/**
 * Verifies the ACTUAL shipped ProGuard-shrunk, resource-minified distribution ZIP/JAR
 * (not the unobfuscated compile classpath). Runs on macOS, Linux, and Windows.
 */
class ShrunkDistributionTest {

    private fun projectDir(): File =
        File(System.getProperty("bladeRunner.projectDir") ?: ".")

    private fun distZip(): File {
        val prop = System.getProperty("bladeRunner.distZip")
        val f = if (prop != null) {
            File(prop)
        } else {
            File(projectDir(), "build/distributions")
                .listFiles { file -> file.isFile && file.name.startsWith("blade-runner-jetbrains-") && file.name.endsWith(".zip") }
                ?.maxByOrNull { it.lastModified() }
                ?: File(projectDir(), "build/distributions/blade-runner-jetbrains.zip")
        }
        assertTrue("Distribution ZIP missing at ${f.absolutePath}", f.isFile)
        return f
    }

    private fun extractInnerJarToTemp(): File {
        val zip = distZip()
        ZipFile(zip).use { zf ->
            val jarEntry = zf.entries().toList().single { it.name.endsWith(".jar") }
            val tmp = File.createTempFile("br-shrunk-", ".jar")
            tmp.deleteOnExit()
            zf.getInputStream(jarEntry).use { input -> tmp.writeBytes(input.readBytes()) }
            return tmp
        }
    }

    private fun assertNoExtDataDescriptors(bytes: ByteArray, label: String) {
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        var pos = 0
        var count = 0
        while (pos + 30 <= bytes.size && buf.getInt(pos) == 0x04034b50) {
            val flags = buf.getShort(pos + 6).toInt() and 0xFFFF
            assertEquals("$label entry #$count unexpectedly sets EXT data-descriptor flag", 0, flags and 0x0008)
            val compSize = buf.getInt(pos + 18)
            val nameLen = buf.getShort(pos + 26).toInt() and 0xFFFF
            val extraLen = buf.getShort(pos + 28).toInt() and 0xFFFF
            pos += 30 + nameLen + extraLen + compSize
            count++
        }
        assertTrue("$label should contain at least 1 local file entry", count > 0)
    }

    @Test
    fun outerZipAndInnerJarMeetStrictSizeBudgetAndStreamIntegrity() {
        val zip = distZip()
        val zipBytes = zip.readBytes()
        assertTrue(
            "Outer ZIP ${zipBytes.size} B exceeded 50% size cap (80,335 B vs 160,671 B baseline)",
            zipBytes.size <= 80_335,
        )
        assertNoExtDataDescriptors(zipBytes, "Outer ZIP")

        // Strict ZipInputStream check on outer ZIP
        val outerStreamNames = mutableListOf<String>()
        var innerJarBytes: ByteArray? = null
        ZipInputStream(ByteArrayInputStream(zipBytes)).use { zis ->
            while (true) {
                val e = zis.nextEntry ?: break
                assertTrue("Unexpected directory entry in outer ZIP: ${e.name}", !e.isDirectory)
                outerStreamNames += e.name
                val content = zis.readBytes()
                if (e.name.endsWith(".jar")) innerJarBytes = content
                zis.closeEntry()
            }
        }
        val expectedJarName = zip.name.removeSuffix(".zip") + ".jar"
        assertEquals(listOf("blade-runner-jetbrains/lib/$expectedJarName"), outerStreamNames)
        val jb = innerJarBytes!!
        assertTrue(
            "Inner JAR ${jb.size} B exceeded 50% size cap (85,151 B vs 170,302 B baseline)",
            jb.size <= 85_151,
        )
        assertNoExtDataDescriptors(jb, "Inner JAR")

        // Compare ZipInputStream, ZipFile, and JarFile entry inventories + CRC reads on inner JAR
        val streamMap = LinkedHashMap<String, Int>()
        ZipInputStream(ByteArrayInputStream(jb)).use { zis ->
            while (true) {
                val e = zis.nextEntry ?: break
                assertTrue("Unexpected directory entry in inner JAR: ${e.name}", !e.isDirectory)
                assertTrue("Leftover .kotlin_module in inner JAR: ${e.name}", !e.name.endsWith(".kotlin_module"))
                streamMap[e.name] = zis.readBytes().size
                zis.closeEntry()
            }
        }
        val tmpJar = extractInnerJarToTemp()
        try {
            JarFile(tmpJar).use { jf ->
                val jarMap = LinkedHashMap<String, Int>()
                for (e in jf.entries().toList()) {
                    jarMap[e.name] = jf.getInputStream(e).readBytes().size
                }
                assertEquals("JarFile vs ZipInputStream entry mismatch", streamMap, jarMap)
                assertNotNull("META-INF/MANIFEST.MF missing", jf.manifest)
            }
        } finally {
            tmpJar.delete()
        }
    }

    @Test
    fun blockedMacOsClassLoaderInstantiatesEveryPluginXmlClassAndUnloadsCleanly() {
        val tmpJar = extractInnerJarToTemp()
        val macBridgeClasses = mutableListOf<String>()
        val withInitialRefs = mutableListOf<String>()
        val pluginXmlBytes: ByteArray
        JarFile(tmpJar).use { jf ->
            pluginXmlBytes = jf.getInputStream(jf.getJarEntry("META-INF/plugin.xml")).readBytes()
            for (e in jf.entries().toList()) {
                if (!e.name.endsWith(".class")) continue
                val data = jf.getInputStream(e).readBytes()
                val latin1 = String(data, Charsets.ISO_8859_1)
                if ("com/intellij/ui/mac/" in latin1) macBridgeClasses += e.name
                if ("withInitial" in latin1) withInitialRefs += e.name
            }
        }
        assertEquals(
            "Expected macOS Foundation references confined strictly to the 3 macOS bridge classes, got $macBridgeClasses",
            3,
            macBridgeClasses.size,
        )
        assertTrue(
            "ThreadLocal.withInitial must not appear in shrunk JAR (causes PluginClassLoader dynamic unload leak): $withInitialRefs",
            withInitialRefs.isEmpty(),
        )

        // Parse every class referenced in minified META-INF/plugin.xml
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder()
            .parse(ByteArrayInputStream(pluginXmlBytes))
        val declaredClasses = LinkedHashSet<String>()
        val attrNames = listOf("implementation", "implementationClass", "class", "serviceImplementation")
        val nodes = doc.getElementsByTagName("*")
        for (i in 0 until nodes.length) {
            val el = nodes.item(i) as? Element ?: continue
            for (an in attrNames) {
                val v = el.getAttribute(an)
                if (v.isNotBlank()) declaredClasses += v.trim()
            }
        }
        assertTrue("Expected >= 4 declared classes in plugin.xml, got $declaredClasses", declaredClasses.size >= 4)

        // Load and construct every declared entry point under a classloader that blocks com.intellij.ui.mac.*
        var loaderRef: WeakReference<ClassLoader>? = null
        fun loadAndInstantiate() {
            val macBlockingParent = object : ClassLoader(ShrunkDistributionTest::class.java.classLoader) {
                override fun loadClass(name: String, resolve: Boolean): Class<*> {
                    if (name.startsWith("com.intellij.ui.mac.")) {
                        throw NoClassDefFoundError("Simulated Linux/Windows missing macOS class: $name")
                    }
                    return super.loadClass(name, resolve)
                }
            }
            val cl = URLClassLoader(arrayOf(tmpJar.toURI().toURL()), macBlockingParent)
            loaderRef = WeakReference(cl)
            try {
                for (clsName in declaredClasses) {
                    val cls = cl.loadClass(clsName)
                    val ctor = cls.getDeclaredConstructor()
                    assertNotNull("Missing public no-arg constructor for $clsName", ctor)
                    val instance = ctor.newInstance()
                    assertNotNull(instance)
                }
                // Also load and instantiate light @Service classes (BladeRunnerSettings, BladeRunnerGlowService).
                var serviceCount = 0
                JarFile(tmpJar).use { jf ->
                    for (entry in jf.entries().toList()) {
                        if (!entry.name.endsWith(".class")) continue
                        val name = entry.name.removeSuffix(".class").replace('/', '.')
                        val cls = cl.loadClass(name)
                        if (cls.getAnnotation(Service::class.java) != null) {
                            val initialized = Class.forName(name, true, cl)
                            val instance = initialized.getDeclaredConstructor().newInstance()
                            assertNotNull(instance)
                            serviceCount++
                        }
                    }
                }
                assertEquals("Expected 2 @Service classes in shrunk JAR", 2, serviceCount)
            } finally {
                cl.close()
            }
        }
        loadAndInstantiate()

        // Force GC rounds to verify the shrunk plugin classloader is reclaimable (dynamic unload safety)
        for (attempt in 0 until 15) {
            if (loaderRef?.get() == null) break
            System.gc()
            Thread.sleep(25)
        }
        tmpJar.delete()
        assertEquals(
            "Shrunk plugin URLClassLoader was still strongly reachable after close + GC",
            null,
            loaderRef?.get(),
        )
    }

    @Test
    fun shrunkSettingsStateRoundTripsWithRealXmlSerializerAndLegacyXml() {
        val tmpJar = extractInnerJarToTemp()
        try {
            URLClassLoader(arrayOf(tmpJar.toURI().toURL()), ShrunkDistributionTest::class.java.classLoader).use { cl ->
                // Discover the obfuscated @State(name = "BladeRunnerSettings") class dynamically
                var settingsCls: Class<*>? = null
                JarFile(tmpJar).use { jf ->
                    for (e in jf.entries().toList()) {
                        if (!e.name.endsWith(".class")) continue
                        val name = e.name.removeSuffix(".class").replace('/', '.')
                        val c = cl.loadClass(name)
                        val ann = c.getAnnotation(State::class.java)
                        if (ann != null && ann.name == "BladeRunnerSettings") {
                            settingsCls = c
                            break
                        }
                    }
                }
                val svcCls = settingsCls ?: throw AssertionError("Could not locate @State(name='BladeRunnerSettings') in shrunk JAR")
                val svc = svcCls.getDeclaredConstructor().newInstance()
                val getState = svcCls.getMethod("getState")
                val stateCls = getState.returnType
                val loadState = svcCls.getMethod("loadState", stateCls)

                val getEnabled = stateCls.getMethod("getEnabled")
                val setEnabled = stateCls.getMethod("setEnabled", Boolean::class.javaPrimitiveType)
                val getNativeP3 = stateCls.getMethod("getNativeP3")
                val setNativeP3 = stateCls.getMethod("setNativeP3", Boolean::class.javaPrimitiveType)

                // Defaults
                val defState = getState.invoke(svc)
                assertEquals(true, getEnabled.invoke(defState))
                assertEquals(true, getNativeP3.invoke(defState))

                // Round-trip non-default values through real IntelliJ XmlSerializer
                val custom = stateCls.getDeclaredConstructor().newInstance()
                setEnabled.invoke(custom, false)
                setNativeP3.invoke(custom, false)
                val xml = XmlSerializer.serialize(custom)
                val options = xml.getChildren("option").associate {
                    it.getAttributeValue("name") to it.getAttributeValue("value")
                }
                assertEquals(mapOf("enabled" to "false", "nativeP3" to "false"), options)

                val deserialized = XmlSerializer.deserialize(xml, stateCls)
                loadState.invoke(svc, deserialized)
                val loaded = getState.invoke(svc)
                assertEquals(false, getEnabled.invoke(loaded))
                assertEquals(false, getNativeP3.invoke(loaded))

                // Legacy 1.0.0 blade-runner.xml (missing nativeP3) + unknown future option
                val legacyElem = JDOMUtil.load(
                    """<BladeRunnerSettings><option name="enabled" value="false"/><option name="futureFlag" value="true"/></BladeRunnerSettings>""",
                )
                val fromLegacy = XmlSerializer.deserialize(legacyElem, stateCls)
                assertEquals(false, getEnabled.invoke(fromLegacy))
                assertEquals(true, getNativeP3.invoke(fromLegacy))
            }
        } finally {
            tmpJar.delete()
        }
    }

    @Test
    fun minifiedResourcesMatchSourceSemanticallyAndPreserveCdata() {
        val root = projectDir()
        val tmpJar = extractInnerJarToTemp()
        try {
            JarFile(tmpJar).use { jf ->
                // 1. JSON theme exact tree equality
                val srcJson = JsonParser.parseString(File(root, "src/main/resources/themes/blade-runner.theme.json").readText())
                val minJson = JsonParser.parseString(jf.getInputStream(jf.getJarEntry("themes/blade-runner.theme.json")).readBytes().toString(Charsets.UTF_8))
                assertEquals("Minified blade-runner.theme.json diverged from source", srcJson, minJson)

                // 2. XML color scheme exact colors + attributes equality
                fun parseScheme(bytes: ByteArray): Pair<Map<String, String>, Map<String, Map<String, String>>> {
                    val dbf = DocumentBuilderFactory.newInstance()
                    val doc = dbf.newDocumentBuilder().parse(ByteArrayInputStream(bytes))
                    val colors = LinkedHashMap<String, String>()
                    val colorNodes = doc.getElementsByTagName("colors").item(0).childNodes
                    for (i in 0 until colorNodes.length) {
                        val el = colorNodes.item(i) as? Element ?: continue
                        colors[el.getAttribute("name")] = el.getAttribute("value")
                    }
                    val attrs = LinkedHashMap<String, Map<String, String>>()
                    val attrNodes = doc.getElementsByTagName("attributes").item(0).childNodes
                    for (i in 0 until attrNodes.length) {
                        val el = attrNodes.item(i) as? Element ?: continue
                        val name = el.getAttribute("name")
                        val props = LinkedHashMap<String, String>()
                        if (el.hasAttribute("baseAttributes")) props["@baseAttributes"] = el.getAttribute("baseAttributes")
                        val children = el.getElementsByTagName("option")
                        for (j in 0 until children.length) {
                            val opt = children.item(j) as Element
                            props[opt.getAttribute("name")] = opt.getAttribute("value")
                        }
                        attrs[name] = props
                    }
                    return colors to attrs
                }
                val srcXml = parseScheme(File(root, "src/main/resources/themes/blade-runner.xml").readBytes())
                val minXml = parseScheme(jf.getInputStream(jf.getJarEntry("themes/blade-runner.xml")).readBytes())
                assertEquals("Minified blade-runner.xml colors diverged", srcXml.first, minXml.first)
                assertEquals("Minified blade-runner.xml attributes diverged", srcXml.second, minXml.second)

                // 3. plugin.xml CDATA intact & no stripped spaces between inline HTML tags
                val pluginXml = jf.getInputStream(jf.getJarEntry("META-INF/plugin.xml")).readBytes().toString(Charsets.UTF_8)
                assertTrue("Expected CDATA block in plugin.xml", "<![CDATA[" in pluginXml)
                assertTrue("Inline </code><code> space stripped inside CDATA", "</code><code>" !in pluginXml)
                assertTrue("Inline </a><a space stripped inside CDATA", "</a><a" !in pluginXml)
                assertTrue("Inline </b><b> space stripped inside CDATA", "</b><b>" !in pluginXml)
            }
        } finally {
            tmpJar.delete()
        }
    }

    @Test
    fun minifiedPluginIconRendersEquivalentlyThroughRealJsvgAndHasNoDegenerateCurves() {
        val srcSvgFile = File(projectDir(), "src/main/resources/META-INF/pluginIcon.svg")
        val tmpJar = extractInnerJarToTemp()
        val minSvgFile = File.createTempFile("br-min-icon-", ".svg").apply { deleteOnExit() }
        try {
            val minSvgText = JarFile(tmpJar).use { jf ->
                jf.getInputStream(jf.getJarEntry("META-INF/pluginIcon.svg")).readBytes().toString(Charsets.UTF_8)
            }
            minSvgFile.writeText(minSvgText)

            // Verify <use href="#p0"> deduplication + 0 zero-length curves + 0 hairpins
            assertTrue("Expected <path id=\"p0\" deduplication", """id="p0"""" in minSvgText)
            assertTrue("Expected <use href=\"#p0\"", """href="#p0"""" in minSvgText)
            val dMatch = Regex("""d="([^"]{200,})"""").find(minSvgText)
            assertNotNull("Missing main unicorn path in minified SVG", dMatch)
            val tokens = Regex("""[A-Za-z]|-?\d+(?:\.\d+)?""").findAll(dMatch!!.groupValues[1]).map { it.value }.toList()
            var i = 0
            var cx = 0.0
            var cy = 0.0
            var curves = 0
            var zeroLen = 0
            var hairpins = 0
            while (i < tokens.size) {
                when (tokens[i++]) {
                    "M", "L" -> { cx = tokens[i].toDouble(); cy = tokens[i + 1].toDouble(); i += 2 }
                    "C" -> {
                        val x1 = tokens[i].toDouble(); val y1 = tokens[i + 1].toDouble()
                        val x2 = tokens[i + 2].toDouble(); val y2 = tokens[i + 3].toDouble()
                        val x3 = tokens[i + 4].toDouble(); val y3 = tokens[i + 5].toDouble()
                        i += 6
                        curves++
                        if (cx == x1 && cy == y1 && x1 == x2 && y1 == y2 && x2 == x3 && y2 == y3) {
                            zeroLen++
                        } else if (cx == x3 && cy == y3) {
                            hairpins++
                        }
                        cx = x3; cy = y3
                    }
                    "Z", "z" -> {}
                }
            }
            assertEquals("Expected 131 cubic curves in p0", 131, curves)
            assertEquals("Collapsed zero-length Bezier curves in minified pluginIcon.svg", 0, zeroLen)
            assertEquals("Self-reversing hairpin Bezier curves in minified pluginIcon.svg", 0, hairpins)

            // Render both source and minified SVGs through IntelliJ's own JSVG pipeline (com.intellij.ui.svg.renderSvg)
            val srcSize = com.intellij.ui.svg.getSvgDocumentSize(srcSvgFile.readBytes())
            val minSize = com.intellij.ui.svg.getSvgDocumentSize(minSvgFile.readBytes())
            assertEquals("Source SVG width", 40f, srcSize.width, 0.01f)
            assertEquals("Source SVG height", 40f, srcSize.height, 0.01f)
            assertEquals("Minified SVG width", 40f, minSize.width, 0.01f)
            assertEquals("Minified SVG height", 40f, minSize.height, 0.01f)

            fun renderJsvg(file: File, size: Int): BufferedImage {
                val img = com.intellij.ui.svg.renderSvg(file.readBytes(), size / 40f)
                assertEquals("Rendered width for ${file.name}", size, img.width)
                assertEquals("Rendered height for ${file.name}", size, img.height)
                return img
            }

            for (size in intArrayOf(40, 80, 128, 256)) {
                val orig = renderJsvg(srcSvgFile, size)
                val min = renderJsvg(minSvgFile, size)
                var sumDiff = 0L
                var opaqueCount = 0
                for (y in 0 until size) {
                    for (x in 0 until size) {
                        val a = orig.getRGB(x, y)
                        val b = min.getRGB(x, y)
                        if ((b ushr 24) > 200) opaqueCount++
                        sumDiff += abs(((a ushr 24) and 0xFF) - ((b ushr 24) and 0xFF))
                        sumDiff += abs(((a ushr 16) and 0xFF) - ((b ushr 16) and 0xFF))
                        sumDiff += abs(((a ushr 8) and 0xFF) - ((b ushr 8) and 0xFF))
                        sumDiff += abs((a and 0xFF) - (b and 0xFF))
                    }
                }
                val meanDiff = sumDiff.toDouble() / (size * size * 4)
                assertTrue("Minified JSVG icon at ${size}x$size looks blank (opaque=$opaqueCount)", opaqueCount > size * size / 2)
                assertTrue(
                    "Minified JSVG icon diverged at ${size}x$size: mean RGBA diff=$meanDiff/255",
                    meanDiff < 3.5,
                )
            }
        } finally {
            tmpJar.delete()
            minSvgFile.delete()
        }
    }
}
