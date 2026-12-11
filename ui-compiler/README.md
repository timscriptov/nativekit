# NativeKit UI compiler

This K2 compiler plugin instruments composable calls and rewrites `key` to the
matching runtime group primitive. The Gradle plugin ID is `com.mcal.nativekit.ui`.
It requires the matching NativeKit UI runtime and Kotlin compiler 2.4.21.
Direct compiler invocations must pass `-P plugin:com.mcal.nativekit.ui.compiler:source-root=<absolute-project-directory>`
and `-P plugin:com.mcal.nativekit.ui.compiler:module-key=<group>:<project-name>`.
Sources with composable calls must resolve inside that root. Keep the module key
the same across targets and checkout locations; the Gradle subplugin supplies both options.

Composable function references currently produce a compile error; use an
explicitly typed composable lambda instead. The compiler fixtures use an
instrumented bridge and do not establish Native or Wasm runtime behavior. The
actual SDK, Kotlin/Native and Wasm compilation and lifecycle gates must run
against the fresh compiler artifact and real runtime before release.
