package com.mcal.nativekit.gradle

import java.io.File
import java.lang.invoke.MethodType
import java.lang.reflect.Modifier
import java.net.URLClassLoader
import java.nio.file.Files
import javax.tools.ToolProvider
import org.junit.Assume.assumeTrue
import kotlin.test.*

class AndroidTextAbiTest {
    @Test fun packagedSystemHostCompilesAndImplementsTheNativeJniContract() {
        val android = listOfNotNull(System.getenv("ANDROID_HOME"), System.getenv("ANDROID_SDK_ROOT"),
            "${System.getProperty("user.home")}/Android/Sdk").map { File(it, "platforms/android-36/android.jar") }
            .firstOrNull(File::isFile)
        assumeTrue("Android SDK 36 is required to compile the system host", android != null)
        val root = Files.createTempDirectory("nativekit-text-abi-").toFile()
        try {
            val sources = androidHostSources.map { name ->
                File(root, "$name.java").apply {
                    writeBytes(checkNotNull(AndroidTextAbiTest::class.java.getResourceAsStream(
                        "/nativekit/android/com/mcal/nativekit/launcher/$name.java")).use { it.readBytes() })
                }
            }
            val classes = File(root, "classes").apply { mkdirs() }
            val compiler = checkNotNull(ToolProvider.getSystemJavaCompiler())
            val output = java.io.ByteArrayOutputStream()
            assertEquals(0, compiler.run(null, output, output, "-source", "8", "-target", "8",
                "-classpath", android!!.path, "-d", classes.path, *sources.map(File::getPath).toTypedArray()), output.toString())
            URLClassLoader(arrayOf(classes.toURI().toURL(), android.toURI().toURL()), null).use { loader ->
                val host = Class.forName("com.mcal.nativekit.launcher.NativeKitActivity", false, loader)
                assertEquals("android.app.NativeActivity", host.superclass.name)
                val source = File(System.getProperty("nativekit.sourceRoot"),
                    "platform/src/androidNativeMain/kotlin/com/mcal/platform/android/AndroidTextInput.kt").readText()
                val signatures = Regex("\"(nativeKit\\w+)\" to \"([^\"]+)\"").findAll(source)
                    .associate { it.groupValues[1] to it.groupValues[2] }
                assertEquals(12, signatures.size)
                val actual = host.declaredMethods.associate { method ->
                    method.name to MethodType.methodType(method.returnType, method.parameterTypes.toList()).toMethodDescriptorString()
                }
                signatures.forEach { (name, descriptor) -> assertEquals(descriptor, actual[name], name) }
                val capture = File(System.getProperty("nativekit.sourceRoot"),
                    "capture/src/androidNativeMain/kotlin/com/mcal/capture/android/AndroidCapturePermissions.kt").readText()
                val captureSignatures = Regex("\"(nativeKit\\w+)\" to \"([^\"]+)\"").findAll(capture)
                    .associate { it.groupValues[1] to it.groupValues[2] }
                assertEquals(9, captureSignatures.size)
                captureSignatures.forEach { (name, descriptor) -> assertEquals(descriptor, actual[name], name) }
                assertEquals("(JJIII)V", actual["nativeCapturePermissionResult"])
                assertTrue("\"(JJIII)V\".cstr.ptr" in capture)
                mapOf("nativeEdited" to "(JJJLjava/lang/String;IIII)V", "nativeSubmitted" to "(JJ)V").forEach { (name, descriptor) ->
                    assertEquals(descriptor, actual[name], name)
                    val method = host.declaredMethods.single { it.name == name }
                    assertTrue(Modifier.isStatic(method.modifiers) && Modifier.isNative(method.modifiers))
                    assertTrue("\"$descriptor\".cstr.ptr" in source)
                }
            }
        } finally { root.deleteRecursively() }
    }
}
