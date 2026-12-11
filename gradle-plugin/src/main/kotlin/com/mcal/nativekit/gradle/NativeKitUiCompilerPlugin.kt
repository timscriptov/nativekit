package com.mcal.nativekit.gradle

import org.gradle.api.Project
import org.gradle.api.provider.Provider
import org.jetbrains.kotlin.gradle.plugin.KotlinCompilation
import org.jetbrains.kotlin.gradle.plugin.KotlinCompilerPluginSupportPlugin
import org.jetbrains.kotlin.gradle.plugin.SubpluginArtifact
import org.jetbrains.kotlin.gradle.plugin.SubpluginOption

/** Installs the same K2 IR transform in every applicable KMP compilation. */
public class NativeKitUiCompilerPlugin : KotlinCompilerPluginSupportPlugin {
    override fun apply(target: Project) = Unit
    override fun isApplicable(kotlinCompilation: KotlinCompilation<*>): Boolean = true
    override fun getCompilerPluginId(): String = "com.mcal.nativekit.ui.compiler"
    override fun getPluginArtifact(): SubpluginArtifact = SubpluginArtifact(
        groupId = "com.github.timscriptov.nativekit", artifactId = "ui-compiler", version = nativeKitVersion(),
    )
    override fun applyToCompilation(kotlinCompilation: KotlinCompilation<*>): Provider<List<SubpluginOption>> =
        kotlinCompilation.target.project.let { project ->
            project.provider {
                listOf(
                    SubpluginOption("source-root", project.projectDir.canonicalPath),
                    SubpluginOption("module-key", "${project.group}:${project.name}"),
                )
            }
        }
}
