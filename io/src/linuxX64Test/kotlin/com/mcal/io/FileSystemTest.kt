package com.mcal.io

import kotlinx.coroutines.runBlocking
import kotlin.test.Test

class FileSystemTest {
    @Test fun persistenceAndNamespaces() = runBlocking { FileSystemConformance().persistsAcrossFactoriesAndKeepsApplicationNamespacesSeparate() }
    @Test fun streamingDirectories() = runBlocking { FileSystemConformance().streamsDirectoriesWithLimitsAndOwnsCursorLifetime() }
    @Test fun missingPathsAndTypeErrors() = runBlocking { FileSystemConformance().missingPathsAndTypeErrorsHaveConsistentSemantics() }
    @Test fun portablePaths() = runBlocking { FileSystemConformance().rejectsAbsoluteTraversalAndNonportablePathsBeforeAnyIo() }
}
