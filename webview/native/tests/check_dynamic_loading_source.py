#!/usr/bin/env python3
"""Source regression gate; run separately from actual native-link/missing-library gates."""
from pathlib import Path
import re
import unittest

ROOT = Path(__file__).resolve().parents[3]
WEB = ROOT / "webview"

class DynamicLoadingSourceTest(unittest.TestCase):
    def test_all_abi_exports_are_checked_and_manifested(self):
        names = set()
        for path in (WEB / "src/nativeInterop/include/nativekit_webview.h", WEB / "native/linux/nativekit_gtk_host.h"):
            names.update(re.findall(r"^NATIVEKIT_WEBVIEW_EXPORT .*?\b(nk_\w+)\(", path.read_text(), re.M))
        manifest = {line for line in (WEB / "native/exports.txt").read_text().splitlines() if line and not line.startswith("#")}
        checked = set(re.findall(r'"(nk_\w+)"', (WEB / "src/nativeEmbeddedMain/kotlin/com/mcal/webview/WebViewNativeHelper.kt").read_text()))
        self.assertEqual(names, manifest)
        self.assertEqual(names, checked)

    def test_native_webview_uses_no_direct_cinterop_calls(self):
        for path in (WEB / "src/nativeEmbeddedMain").rglob("*.kt"):
            self.assertIsNone(re.search(r"\bnk_webview_\w+\s*\(", path.read_text()), str(path))
        cmake = (WEB / "native/CMakeLists.txt").read_text()
        self.assertIn("add_library(nativekit_webview SHARED)", cmake)
        self.assertNotIn("nativekit_webview PUBLIC PkgConfig", cmake)

    def test_remaining_gtk_calls_have_sdk_dynamic_forwarders(self):
        directory = ROOT / "platform/src/linuxGtkMain/kotlin/com/mcal/platform/linux"
        native = (directory / "GtkNative.kt").read_text()
        forwarders = set(re.findall(r"internal fun (nk_gtk_\w+)\(", native))
        calls = set()
        for path in directory.glob("*.kt"):
            if path.name != "GtkNative.kt":
                calls.update(re.findall(r"\b(nk_gtk_\w+)\(", path.read_text()))
        self.assertLessEqual(calls, forwarders)
        self.assertIsNone(re.search(r"(?<!fun )\bnk_gtk_\w+\s*\(", native))

    def test_successful_libraries_are_never_unloaded_by_finalizers(self):
        view = (WEB / "src/nativeEmbeddedMain/kotlin/com/mcal/webview/NativeWebView.kt").read_text()
        self.assertNotIn("dlclose", view)
        self.assertNotIn("FreeLibrary", view)
        self.assertIn("api.finished(native)", view)
        self.assertIn("api.destroy(native)", view)

if __name__ == "__main__":
    unittest.main()
