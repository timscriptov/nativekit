package com.mcal.di

import kotlin.test.*

class GraphValidationTest {
    private class First
    private class Second
    private interface Service
    private class Implementation : Service

    @Test fun validationUsesExplicitMetadataWithoutInvokingAnyProvider() {
        var created = 0
        val container = startNativeContainer(module {
            single<First>(dependencies = listOf(dependency<Second>(named("missing")))) { created++; First() }
            factory<Second> { created++; Second() }
        })
        val issues = container.validateGraph()
        assertEquals(0, created)
        assertEquals(setOf(GraphIssueKind.MISSING_DEPENDENCY, GraphIssueKind.UNCHECKED_DEPENDENCIES), issues.map { it.kind }.toSet())
        assertEquals(listOf(dependency<First>(), dependency<Second>(named("missing"))), issues.first { it.kind == GraphIssueKind.MISSING_DEPENDENCY }.path)
        val external = container.validateGraph(setOf(dependency<Second>(named("missing"))))
        assertEquals(listOf(GraphIssueKind.UNCHECKED_DEPENDENCIES), external.map { it.kind })
        container.close()
    }

    @Test fun aliasesParticipateInCyclesAndTransitiveScopedCaptureChecks() {
        val cyclic = startNativeContainer(module {
            single<First>(dependencies = listOf(dependency<Second>())) { First() }
            factory<Second>(dependencies = listOf(dependency<First>())) { Second() }
        })
        assertEquals(listOf(dependency<First>(), dependency<Second>(), dependency<First>()), cyclic.validateGraph().single { it.kind == GraphIssueKind.CYCLE }.path)
        cyclic.close()
        val captive = startNativeContainer(module {
            single<First>(dependencies = listOf(dependency<Second>())) { First() }
            factory<Second>(dependencies = listOf(dependency<Service>())) { Second() }
            bind<Service, Implementation>()
            scoped<Implementation>(kind = "screen", dependencies = emptyList()) { Implementation() }
        })
        val issue = captive.validateGraph().single()
        assertEquals(GraphIssueKind.CAPTIVE_DEPENDENCY, issue.kind)
        assertEquals(listOf(dependency<First>(), dependency<Second>(), dependency<Service>(), dependency<Implementation>()), issue.path)
        captive.close()
    }

    @Test fun explicitEmptyMetadataIsCheckedAndLegacyPositionalProvidersStillWork() {
        val container = startNativeContainer(module {
            single<First>(dependencies = emptyList()) { First() }
            factory<Second>(named("legacy"), { Second() })
        })
        assertEquals(listOf(dependency<Second>(named("legacy"))), container.validateGraph().single().path)
        assertNotNull(container.get<Second>(named("legacy")))
        container.close()
    }
}
