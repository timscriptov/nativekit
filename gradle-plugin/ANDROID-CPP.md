# Android C++ runtime staging

For each Android ABI the SDK validates the pinned combined runtime archive and
inspects its ELF architecture, 16 KiB load segments and actual `DT_NEEDED`
entries. If the combined runtime needs `libc++_shared.so`, its archive must
include that library, the NDK notice, and source-build metadata declaring the
matching ABI, NDK revision, dependency list and entry hashes. The library itself
must match the ABI and 16 KiB alignment. Missing or conflicting data fails staging.

Without WebView, the combined runtime stage supplies the single C++ runtime. With
WebView, the helper stage supplies it from the selected installed NDK. If both
need it, their NDK revisions, C++ binary hashes and notice hashes must match;
otherwise packaging fails. If only WebView needs it, its normal NDK validation
and staging apply. There is no `pickFirst` rule. Each stage replaces its output
on a successful run so a removed dependency cannot leave a stale packaged file.

An APK build still requires a genuine target NDK and verified SDK artifacts. This
source implementation does not claim that Gradle, APK packaging or device loading
has been validated on an Android host.
