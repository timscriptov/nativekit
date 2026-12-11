package com.mcal.nativekit.compiler

import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.net.URLClassLoader
import java.nio.file.Files
import kotlin.test.*
import org.jetbrains.kotlin.cli.common.ExitCode
import org.jetbrains.kotlin.cli.jvm.K2JVMCompiler

/** Compiler-execution fixtures with a tiny instrumented bridge. The SDK's real
 * scene/lifecycle semantics need separate Native and Wasm runtime tests. */
class CompilerIntegrationTest {
    private val api = """
        package com.mcal.ui.runtime
        @Target(AnnotationTarget.FUNCTION, AnnotationTarget.TYPE, AnnotationTarget.TYPE_PARAMETER, AnnotationTarget.PROPERTY_GETTER)
        @Retention(AnnotationRetention.BINARY)
        annotation class Composable
        @Composable inline fun <T> key(vararg keys: Any?, block: @Composable () -> T): T = error("compiler required")
    """.trimIndent()
    private val bridge = """
        package com.mcal.ui.runtime.internal
        import com.mcal.ui.runtime.Composable
        val events = mutableListOf<String>()
        val stack = mutableListOf<Long>()
        inline fun <T> callGroup(id: Long, block: @Composable () -> T): T {
            events += "enter:${'$'}id"; stack += id
            var success = true
            try { return block() } catch (failure: Throwable) { success = false; throw failure }
            finally { stack.removeAt(stack.lastIndex); events += "leave:${'$'}success" }
        }
        inline fun <T> keyGroup(id: Long, keys: Array<out Any?>, block: @Composable () -> T): T {
            events += "key:${'$'}{keys.joinToString()}"; stack += id
            var success = true
            try { return block() } catch (failure: Throwable) { success = false; throw failure }
            finally { stack.removeAt(stack.lastIndex); events += "keyLeave:${'$'}success" }
        }
        fun <T> invokeContent(block: @Composable () -> T): T = block()
    """.trimIndent()
    private val fixtures = """
        package fixture
        import com.mcal.ui.runtime.*
        import com.mcal.ui.runtime.internal.*
        @Composable fun emit(value: String): String { events += "value:${'$'}value:${'$'}{stack.last()}"; return value }
        @Composable fun scene(show: Boolean) { if (show) emit("A"); emit("B") }
        @Composable fun extracted(): Int { val nested: @Composable () -> String = { emit("N") }; nested(); return 41 }
        @Composable fun keyed(values: List<Int>): Int { for (n in values) key(n) { emit("K${'$'}n") }; return 42 }
        @Composable fun nonLocal(): Int { key("return") { return 73 } }
        @Composable fun fail(): Nothing = error("expected")
        fun side(): String { events += "argument"; return "S" }
        fun runFixture(): String {
            events.clear(); invokeContent { scene(true); scene(false); extracted(); keyed(listOf(2, 1)); keyed(listOf(1, 2)); events += "result:${'$'}{nonLocal()}"; emit(side()); try { fail() } catch (_: IllegalStateException) {} }
            return events.joinToString("|")
        }
    """.trimIndent()

    private fun compile(body: String): Pair<ExitCode, Pair<String, java.io.File>> {
        val directory = Files.createTempDirectory("nativekit-compiler-test").toFile()
        val sources = listOf("Api.kt" to api, "Bridge.kt" to bridge, "Fixture.kt" to body).map { (name, value) ->
            directory.resolve(name).apply { writeText(value) }
        }
        val output = directory.resolve("classes").apply { mkdirs() }
        val stdlib = java.io.File(Unit::class.java.protectionDomain.codeSource.location.toURI())
        val diagnostics = ByteArrayOutputStream()
        val code = PrintStream(diagnostics).use { stream ->
            K2JVMCompiler().exec(stream, "-no-stdlib", "-no-reflect", "-classpath", stdlib.absolutePath,
                "-Xplugin=" + checkNotNull(System.getProperty("nativekit.ui.compiler.jar")), "-d", output.absolutePath,
                *sources.map { it.absolutePath }.toTypedArray())
        }
        return code to (diagnostics.toString(Charsets.UTF_8.name()) to directory)
    }

    @Test fun callsitesKeysGenericReturnsAndExceptionUnwind() {
        val (exit, result) = compile(fixtures)
        try {
            assertEquals(ExitCode.OK, exit, result.first)
            URLClassLoader(arrayOf(result.second.resolve("classes").toURI().toURL()), javaClass.classLoader).use { loader ->
                val trace = loader.loadClass("fixture.FixtureKt").getMethod("runFixture").invoke(null) as String
                assertTrue("key:2" in trace && "key:1" in trace && "key:return" in trace, trace)
                assertTrue("result:73" in trace, trace)
                assertTrue("leave:false" in trace && "keyLeave:true" in trace, trace)
                val b = Regex("value:B:([^|]+)").findAll(trace).map { it.groupValues[1] }.toList()
                assertEquals(2, b.size, trace); assertEquals(b[0], b[1], trace)
                val argument = trace.indexOf("argument|"); assertTrue(argument >= 0 && trace.indexOf("enter:", argument) > argument, trace)
            }
        } finally { result.second.deleteRecursively() }
    }

    @Test fun composableCallsOutsideContextAndInPlainCallbacksAreErrors() {
        val body = """
            package fixture
            import com.mcal.ui.runtime.*
            import com.mcal.ui.runtime.internal.*
            @Composable fun Text() = Unit
            @Composable fun Button(onClick: () -> Unit) = Unit
            fun wrong() { Text() }
            @Composable fun wrongCallback() { Button(onClick = { Text() }) }
        """.trimIndent()
        val (exit, result) = compile(body)
        try {
            assertNotEquals(ExitCode.OK, exit, result.first)
            assertTrue(result.first.contains("only allowed in a @Composable context"), result.first)
        } finally { result.second.deleteRecursively() }
    }
}
