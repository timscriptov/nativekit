plugins { id("com.mcal.nativekit.application") version "0.1.0-alpha.18" }
nativekit {
    applicationFactory.set("com.mcal.sample.HelloApplication")
    applicationId.set("com.mcal.nativekit.hello")
    label.set("NativeKit Hello")
    androidAbis.set(setOf("arm64-v8a", "x86_64"))
}
