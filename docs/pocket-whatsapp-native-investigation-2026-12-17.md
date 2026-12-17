# Pocket WhatsApp native loading investigation — 2026-12-17

## Device evidence

The supplied Stability export is from OEA 0.4.0-alpha21 on Android 13,
Infinix X6525, with WhatsApp 2.26.44.90. Three separate startup attempts
failed during `Application.onCreate` with `UnsatisfiedLinkError: No
implementation found` for `BreakpadManager.setUpBreakpad`, `AbortHooks.init`
and `SigquitBasedANRDetector.init`, respectively. No WhatsApp first frame was
reported. These are unresolved JNI methods, not proof that a particular .so
file is absent, that an integrity check rejected the app, or that the same
loader fault caused all three. The export does not contain the earlier native
library load attempt, its error, ABI, or the responsible library name. The
report retains only eight top frames for the outer error.

The same export shows TikTok and TikTok Studio reached pre-draw before a Google
Play services `Unknown calling package name` exception, and Spotify rejected
the `com.oea.launcher:pocket0` process name. These are distinct identity or
process-compatibility failures; the WhatsApp native error does not explain them.

## Code path reviewed

- `PocketEnvironment.create` obtains the installed source APK and split APKs,
  `nativeLibraryDir`, and (where possible) the source package's class loader.
- `PocketRuntime.createClassLoader` builds a guest-first BaseDexClassLoader
  with that library directory. Its `findLibrary` first asks that loader, then
  asks the source BaseDexClassLoader, which can locate libraries within APK
  splits. A returned path is only a lookup result: it does not prove that ART
  loaded the library, that JNI_OnLoad succeeded, or that a native method was
  registered with the guest class loader.
- The guest's Application runs in OEA's `:pocketN` process with OEA's UID,
  not in WhatsApp's installed process. A custom app bootstrap, library
  namespace, class-loader association, failed dependency, ABI mismatch, or a
  deliberately conditional load could all produce missing JNI implementations.
  The available trace cannot distinguish these possibilities.
- The source-context creation fallback and a source class loader that is not a
  BaseDexClassLoader can leave no source-loader fallback; neither is established
  as having happened in this incident. It would be unsafe to assume that
  extracting or force-loading a guessed library will fix it.

No change was made to native loading based on this evidence. Do not stub native
methods, impersonate the source process, suppress security checks, or load
unverified libraries as a workaround. A guest library may run arbitrary native
initializers inside OEA's process and can depend on a specific loading order.

## Next evidence and acceptance

With the user's consent, capture a **fresh, short, unfiltered logcat** around a
single WhatsApp Pocket launch on a same-signing-key OEA upgrade, including the
first failed `System.loadLibrary` / `dlopen` / linker message and its full
cause. Do not paste account details or unrelated app logs; review before
sharing. Record device ABI, OEA and WhatsApp versions, and whether the source
APK/splits are readable. Compare normal installed-app startup with Pocket only
when the earlier load sequence can be identified without changing the app.
A missing JNI method can occur after a load error was caught or after a library
loaded without registering the expected method; preserve the complete sequence.

If evidence identifies an OEA-owned loader defect, cover it with an Android
instrumentation fixture using an app-owned JNI library, including extracted and
split/uncompressed library paths, library dependencies and the actual guest
class loader. Then verify on the affected device: startup, first visible content,
navigation and retry after a fresh guest process. Login, playback, integrity,
push and other app features must not be declared compatible solely because a
native method resolved or the first frame appeared.
