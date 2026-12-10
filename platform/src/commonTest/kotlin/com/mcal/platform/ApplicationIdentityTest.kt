package com.mcal.platform
import kotlin.test.*
class ApplicationIdentityTest {
    private class App(override val identity:ApplicationIdentity?=null):NativeKitApplication {
        var closes=0
        override fun create(window:ApplicationWindow){}
        override fun closed(){closes++}
    }
    @Test fun manualStartupNeedsIdentityAndGeneratedFallbackForwardsItsApplication() {
        val app=App();assertFailsWith<IllegalArgumentException>{app.requireIdentity()}
        val generated=ApplicationIdentity("com.example.app-1","public");val configured=app.withIdentity(generated)
        assertEquals(generated,configured.requireIdentity());configured.closed();assertEquals(1,app.closes)
        assertSame(configured,configured.withIdentity(generated))
    }
    @Test fun accountNamespaceWinsOnlyWithinTheSameApplication() {
        val explicit=ApplicationIdentity("com.example.app","opaque-account-2");val app=App(explicit)
        assertEquals(explicit,app.withIdentity(ApplicationIdentity("com.example.app","public")).requireIdentity())
        assertFailsWith<IllegalArgumentException>{app.withIdentity(ApplicationIdentity("com.other.app","public"))}
        assertFalse("opaque-account-2" in explicit.toString())
    }
    @Test fun namesArePortableBoundedAndNeverGetAGlobalFallback() {
        for(id in listOf("","../app","/app","CON","nul.settings","app.","9app","app/name"))assertFailsWith<IllegalArgumentException>{ApplicationIdentity(id,"public")}
        assertEquals("app.9-account_2",ApplicationIdentity("app.9-account_2","public").applicationId)
        for(namespace in listOf(""," ","bad\nvalue","x".repeat(1025),"é".repeat(513)))assertFailsWith<IllegalArgumentException>{ApplicationIdentity("com.example.app",namespace)}
    }
}
