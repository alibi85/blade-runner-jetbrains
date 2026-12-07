import java.util.Locale
import groovy.json.JsonOutput
import groovy.json.JsonSlurper
import org.jetbrains.changelog.Changelog
import org.jetbrains.intellij.platform.gradle.TestFrameworkType
import org.jetbrains.intellij.platform.gradle.tasks.PrepareSandboxTask
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.CRC32
import java.util.zip.Deflater
import java.util.zip.ZipFile
import org.gradle.process.CommandLineArgumentProvider

plugins {
    id("org.jetbrains.kotlin.jvm")
    id("org.jetbrains.changelog")
    id("org.jetbrains.intellij.platform")
}

val proguardClasspath = configurations.create("proguardClasspath") {
    isCanBeConsumed = false
    isCanBeResolved = true
}

kotlin {
    jvmToolchain(21)
    compilerOptions {
        jvmDefault.set(org.jetbrains.kotlin.gradle.dsl.JvmDefaultMode.NO_COMPATIBILITY)
        freeCompilerArgs.addAll(
            "-Xno-param-assertions",
            "-Xno-call-assertions",
            "-Xno-receiver-assertions",
            "-Xno-source-debug-extension",
            "-Xassertions=always-disable",
        )
    }
}

dependencies {
    testImplementation("junit:junit:4.13.2")
    proguardClasspath("com.guardsquare:proguard-base:7.7.0")

    intellijPlatform {
        intellijIdea(providers.gradleProperty("platformVersion").orElse("2025.3.1"))
        testFramework(TestFrameworkType.Platform)
        pluginVerifier()
    }
}

changelog {
    groups.empty()
    repositoryUrl = providers.gradleProperty("pluginRepositoryUrl")
}

intellijPlatform {
    instrumentCode = false

    pluginConfiguration {
        id = "io.github.alibi85.bladerunner"
        name = "Blade Runner"
        version = project.version.toString()

        changeNotes = providers.provider {
            with(changelog) {
                renderItem(
                    (getOrNull(project.version.toString()) ?: getUnreleased())
                        .withHeader(false)
                        .withEmptySections(false),
                    Changelog.OutputType.HTML,
                )
            }
        }

        ideaVersion {
            sinceBuild = "253"
            untilBuild = provider { null }
        }
    }

    publishing {
        token = providers.environmentVariable("PUBLISH_TOKEN")
    }

    pluginVerification {
        ides {
            recommended()
        }
    }
}

/**
 * Writes a tight, deterministic ZIP/JAR at Deflate level 9 with zero EXT data descriptors
 * and zero extra timestamp headers (saves ~2.2 KB of ZIP header overhead vs ZipOutputStream).
 */
object TightZip {
    fun write(outFile: File, entries: List<Pair<String, ByteArray>>, storeClassUpTo: Int = 0) {
    val out = ByteArrayOutputStream(131072)
    val central = ByteArrayOutputStream(16384)
    val crc = CRC32()
    val deflater = Deflater(Deflater.BEST_COMPRESSION, true)
    val buf = ByteArray(16384)

    fun put16(s: ByteArrayOutputStream, v: Int) {
        s.write(v and 0xFF); s.write((v ushr 8) and 0xFF)
    }
    fun put32(s: ByteArrayOutputStream, v: Long) {
        s.write((v and 0xFF).toInt())
        s.write(((v ushr 8) and 0xFF).toInt())
        s.write(((v ushr 16) and 0xFF).toInt())
        s.write(((v ushr 24) and 0xFF).toInt())
    }

    for ((name, raw) in entries) {
        val nameBytes = name.toByteArray(Charsets.UTF_8)
        crc.reset()
        crc.update(raw)
        val crcVal = crc.value

        val forceStore = storeClassUpTo > 0 && name.endsWith(".class") && raw.size <= storeClassUpTo
        val deflated = if (forceStore) raw else {
            deflater.reset()
            deflater.setInput(raw)
            deflater.finish()
            val cmpOut = ByteArrayOutputStream(raw.size)
            while (!deflater.finished()) {
                val n = deflater.deflate(buf)
                if (n > 0) cmpOut.write(buf, 0, n)
            }
            cmpOut.toByteArray()
        }
        val useDeflate = !forceStore && deflated.size < raw.size
        val payload = if (useDeflate) deflated else raw
        val method = if (useDeflate) 8 else 0
        val offset = out.size().toLong()

        val gpFlags = if (nameBytes.any { it < 0 }) 0x0800 else 0 // UTF-8 filename bit when non-ASCII
        // Local file header (30 bytes + name)
        put32(out, 0x04034b50L)
        put16(out, 20) // version needed
        put16(out, gpFlags) // flags (no data descriptor!)
        put16(out, method)
        put16(out, 0)  // mod time
        put16(out, 0x0021) // mod date (1980-01-01)
        put32(out, crcVal)
        put32(out, payload.size.toLong())
        put32(out, raw.size.toLong())
        put16(out, nameBytes.size)
        put16(out, 0)  // extra len
        out.write(nameBytes)
        out.write(payload)

        // Central directory header (46 bytes + name)
        put32(central, 0x02014b50L)
        put16(central, 20)
        put16(central, 20)
        put16(central, gpFlags)
        put16(central, method)
        put16(central, 0)
        put16(central, 0x0021)
        put32(central, crcVal)
        put32(central, payload.size.toLong())
        put32(central, raw.size.toLong())
        put16(central, nameBytes.size)
        put16(central, 0)
        put16(central, 0)
        put16(central, 0)
        put16(central, 0)
        put32(central, 0)
        put32(central, offset)
        central.write(nameBytes)
    }
    deflater.end()

    val cdOffset = out.size().toLong()
    val cdBytes = central.toByteArray()
    out.write(cdBytes)
    // End of central directory (22 bytes)
    put32(out, 0x06054b50L)
    put16(out, 0)
    put16(out, 0)
    put16(out, entries.size)
    put16(out, entries.size)
    put32(out, cdBytes.size.toLong())
    put32(out, cdOffset)
    put16(out, 0)

    outFile.writeBytes(out.toByteArray())
    }
}

val shrinkEnabled = providers.gradleProperty("bladerunner.shrink").map { it.toBoolean() }.orElse(true)

tasks {
    test {
        providers.systemProperty("bladerunner.renderPreviewPath").orNull?.let { path ->
            systemProperty("bladerunner.renderPreviewPath", path)
        }
    }

    runIde {
        jvmArgs("-Dbladerunner.glow.debug=true")
    }

    // Shrink ONLY the distribution sandbox JAR (prepareSandbox), keeping composedJar unshrunk for :test.
    named<PrepareSandboxTask>("prepareSandbox") {
        val pgFiles = objects.fileCollection().from(proguardClasspath)
        val libFiles = objects.fileCollection().from(configurations.named("compileClasspath"))
        val rulesFile = layout.projectDirectory.file("proguard-rules.pro")
        val tmpDir = layout.buildDirectory.dir("tmp/proguard")
        val jarName = "${project.name}-${project.version}.jar"
        val sandboxLibDir = File(destinationDir, "${project.name}/lib")
        val doShrink = shrinkEnabled
        val javaHomeDir = System.getProperty("java.home")

        inputs.file(rulesFile)
        inputs.property("shrinkEnabled", doShrink)
        inputs.files(pgFiles)

        doLast {
            if (!doShrink.get()) return@doLast
            val jarFile = File(sandboxLibDir, jarName)
            if (!jarFile.isFile) {
                throw GradleException("Expected sandbox plugin JAR at ${jarFile.absolutePath}")
            }
            val workDir = tmpDir.get().asFile.apply { mkdirs() }
            val inputCopy = File(workDir, "input.jar")
            val shrunkJar = File(workDir, "shrunk.jar")
            val mappingFile = File(workDir, "mapping.txt")
            jarFile.copyTo(inputCopy, overwrite = true)
            shrunkJar.delete()

            val argsFile = File(workDir, "proguard.args")
            val lines = mutableListOf(
                "@${rulesFile.asFile.absolutePath}",
                "-injars", "'${inputCopy.absolutePath}'",
                "-outjars", "'${shrunkJar.absolutePath}'",
                "-printmapping", "'${mappingFile.absolutePath}'",
                "-libraryjars", "'$javaHomeDir/jmods/java.base.jmod'(!**.jar;!module-info.class)",
                "-libraryjars", "'$javaHomeDir/jmods/java.desktop.jmod'(!**.jar;!module-info.class)",
                "-libraryjars", "'$javaHomeDir/jmods/java.logging.jmod'(!**.jar;!module-info.class)",
                "-libraryjars", "'$javaHomeDir/jmods/java.xml.jmod'(!**.jar;!module-info.class)",
            )
            for (f in libFiles.files) {
                if (f.exists() && (f.name.endsWith(".jar") || f.isDirectory)) {
                    lines += listOf("-libraryjars", "'${f.absolutePath}'")
                }
            }
            argsFile.writeText(lines.joinToString("\n"))

            val javaBin = File(javaHomeDir, "bin/java").absolutePath
            val cp = pgFiles.files.joinToString(File.pathSeparator) { it.absolutePath }
            val proc = ProcessBuilder(javaBin, "-cp", cp, "proguard.ProGuard", "@${argsFile.absolutePath}")
                .redirectErrorStream(true)
                .start()
            val out = proc.inputStream.bufferedReader().readText()
            val exit = proc.waitFor()
            if (exit != 0) {
                throw GradleException("ProGuard failed (exit=$exit):\n$out")
            }

            // Losslessly minify bundled XML/JSON/SVG resources and write tight Deflate-9 JAR.
            val packedEntries = mutableListOf<Pair<String, ByteArray>>()
            ZipFile(shrunkJar).use { zf ->
                val entries = zf.entries().toList().filter { !it.isDirectory }.sortedBy { it.name }
                for (entry in entries) {
                    if (entry.name.endsWith(".kotlin_module")) continue
                    var bytes = zf.getInputStream(entry).readBytes()
                    when (entry.name) {
                        "META-INF/plugin.xml" -> {
                            val raw = bytes.toString(Charsets.UTF_8)
                            val cdataRe = Regex("<!\\[CDATA\\[[\\s\\S]*?\\]\\]>")
                            val sb = StringBuilder(raw.length)
                            var pos = 0
                            fun compactXml(seg: String): String = seg
                                .replace(Regex("\\n[ \\t]+"), "\n")
                                .replace(Regex(">\\s+<"), "><")
                                .replace(Regex("\\s+/>"), "/>")
                            for (m in cdataRe.findAll(raw)) {
                                sb.append(compactXml(raw.substring(pos, m.range.first)))
                                sb.append(m.value.replace(Regex("\\n[ \\t]+"), "\n"))
                                pos = m.range.last + 1
                            }
                            sb.append(compactXml(raw.substring(pos)))
                            bytes = sb.toString().trim().toByteArray(Charsets.UTF_8)
                        }
                        "themes/blade-runner.xml" -> {
                            val text = bytes.toString(Charsets.UTF_8)
                                .replace(Regex("<!--[\\s\\S]*?-->"), "")
                                .replace(Regex(">\\s+<"), "><")
                                .replace(Regex("\\s+/>"), "/>")
                                .trim()
                            bytes = text.toByteArray(Charsets.UTF_8)
                        }
                        "themes/blade-runner.theme.json" -> {
                            val parsed = JsonSlurper().parseText(bytes.toString(Charsets.UTF_8))
                            bytes = JsonOutput.toJson(parsed).toByteArray(Charsets.UTF_8)
                        }
                        "META-INF/pluginIcon.svg" -> {
                            val numRe = Regex("\\d+\\.\\d+")
                            val dAttrRe = Regex("d=\"([^\"]+)\"")
                            val cmdSpaceRe = Regex("\\s*([A-Za-z,])\\s*")
                            var text = bytes.toString(Charsets.UTF_8)
                                .replace(Regex("<!--[\\s\\S]*?-->"), "")
                                .replace(Regex(">\\s+<"), "><")
                                .replace(dAttrRe) { dm ->
                                    val rounded = numRe.replace(dm.groupValues[1]) { nm ->
                                        val halves = Math.round(nm.value.toDouble() * 2.0)
                                        if (halves % 2L == 0L) (halves / 2L).toString() else "${halves / 2L}.5"
                                    }
                                    val compact = cmdSpaceRe.replace(rounded, "$1")
                                    "d=\"$compact\""
                                }
                                .trim()
                            val counts = LinkedHashMap<String, Int>()
                            for (m in dAttrRe.findAll(text)) {
                                val d = m.groupValues[1]
                                if (d.length > 80) counts[d] = (counts[d] ?: 0) + 1
                            }
                            val defsAdd = StringBuilder()
                            var pid = 0
                            for ((d, c) in counts) {
                                if (c > 1) {
                                    val id = "p${pid++}"
                                    defsAdd.append("<path id=\"$id\" d=\"$d\"/>")
                                    val pathRe = Regex("<path([^>]*?)\\s+d=\"" + Regex.escape(d) + "\"([^>]*?)/>")
                                    text = pathRe.replace(text) { pm ->
                                        "<use href=\"#$id\"${pm.groupValues[1]}${pm.groupValues[2]}/>"
                                    }
                                }
                            }
                            if (defsAdd.isNotEmpty()) {
                                text = text.replaceFirst("<defs>", "<defs>$defsAdd")
                            }
                            bytes = text.toByteArray(Charsets.UTF_8)
                        }
                    }
                    packedEntries += entry.name to bytes
                }
            }
            // Store tiny <= 600 B .class entries adjacent & uncompressed so outer ZIP shares their constant-pool LZ77 dictionary.
            val orderedEntries = packedEntries.sortedWith(
                compareBy<Pair<String, ByteArray>> { it.first.endsWith(".class") && it.second.size <= 600 }
                    .thenBy { it.first },
            )
            TightZip.write(jarFile, orderedEntries, storeClassUpTo = 600)
            logger.lifecycle(
                "Shrunk plugin JAR: ${inputCopy.length()} B -> ${shrunkJar.length()} B (ProGuard) -> ${jarFile.length()} B (tight Deflate-9)",
            )
        }
    }

    named<Test>("test") {
        dependsOn("buildPlugin")
        val distZipFile = named<Zip>("buildPlugin").flatMap { it.archiveFile }
        val repoRoot = layout.projectDirectory.asFile.absolutePath
        val instrumentedDir = layout.buildDirectory.dir("instrumented")
        doFirst {
            // Prevent stale instrumented bytecode from shadowing fresh build/classes when instrumentCode = false.
            instrumentedDir.get().asFile.deleteRecursively()
        }
        val uiScaleProp = providers.gradleProperty("uiScale")
            .orElse(providers.systemProperty("sun.java2d.uiScale"))
        val headlessProp = providers.gradleProperty("headless")
            .orElse(providers.systemProperty("java.awt.headless"))
        jvmArgumentProviders.add(
            CommandLineArgumentProvider {
                buildList {
                    add("-DbladeRunner.distZip=${distZipFile.get().asFile.absolutePath}")
                    add("-DbladeRunner.projectDir=$repoRoot")
                    uiScaleProp.orNull?.let { add("-Dsun.java2d.uiScale=$it") }
                    headlessProp.orNull?.let { add("-Djava.awt.headless=$it") }
                }
            },
        )
    }

    named<Zip>("buildPlugin") {
        isPreserveFileTimestamps = false
        isReproducibleFileOrder = true
        val doShrink = shrinkEnabled
        doLast {
            if (!doShrink.get()) return@doLast
            val zipFile = archiveFile.get().asFile
            val entries = mutableListOf<Pair<String, ByteArray>>()
            ZipFile(zipFile).use { zf ->
                for (e in zf.entries().toList().filter { !it.isDirectory }.sortedBy { it.name }) {
                    entries += e.name to zf.getInputStream(e).readBytes()
                }
            }
            TightZip.write(zipFile, entries)
            logger.lifecycle("Tight plugin ZIP: ${zipFile.length()} B")
        }
    }
}
