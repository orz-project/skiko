package org.jetbrains.skiko.build.publishing

import org.gradle.api.DefaultTask
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.FileSystemOperations
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputDirectory
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.TaskAction
import org.jetbrains.skiko.build.utils.SkikoArtifacts
import org.w3c.dom.Element
import java.io.File
import java.security.MessageDigest
import javax.inject.Inject
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Copies Maven publications from the local `build/repo` staging repository into a flat
 * directory (`ivy-release/<version>/`) accompanied by Ivy 2.0 XML descriptors (`[module]-[revision]-ivy.xml`)
 * and SHA-256 checksums suitable for direct GitHub Releases hosting.
 */
abstract class AssembleIvyReleaseTask : DefaultTask() {
    @get:Inject
    protected abstract val fileSystem: FileSystemOperations

    @get:InputDirectory
    abstract val buildRepoOrgDir: DirectoryProperty

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    @get:Input
    abstract val artifactIds: ListProperty<String>

    @get:Input
    abstract val deployVersion: Property<String>

    @TaskAction
    fun assemble() {
        val stagingDir = temporaryDir.resolve("artifacts")
        fileSystem.delete { delete(stagingDir) }
        check(stagingDir.mkdirs()) { "Cannot create Ivy staging directory $stagingDir" }

        val version = deployVersion.get()
        val repoBase = buildRepoOrgDir.get().asFile
        for (artifactId in artifactIds.get()) {
            val srcDir = repoBase.resolve("$artifactId/$version")
            val pomSrc = resolveArtifact(srcDir, artifactId, version, "pom")
            val isRuntimeArtifact = AWT_RUNTIME_MARKER in artifactId
            val runtimeClassifier = if (isRuntimeArtifact &&
                directChildText(parseXml(pomSrc), "packaging") == "pom"
            ) artifactId.substringAfter(AWT_RUNTIME_MARKER) else null
            val jarSrc = resolveArtifact(srcDir, artifactId, version, "jar", runtimeClassifier)

            val baseName = "$artifactId-$version"
            val jar = jarSrc.copyTo(stagingDir.resolve("$baseName.jar"))
            val pom = stagingDir.resolve("$baseName.pom").apply {
                val pomText = pomSrc.readText()
                writeText(
                    if (isRuntimeArtifact) {
                        pomText.replace("  <packaging>pom</packaging>\r\n", "")
                            .replace("  <packaging>pom</packaging>\n", "")
                    } else {
                        pomText
                    }
                )
            }
            val ivy = stagingDir.resolve("$baseName-ivy.xml")
            ivy.writeText(renderIvyXml(artifactId, version, parsePomDependencies(pomSrc)))

            for (file in listOf(jar, pom, ivy)) {
                stagingDir.resolve("${file.name}.sha256").writeText("${sha256Hex(file)}  ${file.name}\n")
            }
        }
        fileSystem.sync {
            from(stagingDir)
            into(outputDir)
        }
    }

    private fun resolveArtifact(
        srcDir: File,
        artifactId: String,
        version: String,
        extension: String,
        classifier: String? = null,
    ): File {
        // The POM identifies which publication is current when old classified JARs remain in build/repo.
        val suffix = classifier?.let { "-$it" }.orEmpty()
        val exact = srcDir.resolve("$artifactId-$version$suffix.$extension")
        if (exact.isFile) return exact
        val metadata = srcDir.resolve("maven-metadata.xml")
        if (version.endsWith("-SNAPSHOT") && metadata.isFile) {
            val snapshots = parseXml(metadata).getElementsByTagName("snapshotVersion")
            for (index in 0 until snapshots.length) {
                val snapshot = snapshots.item(index) as Element
                if (directChildText(snapshot, "classifier") != classifier ||
                    directChildText(snapshot, "extension") != extension
                ) continue
                val resolvedVersion = directChildText(snapshot, "value") ?: continue
                val file = srcDir.resolve("$artifactId-$resolvedVersion$suffix.$extension")
                if (file.isFile) return file
            }
        }
        error("Missing primary $extension for $artifactId-$version in $srcDir")
    }

    private data class IvyDependency(
        val groupId: String,
        val artifactId: String,
        val version: String,
        val confMapping: String,
    )

    private fun parsePomDependencies(pomFile: File): List<IvyDependency> {
        val root = parseXml(pomFile)

        val managedVersions = mutableMapOf<Pair<String, String>, String>()
        val rootChildren = root.childNodes
        for (i in 0 until rootChildren.length) {
            val section = rootChildren.item(i) as? Element ?: continue
            if (section.tagName != "dependencyManagement") continue
            val dmChildren = section.childNodes
            for (j in 0 until dmChildren.length) {
                val depsSection = dmChildren.item(j) as? Element ?: continue
                if (depsSection.tagName != "dependencies") continue
                val depNodes = depsSection.childNodes
                for (k in 0 until depNodes.length) {
                    val depEl = depNodes.item(k) as? Element ?: continue
                    if (depEl.tagName != "dependency") continue
                    val gid = directChildText(depEl, "groupId") ?: continue
                    val aid = directChildText(depEl, "artifactId") ?: continue
                    val rawVer = directChildText(depEl, "version") ?: continue
                    managedVersions[gid to aid] = rawVer
                }
            }
        }

        val dedup = linkedMapOf<Pair<String, String>, IvyDependency>()
        for (i in 0 until rootChildren.length) {
            val section = rootChildren.item(i) as? Element ?: continue
            if (section.tagName != "dependencies") continue
            val depNodes = section.childNodes
            for (j in 0 until depNodes.length) {
                val depEl = depNodes.item(j) as? Element ?: continue
                if (depEl.tagName != "dependency") continue
                val scope = directChildText(depEl, "scope") ?: "compile"
                if (scope == "test" || scope == "provided") continue
                if (directChildText(depEl, "optional") == "true") continue
                val gid = directChildText(depEl, "groupId") ?: continue
                val aid = directChildText(depEl, "artifactId") ?: continue
                val rawVer = directChildText(depEl, "version") ?: managedVersions[gid to aid] ?: continue
                val ver = if (rawVer.startsWith('[') && rawVer.endsWith(']') && ',' !in rawVer) {
                    rawVer.substring(1, rawVer.length - 1)
                } else {
                    rawVer
                }
                val conf = if (scope == "runtime") "runtime->default" else "compile->default"
                val key = gid to aid
                val existing = dedup[key]
                if (existing == null || (existing.confMapping != "compile->default" && conf == "compile->default")) {
                    dedup[key] = IvyDependency(gid, aid, ver, conf)
                }
            }
        }
        return dedup.values.toList()
    }

    private fun renderIvyXml(
        artifactId: String,
        version: String,
        deps: List<IvyDependency>,
    ): String = buildString {
        appendLine("""<?xml version="1.0" encoding="UTF-8"?>""")
        appendLine("""<ivy-module version="2.0">""")
        appendLine(
            """  <info organisation="${SkikoArtifacts.DEFAULT_GROUP_ID}" module="${xmlEscape(artifactId)}" revision="${xmlEscape(version)}" status="release"/>"""
        )
        appendLine("""  <configurations>""")
        appendLine("""    <conf name="default" visibility="public" extends="runtime,master"/>""")
        appendLine("""    <conf name="master" visibility="public"/>""")
        appendLine("""    <conf name="compile" visibility="public"/>""")
        appendLine("""    <conf name="runtime" visibility="public" extends="compile"/>""")
        appendLine("""  </configurations>""")
        appendLine("""  <publications>""")
        appendLine("""    <artifact name="${xmlEscape(artifactId)}" type="jar" ext="jar" conf="master"/>""")
        appendLine("""  </publications>""")
        if (deps.isNotEmpty()) {
            appendLine("""  <dependencies>""")
            for (dep in deps) {
                appendLine(
                    """    <dependency org="${xmlEscape(dep.groupId)}" name="${xmlEscape(dep.artifactId)}" rev="${xmlEscape(dep.version)}" conf="${xmlEscape(dep.confMapping)}"/>"""
                )
            }
            appendLine("""  </dependencies>""")
        } else {
            appendLine("""  <dependencies/>""")
        }
        appendLine("""</ivy-module>""")
    }

    private fun parseXml(file: File): Element = DocumentBuilderFactory.newInstance().apply {
        setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
        setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "")
        setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "")
    }.newDocumentBuilder().parse(file).documentElement

    private fun directChildText(parent: Element, tag: String): String? {
        val nodes = parent.childNodes
        for (i in 0 until nodes.length) {
            val node = nodes.item(i) as? Element ?: continue
            if (node.tagName == tag) return node.textContent.trim()
        }
        return null
    }

    private fun sha256Hex(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(8192)
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                digest.update(buf, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun xmlEscape(value: String): String =
        value.replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")
            .replace("\"", "&quot;")
            .replace("'", "&apos;")

    companion object {
        private const val AWT_RUNTIME_MARKER = "-awt-runtime-"
    }
}
