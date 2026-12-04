---
trigger: always_on
description: Mandatory Pre-Push Verification Gate for MFHOOM Android App V2
---

# MANDATORY PRE-PUSH QUALITY GATE (NEVER SKIP BEFORE `git push`)

1. **Self-Review Every Modified File:**
   Re-read every modified `.kt`, `.py`, `.xml`, and `.kts` file completely to verify there are zero syntax errors, zero unresolved imports, zero return-type mismatches, balanced `{}` / `()` braces, zero `.sp` literal suffixes in Kotlin (always use `Float` like `14f`), and verify `@Volatile`, `@JvmField`, and `@JvmStatic` are never applied to local variables inside functions/lambdas.

2. **Resource & Manifest Cross-Check:**
   Verify 100% of `R.id.*`, `R.drawable.*`, `R.mipmap.*`, `R.xml.*`, and `@id/*` references exist, and every `Activity`, `Service`, `Receiver`, and `FileProvider` is declared in `app/src/main/AndroidManifest.xml`.

3. **Python & Local Build Compilation Check:**
   - Run `python -m py_compile` on all `.py` files.
   - Run local Gradle compilation (`gradle compileDebugKotlin` / `gradle assembleDebug` or `./gradlew assembleDebug` if Gradle/JDK is installed in PATH or Android Studio SDK) to catch Kotlin compiler errors locally BEFORE pushing to GitHub.

4. **GitHub Actions Compatibility Check:**
   Inspect `.github/workflows/build_apk.yml` to confirm valid YAML syntax, no deprecated actions (never use `android-actions/setup-android@v3`), valid `GITHUB_TOKEN` permissions (`contents: write`), and matching artifact/release file paths.

5. **Report Verification Results:**
   Only run `git push` after ALL checks above pass with 0 errors, and explicitly show the user a short verification summary confirming it will pass on GitHub Actions.
