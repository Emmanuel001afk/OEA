# Pocket identity and native startup investigation

Status: static investigation based on an Android 13 Infinix X6525 Stability export; no fix or device verification yet.

## Observations

- TikTok 47.6.3 and TikTok Studio 44.6.3 reached an attached surface and first pre-draw before a main-thread `SecurityException: Unknown calling package name` in Google Play services Dynamite measurement. This is a caller-identity failure, not evidence of a layout crash or an integrity verdict. The export does not include the full Binder transaction or which SDK call initiated it.
- Spotify 9.1.94.1929 failed on a coroutine worker with an assertion that the OEA `:pocket0` process name was not allowed. The stack is obfuscated, so it does not establish how Spotify obtained the process name or whether any other check would pass.
- WhatsApp 2.26.44.90 failed during `Application` startup with missing JNI implementations in three separate attempts, involving Breakpad, abort hooks and an ANR detector. The log does not report a preceding native library load, library name, JNI registration, or linker error. It cannot distinguish a library not loaded from wrong class-loader ownership, missing JNI registration, ABI mismatch, or app-specific native initialization.

## Code boundary

`PocketEnvironment.create` creates a separate app-first `BaseDexClassLoader`. It borrows only native-library *path lookup* from the source package's loader via `findLibrary`; it does not make Pocket the installed app's Android UID or guarantee that native code loaded through another loader is registered against Pocket classes. Lookup succeeding is not proof that `System.loadLibrary` or JNI registration succeeded. The target runs in `:pocketN` with OEA's UID. `PocketContext` reports the source package to guest code but cannot change Binder's caller UID. Spoofing a package or process name would not supply the installed app's UID/signature, and could misroute security-sensitive operations. Do not disable app security or integrity checks.

## Verification before a fix

1. Create an owned Android test fixture with a JNI library and methods registered both conventionally and with `RegisterNatives`; include an ABI split and a controlled absent-library case. Test from Pocket's loader in the isolated guest and in the installed fixture's normal process. Record loader ownership, lookup result and actual success/failure, without automatically loading arbitrary third-party libraries. Exercise both API 33 and 35.
2. Capture bounded, privacy-reviewed native-loader evidence for failed guest startup: lookup names and outcome, source (Pocket or source loader), ABI, split availability, and the actual load/registration exception if observable. Do not claim a library was loaded from a successful lookup. Do not record guest data or app secrets. Guest crashes may make evidence unavailable.
3. For Google service failures, use an owned fixture to verify the real Binder UID and classify the rejected operation without changing the calling identity. Consider an explicit native Android multitasking route that starts the real installed app under its own UID **only** on devices that permit it; retain a visible unsupported result when the OS or target disallows it. This would use the installed app's data, not the Pocket account, and native split/freeform cannot be guaranteed.
4. Use a fixture that asserts its process name to test detection and clear messaging. Do not claim that changing Java-reported names changes process identity or will satisfy native checks.
5. Re-test physical-device apps only after fixture tests pass. Compare separate runs with app versions, Android build, route, stage and complete bounded exception chain. Avoid asking for repeated installs until there is a specific testable change.

## Scope

Native Android multitasking and embedded Pocket are different modes with different lifecycle, account and OS support. Any proposal to change routing or accounts needs an explicit product decision. The supplied Stability export provides no evidence that a single fix will resolve all three failures.
