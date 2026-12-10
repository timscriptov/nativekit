package com.mcal.platform

/** Stable persistence identity shared by every SDK launcher. Namespace identifies app/account scope;
 * use an opaque non-secret value and create a fresh window when that scope changes.
 */
public data class ApplicationIdentity(public val applicationId:String,public val assetNamespace:String) {
    init {
        require(applicationId.length in 1..128 && applicationId.matches(Regex("[A-Za-z][A-Za-z0-9._-]*")) && !applicationId.endsWith('.')) { "A portable stable applicationId is required" }
        val reserved=setOf("CON","PRN","AUX","NUL","CONIN$","CONOUT$")+(1..9).flatMap{listOf("COM$it","LPT$it")}
        require(applicationId.substringBefore('.').uppercase() !in reserved) { "applicationId uses a reserved storage name" }
        require(assetNamespace.length in 1..1024 && assetNamespace.isNotBlank() && assetNamespace.none{it.code in 0..31||it.code in 127..159||it=='\u2028'||it=='\u2029'} && assetNamespace.encodeToByteArray(throwOnInvalidSequence=true).size<=1024) { "An explicit bounded asset/account namespace is required" }
    }
    override fun toString():String="ApplicationIdentity(applicationId=$applicationId, assetNamespace=<redacted>)"
}

/** SDK-generated launchers provide the package identity once. Common app/account identity wins
 * when its app ID matches; a mismatch is rejected before any OS/device resource is created.
 */
public fun NativeKitApplication.withIdentity(generated:ApplicationIdentity):NativeKitApplication {
    val explicit=identity
    require(explicit==null||explicit.applicationId==generated.applicationId) { "Generated and common applicationId must match" }
    val selected=explicit ?: generated
    if(this is IdentifiedApplication && identity==selected)return this
    return IdentifiedApplication(this,selected)
}
private class IdentifiedApplication(private val delegate:NativeKitApplication,override val identity:ApplicationIdentity):NativeKitApplication {
    override fun create(window:ApplicationWindow){delegate.create(window)}
    override fun closed(){delegate.closed()}
}
internal fun NativeKitApplication.requireIdentity():ApplicationIdentity = identity ?: throw IllegalArgumentException(
    "NativeKit requires ApplicationIdentity before startup: override NativeKitApplication.identity or use application.withIdentity(ApplicationIdentity(applicationId, assetNamespace))",
)
