@file:OptIn(org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI::class)
package com.mcal.nativekit.compiler

import java.security.MessageDigest
import java.io.File
import org.jetbrains.kotlin.backend.common.IrElementTransformerVoidWithContext
import org.jetbrains.kotlin.backend.common.extensions.IrGenerationExtension
import org.jetbrains.kotlin.backend.common.extensions.IrPluginContext
import org.jetbrains.kotlin.backend.common.lower.DeclarationIrBuilder
import org.jetbrains.kotlin.cli.common.messages.CompilerMessageLocation
import org.jetbrains.kotlin.cli.common.messages.CompilerMessageSeverity
import org.jetbrains.kotlin.descriptors.DescriptorVisibilities
import org.jetbrains.kotlin.ir.IrStatement
import org.jetbrains.kotlin.ir.builders.*
import org.jetbrains.kotlin.ir.builders.declarations.buildFun
import org.jetbrains.kotlin.ir.declarations.*
import org.jetbrains.kotlin.ir.expressions.*
import org.jetbrains.kotlin.ir.expressions.impl.IrFunctionExpressionImpl
import org.jetbrains.kotlin.ir.symbols.IrSimpleFunctionSymbol
import org.jetbrains.kotlin.ir.types.typeWith
import org.jetbrains.kotlin.ir.util.*
import org.jetbrains.kotlin.name.CallableId
import org.jetbrains.kotlin.name.FqName
import org.jetbrains.kotlin.name.Name

private val composable = FqName("com.mcal.ui.runtime.Composable")
private const val KEY = "com.mcal.ui.runtime.key"
private const val INTERNAL = "com.mcal.ui.runtime.internal"

internal class NativeKitUiIrExtension(private val sourceRoot: String?, private val moduleKey: String?) : IrGenerationExtension {
    override fun generate(moduleFragment: IrModuleFragment, pluginContext: IrPluginContext) {
        val root = sourceRoot?.let(::File)
        if (root == null || !root.isAbsolute || !root.isDirectory || moduleKey.isNullOrBlank()) {
            pluginContext.messageCollector.report(CompilerMessageSeverity.ERROR,
                "NativeKit UI compiler requires an absolute existing source-root and a nonempty module-key")
            return
        }
        moduleFragment.transformChildren(CompositionTransformer(pluginContext, root.canonicalFile, moduleKey), null)
    }
}

private class CompositionTransformer(private val context: IrPluginContext, private val root: File, private val moduleKey: String) : IrElementTransformerVoidWithContext() {
    private val allowedLambdas = mutableSetOf<IrSimpleFunction>()
    private val sites = mutableMapOf<Long, String>()
    private val helperPackage = FqName(INTERNAL)

    private fun helper(name: String, expression: IrExpression): IrSimpleFunctionSymbol? =
        context.referenceFunctions(CallableId(helperPackage, Name.identifier(name))).singleOrNull().also {
            if (it == null) report(expression, "NativeKit UI compiler requires runtime.internal.$name; use matching SDK versions")
        }

    private fun isInternal(): Boolean = currentFile.packageFqName.asString() == INTERNAL
    private fun IrFunction.isComposable(): Boolean {
        val visited = mutableSetOf<IrFunction>()
        fun effective(function: IrFunction): Boolean {
            if (!visited.add(function)) return false
            if (function.hasAnnotation(composable)) return true
            return function is IrSimpleFunction && function.overriddenSymbols.any { effective(it.owner) }
        }
        return effective(this)
    }
    private fun active(): Boolean {
        val function = currentFunction?.irElement as? IrFunction ?: return false
        return function.isComposable() || function in allowedLambdas || isInternal()
    }
    private fun report(expression: IrExpression, text: String) {
        val entry = currentFile.fileEntry
        val offset = expression.startOffset.coerceAtLeast(0)
        context.messageCollector.report(CompilerMessageSeverity.ERROR, text,
            CompilerMessageLocation.create(entry.name, entry.getLineNumber(offset) + 1, entry.getColumnNumber(offset) + 1, null))
    }
    private fun id(expression: IrExpression): Long {
        if (expression.startOffset < 0 || expression.endOffset < 0) {
            report(expression, "NativeKit cannot assign a stable identity to a synthetic composable call")
        }
        val owner = (currentFunction?.irElement as? IrFunction)?.fqNameWhenAvailable?.asString()
            ?: (currentFunction?.irElement as? IrFunction)?.name?.asString() ?: "<file>"
        val file = File(currentFile.fileEntry.name)
        val path = file.canonicalFile.toPath()
        if (!file.isAbsolute || !path.startsWith(root.toPath())) {
            report(expression, "NativeKit composable source must be inside the configured source-root: ${currentFile.fileEntry.name}")
            return 0L
        }
        val relative = root.toPath().relativize(path).toString().replace('\\', '/')
        val identity = "$moduleKey/${currentFile.packageFqName.asString()}/$relative/$owner/${expression.startOffset}/${expression.endOffset}"
        val bytes = MessageDigest.getInstance("SHA-256").digest(identity.toByteArray(Charsets.UTF_8))
        var value = 0L
        for (byte in bytes.take(8)) value = (value shl 8) or (byte.toLong() and 255)
        val previous = sites.putIfAbsent(value, identity)
        check(previous == null || previous == identity) { "NativeKit composable callsite hash collision" }
        return value
    }
    private fun parameterLambda(expression: IrExpression?): IrSimpleFunction? = when (expression) {
        is IrFunctionExpression -> expression.function
        is IrTypeOperatorCall -> parameterLambda(expression.argument)
        is IrBlock -> expression.statements.filterIsInstance<IrFunctionExpression>().lastOrNull()?.function
        else -> null
    }
    private fun markLambdas(call: IrCall) {
        val declaration = call.symbol.owner
        declaration.parameters.forEachIndexed { index, parameter ->
            val expression = call.arguments.getOrNull(index)
            if (parameter.type.hasAnnotation(composable) ||
                (active() && declaration.isInline && !parameter.isNoinline && !parameter.isCrossinline)) {
                parameterLambda(expression)?.let(allowedLambdas::add)
            }
        }
    }
    private fun isComposableCall(call: IrCall): Boolean =
        call.symbol.owner.isComposable() ||
            (call.symbol.owner.name.asString() == "invoke" && call.dispatchReceiver?.type?.hasAnnotation(composable) == true)

    override fun visitVariable(declaration: IrVariable): IrStatement {
        if (declaration.type.hasAnnotation(composable)) {
            parameterLambda(declaration.initializer)?.let(allowedLambdas::add)
        }
        return super.visitVariable(declaration)
    }

    override fun visitFunctionReference(expression: IrFunctionReference): IrExpression {
        if (expression.symbol.owner.isComposable()) {
            report(expression, "NativeKit @Composable function references are not supported yet; use an explicitly typed composable lambda")
        }
        return super.visitFunctionReference(expression)
    }

    override fun visitCall(expression: IrCall): IrExpression {
        markLambdas(expression)
        val call = super.visitCall(expression) as IrCall
        val target = call.symbol.owner.fqNameWhenAvailable?.asString()
        if (target == KEY) {
            if (!active()) {
                report(call, "NativeKit key() must be called from a @Composable context")
                return call
            }
            val owner = currentScope?.scope?.scopeOwnerSymbol ?: return call
            val builder = DeclarationIrBuilder(context, owner, call.startOffset, call.endOffset)
            val keyGroup = helper("keyGroup", call) ?: return call
            val replacement = builder.irCall(keyGroup, call.type)
            replacement.typeArguments[0] = call.type
            replacement.arguments[0] = builder.irLong(id(call))
            replacement.arguments[1] = call.arguments[0]
            replacement.arguments[2] = call.arguments[1]
            return replacement
        }
        if (!isComposableCall(call)) return call
        if (!active()) {
            report(call, "A NativeKit @Composable call is only allowed in a @Composable context")
            return call
        }
        // Bridge implementation is already responsible for its own lifetime and
        // must never recursively wrap itself when the SDK module is compiled.
        if (isInternal()) return call
        val owner = currentScope?.scope?.scopeOwnerSymbol ?: return call
        val builder = DeclarationIrBuilder(context, owner, call.startOffset, call.endOffset)
        val callsite = id(call)
        val callGroup = helper("callGroup", call) ?: return call
        // Prefer the nearest declaration parent (including a getter or local
        // function); a file is the valid parent for top-level initializers.
        val declarationParent = currentDeclarationParent
            ?: (currentFunction?.irElement as? IrDeclarationParent)
            ?: currentFile
        return builder.irBlock(call.startOffset, call.endOffset, resultType = call.type) {
            // Kotlin IR has already made source-order temporaries for named
            // arguments. Keep inline lambdas at the original call so Native and
            // Wasm inliners retain non-local return semantics.
            call.symbol.owner.parameters.forEachIndexed { index, parameter ->
                val argument = call.arguments.getOrNull(index) ?: return@forEachIndexed
                if (!(call.symbol.owner.isInline && !parameter.isNoinline && parameterLambda(argument) != null)) {
                    val temporary = irTemporary(argument, nameHint = "nativekitArgument")
                    call.arguments[index] = irGet(temporary)
                }
            }
            val function = context.irFactory.buildFun {
                name = Name.special("<anonymous>")
                origin = IrDeclarationOrigin.LOCAL_FUNCTION_FOR_LAMBDA
                visibility = DescriptorVisibilities.LOCAL
                returnType = call.type
            }.apply { parent = declarationParent }
            function.body = DeclarationIrBuilder(context, function.symbol, call.startOffset, call.endOffset).irBlockBody {
                +irReturn(call)
            }
            function.body?.patchDeclarationParents(function)
            val lambda = IrFunctionExpressionImpl(call.startOffset, call.endOffset,
                context.irBuiltIns.functionN(0).typeWith(call.type), function, IrStatementOrigin.LAMBDA)
            +irCall(callGroup, call.type).apply {
                typeArguments[0] = call.type
                arguments[0] = irLong(callsite)
                arguments[1] = lambda
            }
        }
    }
}
