package com.mcal.nativekit.compiler

import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.net.URLClassLoader
import java.nio.file.Files
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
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

    private fun compile(body: String, extra: Map<String, String> = emptyMap(), module: String = "fixture:ui",
                        dependency: java.io.File? = null, includeApi: Boolean = true): Pair<ExitCode, Pair<String, java.io.File>> {
        val directory = Files.createTempDirectory("nativekit-compiler-test").toFile()
        val sources = ((if (includeApi) listOf("Api.kt" to api, "Bridge.kt" to bridge) else emptyList()) +
            listOf("Fixture.kt" to body) + extra.toList()).map { (name, value) ->
            directory.resolve(name).apply { parentFile.mkdirs(); writeText(value) }
        }
        val output = directory.resolve("classes").apply { mkdirs() }
        val stdlib = java.io.File(Unit::class.java.protectionDomain.codeSource.location.toURI())
        val diagnostics = ByteArrayOutputStream()
        val code = PrintStream(diagnostics).use { stream ->
            K2JVMCompiler().exec(stream, "-no-stdlib", "-no-reflect", "-classpath",
                listOfNotNull(stdlib.absolutePath, dependency?.absolutePath).joinToString(java.io.File.pathSeparator),
                "-Xplugin=" + checkNotNull(System.getProperty("nativekit.ui.compiler.jar")), "-d", output.absolutePath,
                "-P", "plugin:com.mcal.nativekit.ui.compiler:source-root=${directory.canonicalPath}",
                "-P", "plugin:com.mcal.nativekit.ui.compiler:module-key=$module",
                *sources.map { it.absolutePath }.toTypedArray())
        }
        return code to (diagnostics.toString(Charsets.UTF_8.name()) to directory)
    }

    @Test fun composableOverrideRetainsContractAcrossLibraryJar() {
        val library = """
            package library
            import com.mcal.ui.runtime.Composable
            interface Renderer { @Composable fun render() }
        """.trimIndent()
        val (libraryExit, libraryResult) = compile(library, module = "fixture:library")
        var consumerDirectory: java.io.File? = null
        var negativeDirectory: java.io.File? = null
        try {
            assertEquals(ExitCode.OK, libraryExit, libraryResult.first)
            val classes = libraryResult.second.resolve("classes")
            val jar = libraryResult.second.resolve("library.jar")
            JarOutputStream(jar.outputStream()).use { out ->
                classes.walkTopDown().filter { it.isFile }.forEach { file ->
                    out.putNextEntry(JarEntry(file.relativeTo(classes).invariantSeparatorsPath))
                    file.inputStream().use { it.copyTo(out) }
                    out.closeEntry()
                }
            }
            val consumer = """
                package consumer
                import library.Renderer
                import com.mcal.ui.runtime.*
                import com.mcal.ui.runtime.internal.*
                class Actual : Renderer { override fun render() { events += "render:${'$'}{stack.last()}"; text() } }
                @Composable fun text() { events += "text" }
                @Composable fun scene() {
                    val actual = Actual()
                    val asInterface: Renderer = actual
                    asInterface.render()
                    actual.render()
                }
                fun runFixture(): String {
                    events.clear(); invokeContent { scene() }; return events.joinToString("|")
                }
            """.trimIndent()
            val (exit, result) = compile(consumer, module = "fixture:consumer", dependency = jar, includeApi = false)
            consumerDirectory = result.second
            assertEquals(ExitCode.OK, exit, result.first)
            URLClassLoader(arrayOf(result.second.resolve("classes").toURI().toURL(), jar.toURI().toURL()), javaClass.classLoader).use { loader ->
                val trace = loader.loadClass("consumer.FixtureKt").getMethod("runFixture").invoke(null) as String
                val renders = trace.split('|').filter { it.startsWith("render:") }
                assertEquals(2, renders.size, trace)
                assertNotEquals(renders[0], renders[1], trace)
                assertEquals(2, trace.split('|').count { it == "text" }, trace)
            }
            val invalid = """
                package consumer
                import library.Renderer
                class Actual : Renderer { override fun render() {} }
                fun button(onClick: () -> Unit) {}
                fun wrong() { button { Actual().render() } }
            """.trimIndent()
            val (invalidExit, invalidResult) = compile(invalid, module = "fixture:consumer", dependency = jar, includeApi = false)
            negativeDirectory = invalidResult.second
            assertNotEquals(ExitCode.OK, invalidExit, invalidResult.first)
            assertTrue(invalidResult.first.contains("only allowed in a @Composable context"), invalidResult.first)
        } finally {
            negativeDirectory?.deleteRecursively()
            consumerDirectory?.deleteRecursively()
            libraryResult.second.deleteRecursively()
        }
    }

    @Test fun sourcePathsAndModuleKeysAreStableAcrossCheckoutLocations() {
        val body = """
            package fixture
            import com.mcal.ui.runtime.*
            import com.mcal.ui.runtime.internal.*
            @Composable fun emit() { events += "site:${'$'}{stack.last()}" }
        """.trimIndent()
        fun source(name: String, facade: String) = """
            @file:JvmName("$facade")
            package fixture
            import com.mcal.ui.runtime.*
            import com.mcal.ui.runtime.internal.*
            @Composable private fun same() { emit() }
            fun $name() { invokeContent { same() } }
        """.trimIndent()
        fun ids(module: String): List<String> {
            val (exit, result) = compile(body, mapOf("one/Foo.kt" to source("first", "OneFoo"), "two/Foo.kt" to source("other", "TwoFoo")), module)
            try {
                assertEquals(ExitCode.OK, exit, result.first)
                URLClassLoader(arrayOf(result.second.resolve("classes").toURI().toURL()), javaClass.classLoader).use { loader ->
                    // Same facade basename in one package is illegal on the JVM;
                    // inspect the generated traces through distinct JVM names.
                    val a = loader.loadClass("fixture.OneFoo").getMethod("first")
                    val b = loader.loadClass("fixture.TwoFoo").getMethod("other")
                    a.invoke(null); b.invoke(null)
                    val events = loader.loadClass("com.mcal.ui.runtime.internal.BridgeKt").getMethod("getEvents").invoke(null) as List<*>
                    return events.filterIsInstance<String>().filter { it.startsWith("site:") }
                }
            } finally { result.second.deleteRecursively() }
        }
        val first = ids("group:one")
        assertEquals(2, first.size)
        assertNotEquals(first[0], first[1])
        assertEquals(first, ids("group:one"))
        val other = ids("group:two")
        assertTrue(first.zip(other).all { (a, b) -> a != b })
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

    @Test fun composableOverrideIsGroupedThroughInterfaceAndConcreteDispatch() {
        val body = """
            package fixture
            import com.mcal.ui.runtime.*
            import com.mcal.ui.runtime.internal.*
            interface Renderer { @Composable fun render() }
            abstract class Base : Renderer { abstract override fun render() }
            class Actual : Base() {
                override fun render() { events += "render:${'$'}{stack.last()}"; text() }
            }
            @Composable fun text() { events += "text" }
            @Composable fun scene() {
                val concrete = Actual()
                val indirect: Renderer = concrete
                indirect.render()
                concrete.render()
            }
            fun runFixture(): String {
                events.clear(); invokeContent { scene() }; return events.joinToString("|")
            }
        """.trimIndent()
        val (exit, result) = compile(body)
        try {
            assertEquals(ExitCode.OK, exit, result.first)
            URLClassLoader(arrayOf(result.second.resolve("classes").toURI().toURL()), javaClass.classLoader).use { loader ->
                val trace = loader.loadClass("fixture.FixtureKt").getMethod("runFixture").invoke(null) as String
                val renders = trace.split('|').filter { it.startsWith("render:") }
                assertEquals(2, renders.size, trace)
                assertNotEquals(renders[0], renders[1], trace)
                assertEquals(2, trace.split('|').count { it == "text" }, trace)
            }
        } finally { result.second.deleteRecursively() }
    }

    @Test fun composableOverrideIsRejectedInPlainCallback() {
        val body = """
            package fixture
            import com.mcal.ui.runtime.*
            interface Renderer { @Composable fun render() }
            class Actual : Renderer { override fun render() {} }
            fun button(onClick: () -> Unit) {}
            fun wrong() { button { Actual().render() } }
        """.trimIndent()
        val (exit, result) = compile(body)
        try {
            assertNotEquals(ExitCode.OK, exit, result.first)
            assertTrue(result.first.contains("only allowed in a @Composable context"), result.first)
        } finally { result.second.deleteRecursively() }
    }

    @Test fun kotlinEvaluationOrderAndInlineControlFlowArePreserved() {
        val body = """
            package fixture
            import com.mcal.ui.runtime.*
            import com.mcal.ui.runtime.internal.*
            fun evaluated(label: String): String { events += "eval:${'$'}label"; return label }
            class Widget {
                @Composable fun render(first: String, second: String, third: String = evaluated("default")) {
                    events += "render:${'$'}first,${'$'}second,${'$'}third"
                }
            }
            fun receiver(): Widget { events += "eval:receiver"; return Widget() }
            @Composable fun escape(): Int {
                listOf(1, 2, 3).forEach { n ->
                    events += "loop:${'$'}n"
                    if (n == 2) return 27
                    receiver().render("loop", "body", "explicit")
                }
                return 0
            }
            fun runFixture(): String {
                events.clear()
                invokeContent {
                    receiver().render(second = evaluated("second"), first = evaluated("first"))
                    events += "escaped:${'$'}{escape()}"
                }
                return events.joinToString("|")
            }
        """.trimIndent()
        val (exit, result) = compile(body)
        try {
            assertEquals(ExitCode.OK, exit, result.first)
            URLClassLoader(arrayOf(result.second.resolve("classes").toURI().toURL()), javaClass.classLoader).use { loader ->
                val trace = loader.loadClass("fixture.FixtureKt").getMethod("runFixture").invoke(null) as String
                val events = trace.split('|')
                assertEquals(listOf("eval:receiver", "eval:second", "eval:first", "eval:default", "eval:receiver"),
                    events.filter { it.startsWith("eval:") }, trace)
                assertTrue("render:first,second,default" in events, trace)
                assertTrue("escaped:27" in events, trace)
                assertEquals(listOf("loop:1", "loop:2"), events.filter { it.startsWith("loop:") }, trace)
            }
        } finally { result.second.deleteRecursively() }
    }
}
