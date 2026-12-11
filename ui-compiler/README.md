# NativeKit UI compiler

This K2 compiler plugin instruments composable calls and rewrites `key` to the
matching runtime group primitive. The Gradle plugin ID is `com.mcal.nativekit.ui`.
It requires the matching NativeKit UI runtime and Kotlin compiler 2.4.21.

Composable function references currently produce a compile error; use an
explicitly typed composable lambda instead. The compiler fixtures use an
instrumented bridge and do not establish Native or Wasm runtime behavior. The
actual SDK, Kotlin/Native and Wasm compilation and lifecycle gates must run
against the fresh compiler artifact and real runtime before release.
