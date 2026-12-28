package org.jetbrains.skiko

import org.junit.AssumptionViolatedException
import org.junit.Test
import java.io.File
import java.nio.file.Files
import kotlin.test.assertTrue

class KtlintTest {
    @Test
    fun `lint Kotlin files added on master compared with upstream`() {
        val workingDirectory = File(System.getProperty("user.dir"))
        val repository =
            generateSequence(workingDirectory.absoluteFile) { it.parentFile }
                .firstOrNull { it.resolve(".git").exists() }
                ?: throw AssumptionViolatedException("No Git checkout was found")
        val report = repository.resolve("build/reports/ktlint/ktlint.txt")
        Files.createDirectories(report.parentFile.toPath())

        val ktlint = findKtlint() ?: skip(report, "ktlint executable was not found in PATH")
        val upstreamCandidates = listOf("refs/heads/upstream", "refs/remotes/upstream/master")
        val (upstreamRef, upstreamCommit) =
            upstreamCandidates
                .firstNotNullOfOrNull { ref ->
                    git(repository, "for-each-ref", "--format=%(refname) %(objectname)", ref)
                        .decodeToString()
                        .lineSequence()
                        .firstOrNull { it.startsWith("$ref ") }
                        ?.let { ref to it.substringAfter(' ') }
                }
                ?: skip(report, "Local upstream branch or upstream/master was not found")
        val master = git(repository, "rev-parse", "--verify", "refs/heads/master^{commit}")
        val masterCommit = master.decodeToString().trim()

        report.writeText("Comparing $upstreamRef ($upstreamCommit) with master ($masterCommit)\n")

        // Detect renames before selecting Kotlin paths so renames across extensions are excluded.
        val addedPaths =
            git(
                repository,
                "diff",
                "--no-ext-diff",
                "--no-textconv",
                "--find-renames",
                "--diff-filter=A",
                "--name-only",
                "-z",
                upstreamCommit,
                masterCommit,
                "--",
            )
        val addedFiles =
            addedPaths
                .decodeToString()
                .split('\u0000')
                .filter { it.endsWith(".kt") || it.endsWith(".kts") }
        if (addedFiles.isEmpty()) {
            report.appendText("No added Kotlin files were found.\n")
            return
        }

        val failures = mutableListOf<String>()
        for (path in addedFiles) {
            report.appendText("\nChecking $path\n")
            val source = git(repository, "cat-file", "blob", "$masterCommit:$path")
            val process =
                ProcessBuilder(ktlint.path, "--relative", "--stdin", "--stdin-path=$path")
                    .directory(repository)
                    .redirectErrorStream(true)
                    .redirectOutput(ProcessBuilder.Redirect.appendTo(report))
                    .start()
            val exitCode =
                try {
                    process.outputStream.use { it.write(source) }
                    process.waitFor()
                } finally {
                    process.destroy()
                }
            if (exitCode != 0) {
                report.appendText("ktlint exited with code $exitCode\n")
                failures += "$path (exit code $exitCode)"
            }
        }

        assertTrue(failures.isEmpty(), "ktlint failed for ${failures.joinToString()}. See ${report.path}")
    }

    private fun findKtlint(): File? {
        val names = if (File.separatorChar == '\\') listOf("ktlint.exe", "ktlint") else listOf("ktlint")
        return System
            .getenv("PATH")
            .orEmpty()
            .splitToSequence(File.pathSeparatorChar)
            .filter { it.isNotEmpty() }
            .flatMap { directory -> names.asSequence().map { File(directory, it).absoluteFile } }
            .firstOrNull { it.isFile && it.canExecute() }
    }

    private fun git(
        repository: File,
        vararg arguments: String,
    ): ByteArray {
        val process =
            ProcessBuilder("git", *arguments)
                .directory(repository)
                .redirectError(ProcessBuilder.Redirect.INHERIT)
                .start()
        val output = process.inputStream.use { it.readBytes() }
        val exitCode = process.waitFor()
        check(exitCode == 0) {
            "git ${arguments.joinToString(" ")} exited with code $exitCode"
        }
        return output
    }

    private fun skip(
        report: File,
        reason: String,
    ): Nothing {
        report.writeText("SKIP - $reason\n")
        throw AssumptionViolatedException(reason)
    }
}
