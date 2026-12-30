import unittest
from android_ci import APP_BUILD, FULL, VERSION, changed, scope


class AndroidScopeTest(unittest.TestCase):
    def test_release(self):
        self.assertEqual(set(), scope(["README.md", "docs/notes.md"]))
        self.assertEqual({"update"}, scope([APP_BUILD, "CHANGELOG.md"], version_only=True))
        self.assertEqual({"app"}, scope([APP_BUILD, "app/src/main/App.kt"], version_only=True))
        old = b'    versionCode = 1\n    versionName = "0.10.0" + suffix'
        new = b'    versionCode = 2\n    versionName = "0.10.1" + suffix'
        normalize = lambda b: VERSION.sub(rb"\1\2", b)
        self.assertEqual(normalize(old), normalize(new))
        self.assertNotEqual(normalize(old), normalize(new + b" + other"))
        self.assertEqual({"app"}, scope([APP_BUILD]))

    def test_dependencies(self):
        self.assertEqual({"app"}, scope(["app/src/test/Test.kt"]))
        self.assertEqual({"shared", "app"}, scope(["shared/src/X.kt", "CHANGELOG.md"]))
        self.assertEqual({"devices", "app"}, scope(["devices/build.gradle.kts"]))
        self.assertEqual(FULL, scope(["shared/X.kt", "devices/X.kt"]))

    def test_full_when_uncertain(self):
        self.assertEqual(FULL, changed(""))
        self.assertEqual(FULL, scope(["gradle/libs.versions.toml"]))
        self.assertEqual(FULL, scope(["settings.gradle.kts"]))


if __name__ == "__main__":
    unittest.main()
