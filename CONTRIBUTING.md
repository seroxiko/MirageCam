# Contributing to MirageCam

Thank you for your interest in contributing to MirageCam!

## Reporting Bugs

Before opening a new issue, please search existing issues to avoid duplicates. When filing a bug report:

1. Use the **Bug Report** issue template.
2. Include your **device model, SoC, Android version, ROM, and LSPosed/Vector version**.
3. Enable **Verbose logs** in MirageCam and attach relevant logs captured with:
   ```bash
   adb logcat -s MirageCam
   ```

## Adding or Improving Translations

1. Copy `app/src/main/res/values/strings.xml` into `app/src/main/res/values-<locale>/strings.xml`.
2. Preserve all format specifiers (`%1$d`, `%1$s`, `%1$.2f`, etc.) exactly.
3. Add the new locale tag to `app/src/main/res/xml/locales_config.xml`.
4. Verify with `./gradlew lintVitalRelease`.

## Pull Requests

1. Fork the repository and create a focused feature/fix branch from `main`.
2. Keep changes minimal, readable, and well-scoped.
3. Add or update unit tests under `app/src/test/` for any logic changes.
4. Make sure both commands pass before submitting:
   ```bash
   ./gradlew testDebugUnitTest
   ./gradlew assembleRelease
   ```
5. Never commit keystores, `keystore.properties`, `local.properties`, or compiled APKs.
