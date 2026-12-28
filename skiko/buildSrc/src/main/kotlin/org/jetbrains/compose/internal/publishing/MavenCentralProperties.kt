package org.jetbrains.compose.internal.publishing

import org.gradle.api.Project
import org.gradle.api.provider.Provider

/**
 * Lightweight local stub for JetBrains' internal publishing plugin property holder, allowing
 * upstream subproject build scripts (`runtime-publications`, `skiko-platform`, `skiko-ganesh`,
 * `skiko-graphite`, `skiko-skottie`, etc.) to remain unmodified without fetching private
 * JetBrains Maven artifacts.
 */
class MavenCentralProperties(project: Project) {
    val signArtifacts: Boolean = false
    val signArtifactsKey: Provider<String> = project.providers.provider { "" }
    val signArtifactsPassword: Provider<String> = project.providers.provider { "" }
    val user: Provider<String> = project.providers.provider { "" }
    val password: Provider<String> = project.providers.provider { "" }
    val publishAfterUploading: Provider<Boolean> = project.providers.provider { false }
}
