# MFHOOM Android App V2 — Project Engineering & Pre-Push Verification Rules

## MANDATORY PRE-PUSH QUALITY GATE (NEVER SKIP BEFORE `git push`)

1. **Self-Review Every Modified File:**
   Re-read every modified `.kt`, `.py`, `.xml`, and `.kts` file completely to verify there are zero syntax errors, zero unresolved imports, zero return-type mismatches, balanced `{}` / `()` braces, zero `.sp` literal suffixes in Kotlin (always use `Float`, e.g., `14f`), and never apply `@Volatile`, `@JvmField`, or `@JvmStatic` to local variables inside functions/lambdas (use class/object properties or `AtomicReference`/`AtomicBoolean`).

2. **Resource & Manifest Cross-Check:**
   Verify 100% of `R.id.*`, `R.drawable.*`, `R.mipmap.*`, `R.xml.*`, and `@id/*` references exist in XML/resources, and every `Activity`, `Service`, `Receiver`, and `FileProvider` is declared in `app/src/main/AndroidManifest.xml`.

3. **Python & Local Build Compilation Check:**
   - Run `python -m py_compile` on all `.py` files (including `app/src/main/python/mfhoom_core.py`).
   - Run local Gradle compilation (`gradle compileDebugKotlin` / `gradle assembleDebug` or `./gradlew assembleDebug`) whenever Gradle/JDK/Android SDK is available on the machine or in Android Studio SDK to catch Kotlin compiler errors locally BEFORE pushing to GitHub.

4. **GitHub Actions Compatibility Check:**
   Inspect `.github/workflows/build_apk.yml` to confirm valid YAML syntax, no deprecated actions (never use `android-actions/setup-android@v3`), valid `GITHUB_TOKEN` permissions (`contents: write`), and matching artifact/release file paths.

5. **Report Verification Results:**
   Only run `git push` after ALL checks above pass with 0 errors, and explicitly present a concise verification summary confirming readiness to pass on GitHub Actions.
