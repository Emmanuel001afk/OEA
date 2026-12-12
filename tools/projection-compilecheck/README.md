# Stage-B projection diagnostics compile check

Pocket Float and Split do **not** use `VirtualDisplay`, `launchDisplayId`, live
projection sessions or Android adjacent tasks. The remaining
`multitask/projection` package is the explicit **Stage-B diagnostics**
experiment in Settings. It runs only when the user chooses an app and starts
the experiment, and it obtains the bound accessibility service directly from
`OeaFloatingWindowService.instance()`.

This harness type-checks that diagnostics package in a sandbox without an
Android SDK or Gradle cache. The small stubs mirror only OEA's host/service
entry points; they are not part of the app build. GitHub Actions remains the
authoritative full compile, resource-link, unit-test, R8 and APK check.

Toolchain used (from hosts available to the sandbox):

- JDK runtime: `jdk4py` from PyPI
- Kotlin compiler: the `kotlin-compiler` npm distribution
- Android API 36 platform jar (AOSP-built)

Run:

```bash
JAVA_HOME=/path/to/jdk
KOTLINC=/path/to/kotlinc
ANDROID36=/path/to/android-36.jar
"$KOTLINC" -jvm-target 17 -cp "$ANDROID36" -d /tmp/oea-stageb-check \
  oea/src/main/java/com/oea/launcher/multitask/projection/*.kt \
  tools/projection-compilecheck/stubs/com/oea/launcher/R.kt \
  tools/projection-compilecheck/stubs/com/oea/launcher/multitask/StageBHostStubs.kt
```
