package com.mcal.nativekit.gradle

import org.gradle.testfixtures.ProjectBuilder
import java.io.ByteArrayOutputStream
import java.io.File
import java.lang.invoke.MethodType
import java.lang.reflect.Modifier
import java.net.URLClassLoader
import java.nio.file.Files
import java.util.zip.ZipFile
import javax.tools.ToolProvider
import kotlin.test.*

/** Opt-in SDK gate. These are the Java sources actually emitted by the launcher generator. */
class AndroidHostCompileGateTest {
    @Test fun generatedSystemHostsCompileAgainstInstalledSdkAndMatchJni() {
        val android=File(checkNotNull(System.getProperty("nativekit.androidHostTestJar")))
        assertTrue(android.isAbsolute && android.isFile && android.name=="android.jar")
        ZipFile(android).use { jar ->
            assertNotNull(jar.getEntry("android/app/NativeActivity.class"))
            assertNotNull(jar.getEntry("android/os/Build\$VERSION_CODES.class"))
            assertNotNull(jar.getEntry("android/webkit/WebView.class"))
        }
        val sourceRoot=File(checkNotNull(System.getProperty("nativekit.sourceRoot")))
        val project=ProjectBuilder.builder().build()
        val temporary=Files.createTempDirectory("nativekit-android-host-gate-").toFile()
        try {
            val generator=project.tasks.create("generateAndroidHostGate",GenerateAndroidLauncher::class.java)
            generator.directory.set(File(temporary,"generated"));generator.applicationFactory.set("example.DemoApplication")
            generator.applicationId.set("example.nativekit.test");generator.label.set("NativeKit Host Test")
            generator.camera.set(true);generator.microphone.set(true);generator.notifications.set(true);generator.generate()
            val generated=File(temporary,"generated/java")
            val sourceDirs=listOf("platform/src/androidHost/java","ui/src/androidHost/java","webview/src/androidHost/java","storage/src/androidHost/java").map{File(sourceRoot,it)}
            val expected=linkedMapOf<String,File>()
            for(dir in sourceDirs) {
                assertTrue(dir.isDirectory,"Missing SDK Android source directory: $dir")
                dir.walkTopDown().filter{it.isFile && it.extension=="java"}.forEach { file ->
                    val relative=file.relativeTo(dir).invariantSeparatorsPath
                    assertNull(expected.put(relative,file),"Duplicate packaged host source: $relative")
                }
            }
            assertTrue(expected.size>=9,"SDK Android source inventory is incomplete")
            val actual=generated.walkTopDown().filter{it.isFile && it.extension=="java"}.associateBy{it.relativeTo(generated).invariantSeparatorsPath}
            assertEquals(expected.keys,actual.keys,"Generated host source inventory differs from SDK resources")
            expected.forEach { (name,file) -> assertContentEquals(file.readBytes(),actual.getValue(name).readBytes(),"Stale or omitted packaged host source: $name") }
            val keep=File(temporary,"generated/nativekit-android.pro").readText()
            assertTrue("-keep class com.mcal.storage.NativeKitSecrets" in keep)
            assertTrue("-keep class com.mcal.nativekit.webview.NativeKitWebView" in keep)
            assertTrue("NativeKitAndroid.start" in File(temporary,"generated/kotlin/NativeKitAndroidEntry.kt").readText())

            // Compile-time SDK 35 marker: no replacement Android classes or local stubs.
            val sdkProbe=File(temporary,"NativeKitSdk35Probe.java").apply {
                writeText("final class NativeKitSdk35Probe { int sdk = android.os.Build.VERSION_CODES.VANILLA_ICE_CREAM; }\n")
            }
            val classes=File(temporary,"classes").apply{mkdirs()}
            val compiler=checkNotNull(ToolProvider.getSystemJavaCompiler()) { "A full JDK with JavaCompiler is required" }
            val errors=ByteArrayOutputStream()
            val args=listOf("-proc:none","-source","8","-target","8","-classpath",android.absolutePath,"-d",classes.absolutePath)+actual.values.map(File::getAbsolutePath)+sdkProbe.absolutePath
            assertEquals(0,compiler.run(null,errors,errors,*args.toTypedArray()),"Android SDK host compilation failed:\n${errors.toString(Charsets.UTF_8)}")

            URLClassLoader(arrayOf(classes.toURI().toURL(),android.toURI().toURL()),null).use { loader ->
                fun methods(name:String)=Class.forName(name,false,loader).declaredMethods.associate { method ->
                    method.name to MethodType.methodType(method.returnType,method.parameterTypes.toList()).toMethodDescriptorString()
                }
                val web=methods("com.mcal.nativekit.webview.NativeKitWebView")
                val cpp=File(sourceRoot,"webview/native/android/WebViewAndroid.cpp").readText()
                val activity=methods("com.mcal.nativekit.launcher.NativeKitActivity")
                val activitySources=listOf(
                    "platform/src/androidNativeMain/kotlin/com/mcal/platform/android/AndroidTextInput.kt" to 12,
                    "capture/src/androidNativeMain/kotlin/com/mcal/capture/android/AndroidCapturePermissions.kt" to 9,
                )
                activitySources.forEach { (path,count) ->
                    val native=File(sourceRoot,path).readText()
                    val signatures=Regex("\"(nativeKit\\w+)\" to \"([^\"]+)\"").findAll(native).associate{it.groupValues[1] to it.groupValues[2]}
                    assertEquals(count,signatures.size,"Activity JNI inventory changed: $path")
                    signatures.forEach { (name,signature) -> assertEquals(signature,activity[name],"Activity JNI $name") }
                }
                val table=cpp.substringAfter("const std::pair<const char *,const char *> signatures[]={").substringBefore("};")
                val webJni=Regex("\\{\"([A-Za-z][A-Za-z0-9]*)\",\"(\\([^\"]+)\"}").findAll(table).associate{it.groupValues[1] to it.groupValues[2]}
                assertEquals(14,webJni.size,"WebView native method inventory changed")
                webJni.forEach { (name,signature) -> assertEquals(signature,web[name],"WebView JNI $name") }
                val create="(Landroid/app/Activity;JZLjava/lang/String;)Lcom/mcal/nativekit/webview/NativeKitWebView;"
                assertEquals(create,web["create"]);assertTrue("\"$create\"" in cpp)
                mapOf("navigation" to "(JLjava/lang/String;ZZ)I","event" to "(JIJLjava/lang/String;Ljava/lang/String;DII)V").forEach { (name,signature) ->
                    assertEquals(signature,web[name],"WebView native callback $name")
                    val method=Class.forName("com.mcal.nativekit.webview.NativeKitWebView",false,loader).declaredMethods.single{it.name==name}
                    assertTrue(Modifier.isStatic(method.modifiers) && Modifier.isNative(method.modifiers))
                    assertTrue("\"$signature\"" in cpp)
                }
                val secrets=methods("com.mcal.storage.NativeKitSecrets")
                val storage=File(sourceRoot,"storage/src/androidNativeMain/kotlin/com/mcal/storage/AndroidSecretStorage.kt").readText()
                val storageJni=Regex("\"(get|put|remove|available|errorCode)\" to \"([^\"]+)\"").findAll(storage).associate{it.groupValues[1] to it.groupValues[2]}
                assertEquals(5,storageJni.size,"Secret storage JNI method inventory changed")
                storageJni.forEach { (name,signature) -> assertEquals(signature,secrets[name],"Secret storage JNI $name") }
            }
        } finally {temporary.deleteRecursively()}
    }
}
