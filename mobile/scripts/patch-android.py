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
print("patched", gradle, manifest)
