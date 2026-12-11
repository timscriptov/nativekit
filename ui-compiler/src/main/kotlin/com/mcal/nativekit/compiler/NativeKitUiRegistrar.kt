package com.mcal.nativekit.compiler

import org.jetbrains.kotlin.backend.common.extensions.IrGenerationExtension
import org.jetbrains.kotlin.compiler.plugin.CompilerPluginRegistrar
import org.jetbrains.kotlin.compiler.plugin.CommandLineProcessor
import org.jetbrains.kotlin.compiler.plugin.AbstractCliOption
import org.jetbrains.kotlin.compiler.plugin.CliOption
import org.jetbrains.kotlin.compiler.plugin.CliOptionProcessingException
import org.jetbrains.kotlin.compiler.plugin.ExperimentalCompilerApi
import org.jetbrains.kotlin.config.CompilerConfiguration
import org.jetbrains.kotlin.config.CompilerConfigurationKey

internal val SOURCE_ROOT = CompilerConfigurationKey.create<String>("NativeKit source root")
internal val MODULE_KEY = CompilerConfigurationKey.create<String>("NativeKit module key")

@OptIn(ExperimentalCompilerApi::class)
public class NativeKitUiCommandLineProcessor : CommandLineProcessor {
    override val pluginId: String = "com.mcal.nativekit.ui.compiler"
    override val pluginOptions: Collection<CliOption> = listOf(
        CliOption("source-root", "absolute-path", "Canonical project source root", required = false),
        CliOption("module-key", "group:name", "Stable project module identity", required = false),
    )
    override fun processOption(option: AbstractCliOption, value: String, configuration: CompilerConfiguration) {
        when (option.optionName) {
            "source-root" -> configuration.put(SOURCE_ROOT, value)
            "module-key" -> configuration.put(MODULE_KEY, value)
            else -> throw CliOptionProcessingException("Unknown NativeKit UI option: ${option.optionName}")
        }
    }
}

@OptIn(ExperimentalCompilerApi::class)
public class NativeKitUiRegistrar : CompilerPluginRegistrar() {
    override val pluginId: String = "com.mcal.nativekit.ui.compiler"
    override val supportsK2: Boolean = true
    override fun ExtensionStorage.registerExtensions(configuration: CompilerConfiguration) {
        IrGenerationExtension.registerExtension(NativeKitUiIrExtension(configuration.get(SOURCE_ROOT), configuration.get(MODULE_KEY)))
    }
}
