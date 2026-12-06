package com.mcal.io

import kotlinx.coroutines.test.runTest
import kotlin.test.Test

class FileSystemBrowserTest {
    @Test fun persistenceAndNamespaces() = runTest { FileSystemConformance().persistsAcrossFactoriesAndKeepsApplicationNamespacesSeparate() }
    @Test fun streamingDirectories() = runTest { FileSystemConformance().streamsDirectoriesWithLimitsAndOwnsCursorLifetime() }
    @Test fun missingPathsAndTypeErrors() = runTest { FileSystemConformance().missingPathsAndTypeErrorsHaveConsistentSemantics() }
    @Test fun portablePaths() = runTest { FileSystemConformance().rejectsAbsoluteTraversalAndNonportablePathsBeforeAnyIo() }
}
