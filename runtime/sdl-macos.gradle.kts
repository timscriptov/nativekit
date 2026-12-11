import groovy.json.JsonOutput
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URI
import java.security.MessageDigest
import java.util.Properties
import javax.inject.Inject
import org.gradle.api.publish.maven.MavenPublication
import org.gradle.api.publish.PublishingExtension
import org.gradle.process.ExecOperations
import org.gradle.work.DisableCachingByDefault

fun sdlHash(file: File): String {
    val digest=MessageDigest.getInstance("SHA-256")
    file.inputStream().buffered().use { input -> val bytes=ByteArray(65536); while(true) {
        val n=input.read(bytes); if(n<0)break; digest.update(bytes,0,n)
    } }
    return digest.digest().joinToString(""){"%02x".format(it)}
}

@DisableCachingByDefault(because="Depends on the local macOS SDK and Xcode toolchain")
abstract class BuildMacSdl : DefaultTask() {
    @get:InputFile @get:PathSensitive(PathSensitivity.NONE) abstract val archive: RegularFileProperty
    @get:Input abstract val sourceSha: Property<String>
    @get:Input abstract val sourceUrl: Property<String>
    @get:Input abstract val sourceVersion: Property<String>
    @get:OutputDirectory abstract val destination: DirectoryProperty
    @get:Inject abstract val runner: ExecOperations

    private fun hash(file: File): String {
        val digest=MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered().use { input -> val bytes=ByteArray(65536); while(true) {
            val n=input.read(bytes);if(n<0)break;digest.update(bytes,0,n)
        } }
        return digest.digest().joinToString(""){"%02x".format(it)}
    }

    private fun execute(vararg args: String): String {
        val result=ByteArrayOutputStream()
        runner.exec { commandLine(*args); standardOutput=result }
        return result.toString(Charsets.UTF_8).trim()
    }
    @TaskAction fun build() {
        check(System.getProperty("os.name").startsWith("Mac",true)){"SDL macOS source build requires macOS and Xcode"}
        val source=archive.get().asFile
        check(hash(source)==sourceSha.get()){ "SDL source archive checksum mismatch" }
        val xcode=execute("xcodebuild","-version")
        val cmake=execute("cmake","--version").lineSequence().first()
        val dir=temporaryDir.resolve("source").apply{deleteRecursively();mkdirs()}
        project.copy { from(project.tarTree(project.resources.gzip(source))); into(dir) }
        val root=dir.resolve("SDL2-${sourceVersion.get()}")
        check(root.resolve("CMakeLists.txt").isFile && root.resolve("LICENSE.txt").isFile){"Unexpected SDL source archive"}
        val build=temporaryDir.resolve("build").apply{deleteRecursively();mkdirs()}
        val install=temporaryDir.resolve("install").apply{deleteRecursively();mkdirs()}
        execute("cmake","-S",root.absolutePath,"-B",build.absolutePath,
            "-DCMAKE_BUILD_TYPE=Release","-DCMAKE_OSX_ARCHITECTURES=arm64;x86_64",
            "-DCMAKE_OSX_DEPLOYMENT_TARGET=11.0","-DCMAKE_INSTALL_PREFIX=${install.absolutePath}",
            "-DSDL_SHARED=ON","-DSDL_STATIC=OFF","-DSDL_TEST=OFF","-DSDL_FRAMEWORK=OFF")
        execute("cmake","--build",build.absolutePath,"--parallel","2")
        execute("cmake","--install",build.absolutePath)
        val built=install.resolve("lib/libSDL2.dylib")
        check(built.isFile){"SDL CMake install did not produce the shared library"}
        val out=destination.get().asFile.apply{deleteRecursively();mkdirs()}
        val lib=out.resolve("lib/libSDL2.dylib").also{it.parentFile.mkdirs();built.copyTo(it)}
        execute("install_name_tool","-id","@rpath/libSDL2.dylib",lib.absolutePath)
        execute("codesign","--force","--sign","-",lib.absolutePath)
        execute("codesign","--verify","--strict",lib.absolutePath)
        val architectures=execute("lipo","-archs",lib.absolutePath).split(Regex("\\s+")).toSet()
        check(architectures==setOf("arm64","x86_64")){"SDL dylib must contain arm64 and x86_64: $architectures"}
        for(arch in architectures) {
            val id=execute("otool","-arch",arch,"-D",lib.absolutePath).lineSequence().drop(1).map(String::trim).filter(String::isNotEmpty).toList()
            check(id==listOf("@rpath/libSDL2.dylib")){"Unexpected SDL install name for $arch: $id"}
        }
        val builds=execute("xcrun","vtool","-show-build",lib.absolutePath)
        val minimums=Regex("(?m)^\\s*minos\\s+(\\S+)").findAll(builds).map{it.groupValues[1]}.toList()
        check(minimums.size==2 && minimums.all{it=="11.0"}){"SDL slices must both target macOS 11.0: $minimums"}
        val links=execute("otool","-L",lib.absolutePath).lineSequence().map(String::trim)
            .filter{it.contains(" (compatibility version ")}.map{it.substringBefore(" (compatibility version ")}.toList()
        check(links.isNotEmpty() && links.all{it=="@rpath/libSDL2.dylib" || it.startsWith("/usr/lib/") || it.startsWith("/System/Library/")}){"Unexpected SDL dependency: $links"}
        root.resolve("LICENSE.txt").copyTo(out.resolve("LICENSE.txt"))
        out.resolve("runtime.properties").writeText("name=SDL2\nversion=${sourceVersion.get()}\nsource=${sourceUrl.get()}\nsource.sha256=${sourceSha.get()}\ninstallName=@rpath/libSDL2.dylib\n")
        out.resolve("licenses/build-manifest.json").also{it.parentFile.mkdirs()}.writeText(JsonOutput.prettyPrint(JsonOutput.toJson(mapOf(
            "sourceUrl" to sourceUrl.get(),"sourceSha256" to sourceSha.get(),"sourceVersion" to sourceVersion.get(),
            "xcode" to xcode,"cmake" to cmake,"architectures" to architectures.sorted(),"minimumMacOS" to "11.0",
            "installName" to "@rpath/libSDL2.dylib","dependencies" to links,"dylibSha256" to hash(lib)
        )))+"\n")
    }
}

val sdlPins=Properties().apply{file("native-artifacts.properties").inputStream().use(::load)}
val sdlSourceUrl=requireNotNull(sdlPins.getProperty("sdlMacOS.source.url"))
val sdlSourceSha=requireNotNull(sdlPins.getProperty("sdlMacOS.source.sha256"))
val sdlSourceVersion=requireNotNull(sdlPins.getProperty("sdlMacOS.source.version"))
val checkMacSdlHost=tasks.register("checkMacSdlBuildHost") {
    doLast { check(System.getProperty("os.name").startsWith("Mac",true)){"Building the macOS SDL artifact requires macOS with Xcode and CMake"} }
}
val fetchMacSdlSource=tasks.register("fetchMacSdlSource") {
    dependsOn(checkMacSdlHost)
    val output=layout.buildDirectory.file("downloads/SDL2-$sdlSourceVersion.tar.gz")
    inputs.property("url",sdlSourceUrl);inputs.property("sha256",sdlSourceSha);outputs.file(output)
    outputs.upToDateWhen { output.get().asFile.let{it.isFile && sdlHash(it)==sdlSourceSha} }
    doLast {
        val file=output.get().asFile;file.parentFile.mkdirs()
        val temp=File(file.parentFile,file.name+".download")
        val uri=URI.create(sdlSourceUrl);check(uri.scheme=="https")
        val connection=uri.toURL().openConnection() as HttpURLConnection
        connection.connectTimeout=30000;connection.readTimeout=60000
        try {
            check(connection.responseCode==200 && connection.url.protocol=="https"){"SDL source download failed or left HTTPS"}
            connection.inputStream.use { input -> temp.outputStream().use { out ->
                val bytes=ByteArray(65536);var total=0L
                while(true){val n=input.read(bytes);if(n<0)break;total+=n;check(total<=32L*1024*1024);out.write(bytes,0,n)}
            } }
            check(sdlHash(temp)==sdlSourceSha){"SDL source SHA-256 mismatch"}
            java.nio.file.Files.move(temp.toPath(),file.toPath(),java.nio.file.StandardCopyOption.REPLACE_EXISTING)
        } finally {connection.disconnect();temp.delete()}
    }
}
val buildMacSdl=tasks.register<BuildMacSdl>("buildMacSdlRuntime") {
    dependsOn(fetchMacSdlSource)
    outputs.upToDateWhen { false }
    archive.set(layout.buildDirectory.file("downloads/SDL2-$sdlSourceVersion.tar.gz"))
    sourceSha.set(sdlSourceSha);sourceUrl.set(sdlSourceUrl);sourceVersion.set(sdlSourceVersion)
    destination.set(layout.buildDirectory.dir("sdl-macos/staged"))
}
val macSdlZip=tasks.register<Zip>("macSdlRuntimeZip") {
    dependsOn(buildMacSdl);from(buildMacSdl.flatMap{it.destination})
    archiveBaseName.set("runtime-sdl2-macos");archiveVersion.set(project.version.toString())
    destinationDirectory.set(layout.buildDirectory.dir("distributions"))
    isPreserveFileTimestamps=false;isReproducibleFileOrder=true
}
if(providers.gradleProperty("nativekit.publishMacSdl").orNull=="true") {
    extensions.configure<PublishingExtension> {
        publications.create<MavenPublication>("sdl2MacOS") {
            artifactId="runtime-sdl2-macos";artifact(macSdlZip)
            pom { name.set("SDL2 runtime for NativeKit macOS");description.set("SDL2 source build for macOS arm64 and x86_64") }
        }
    }
}
