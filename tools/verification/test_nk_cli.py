import importlib.machinery
import importlib.util
from pathlib import Path
import unittest
from unittest.mock import patch

loader = importlib.machinery.SourceFileLoader("nativekit_cli", str(Path(__file__).resolve().parents[2] / "nk"))
spec = importlib.util.spec_from_loader(loader.name, loader)
nk = importlib.util.module_from_spec(spec)
loader.exec_module(nk)


class NativeKitCliTest(unittest.TestCase):
    def config(self, target, *, system="Linux", command="build", available=False, runtime=False, module=None):
        args = type("Args", (), dict(command=command, target=target, available=available, offline=True,
                                     module=module, runtime=runtime, jobs=1))()
        with patch.object(nk.platform, "system", return_value=system), \
             patch.object(nk.platform, "machine", return_value="x86_64"), \
             patch.object(nk, "executable", return_value="gradlew"):
            return nk.configuration(args)

    def test_expands_all_distinct_architectures(self):
        self.assertEqual(len(nk.expand("all,android,linuxX64")), 10)
        self.assertEqual(nk.expand("web,linuxX64,web"), ["wasmJs", "linuxX64"])

    def test_apple_targets_require_macos(self):
        with self.assertRaisesRegex(ValueError, "macOS/Xcode"):
            self.config("all")
        plan = self.config("all", available=True)
        self.assertEqual(plan["unavailable_on_host"], ["iosArm64", "iosSimulatorArm64", "macosArm64", "macosX64"])
        self.assertIn("nkCompileLinuxArm64", plan["command"])
        self.assertIn("nkCompileIosArm64", self.config("ios", system="Darwin")["command"])

    def test_source_runtimes_and_offline(self):
        command = self.config("android,web", runtime=True)["command"]
        self.assertIn("--offline", command)
        self.assertIn(":runtime:buildAndroidNativeArm64Runtime", command)
        self.assertIn(":rhi:wasmResourcesJar", command)

    def test_host_test_is_not_cross_compilation(self):
        with self.assertRaisesRegex(ValueError, "Cannot execute tests"):
            self.config("linuxArm64", command="test", module="ui")
        self.assertIn(":devtools:linuxX64Test", self.config("linuxX64", command="test", module="devtools")["command"])

    def test_rejects_bad_target_and_module(self):
        with self.assertRaisesRegex(ValueError, "Unknown target"):
            self.config("linuxMips64")
        with self.assertRaisesRegex(ValueError, "module path"):
            self.config("linux", module="../untrusted")


if __name__ == "__main__":
    unittest.main()
