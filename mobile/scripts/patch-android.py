"""Adjusts the Android project made by `npx cap add android` for SK Downloader.

Usage: python3 scripts/patch-android.py <versionCode> <versionName>
- yt-dlp/Python/FFmpeg run as programs from the app's native-library folder, so the
  libraries must be unpacked on install (extractNativeLibs + legacy packaging).
- Only real phone CPUs (arm64 / arm32) to keep the APK smaller.
- "Share -> SK Downloader" from YouTube, Facebook, TikTok, Instagram, browsers...
- "Open with -> SK Downloader" for any video / audio file (built-in player).
"""
import re
import sys
from pathlib import Path

code, name = sys.argv[1], sys.argv[2]
app = Path("android/app")

gradle = app / "build.gradle"
g = gradle.read_text()
g = re.sub(r"versionCode \d+", f"versionCode {code}", g)
g = re.sub(r'versionName "[^"]*"', f'versionName "{name}"', g)
if "abiFilters" not in g:
    g = g.replace("defaultConfig {", 'defaultConfig {\n        ndk { abiFilters "arm64-v8a", "armeabi-v7a" }', 1)
# Build a separate APK per CPU type (plus a universal one), so modern phones can install a much
# smaller arm64-only APK instead of the big all-in-one — fewer "App not installed" / storage issues.
if "abi {" not in g:
    g = re.sub(r"(\nandroid \{)", r'\1\n    splits { abi { enable true; reset(); include "arm64-v8a", "armeabi-v7a"; universalApk true } }', g, count=1)
if "useLegacyPackaging" not in g:
    g = re.sub(r"(\nandroid \{)", r"\1\n    packaging { jniLibs { useLegacyPackaging = true } }", g, count=1)
gradle.write_text(g)

manifest = app / "src/main/AndroidManifest.xml"
m = manifest.read_text()
if "extractNativeLibs" not in m:
    m = m.replace("<application", '<application\n        android:extractNativeLibs="true"', 1)
share = """
            <intent-filter>
                <action android:name="android.intent.action.SEND" />
                <category android:name="android.intent.category.DEFAULT" />
                <data android:mimeType="text/plain" />
            </intent-filter>
            <intent-filter>
                <action android:name="android.intent.action.VIEW" />
                <category android:name="android.intent.category.DEFAULT" />
                <data android:scheme="content" />
                <data android:scheme="file" />
                <data android:mimeType="video/*" />
                <data android:mimeType="audio/*" />
            </intent-filter>"""
if "android.intent.action.SEND" not in m:
    # first intent-filter belongs to MainActivity (the launcher one)
    i = m.index("</intent-filter>") + len("</intent-filter>")
    m = m[:i] + share + m[i:]
manifest.write_text(m)

# Keep the whole web UI below the status bar (notification line) and above the nav bar.
# On Android 15 the window draws edge-to-edge by default, so without this the header would
# sit under the clock / battery icons. The WebView does not always pass safe-area insets to
# CSS env(), so we pad the content view by the system-bar insets in MainActivity ourselves.
mains = list((app / "src/main/java").rglob("MainActivity.java"))
if mains:
    main_file = mains[0]
    pkg = re.search(r"package\s+([\w.]+);", main_file.read_text())
    if pkg:
        main_file.write_text(
            "package " + pkg.group(1) + ";\n\n"
            "import android.graphics.Color;\n"
            "import android.os.Build;\n"
            "import android.os.Bundle;\n"
            "import android.view.View;\n"
            "import android.view.WindowInsets;\n\n"
            "import com.getcapacitor.BridgeActivity;\n\n"
            "public class MainActivity extends BridgeActivity {\n"
            "    @Override\n"
            "    public void onCreate(Bundle savedInstanceState) {\n"
            "        super.onCreate(savedInstanceState);\n"
            "        getWindow().setStatusBarColor(Color.parseColor(\"#111827\"));\n"
            "        getWindow().setNavigationBarColor(Color.parseColor(\"#0f172a\"));\n"
            "        final View content = getWindow().getDecorView().findViewById(android.R.id.content);\n"
            "        content.setOnApplyWindowInsetsListener((v, insets) -> {\n"
            "            int top, bottom, left, right;\n"
            "            if (Build.VERSION.SDK_INT >= 30) {\n"
            "                android.graphics.Insets bars = insets.getInsets(\n"
            "                        WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());\n"
            "                top = bars.top; bottom = bars.bottom; left = bars.left; right = bars.right;\n"
            "            } else {\n"
            "                top = insets.getSystemWindowInsetTop();\n"
            "                bottom = insets.getSystemWindowInsetBottom();\n"
            "                left = insets.getSystemWindowInsetLeft();\n"
            "                right = insets.getSystemWindowInsetRight();\n"
            "            }\n"
            "            v.setPadding(left, top, right, bottom);\n"
            "            return insets;\n"
            "        });\n"
            "        content.requestApplyInsets();\n"
            "    }\n"
            "}\n")
        print("patched", main_file)

print("patched", gradle, manifest)
