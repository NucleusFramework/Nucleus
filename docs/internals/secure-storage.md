# Secure storage internals

`nucleus.secure-storage` is a Kotlin Multiplatform module. `commonMain` holds the API
(`SecretStore`, `SafeStorage`, `SecureStorage`) and the in-process crypto (`SealedBox`,
`StoredKey`). Each platform implements the internal `SecretBackend` and `SafeStorageCipher`.
Only `jvm` goes through native code, the Rust crate `nucleus_secure_storage`
(`secure-storage/src/main/native`). There is no web target (see [Web](#web)).

Every pitfall below was reproduced by an E2E test before it was fixed, unless noted otherwise
(see [Testing](#testing)).

## Patterns this module follows

These were checked against OWASP (MASVS/MASTG, Logging and Cryptographic Storage cheat sheets),
Apple's keychain documentation and TN3137, Android's Keystore and Auto Backup documentation,
NIST SP 800-38D, RFC 5116 and 5869, Tink's AEAD guide and Kotlin's API guidelines.

- **No silent plaintext fallback.** When the OS store is missing, calls fail with `Unavailable`.
  Electron's `basic_text` backend and Chromium's "peanuts" key are the counter-examples.
- **Most restrictive default.** `WhenUnlockedThisDeviceOnly`, as Apple advises: iOS items stay
  out of backups restored on another device, like everything on Android (`noBackupFilesDir`,
  Keystore keys) and desktop. Explicit `kSecAttrSynchronizable = false` on iOS.
- **A way to wipe everything.** `SecretStore.clear()` deletes a service's secrets and
  SafeStorage keys on every backend:
  - a Secret Service search by attribute;
  - a keychain search by `kSecAttrService`;
  - Credential Manager targets `*@<service>`;
  - the service's directory, and its `nucleus.safe-storage/<sha256(service)>/` Keystore aliases.

  Keychain items survive uninstalling, so apps call it on sign-out and on the first launch after
  a reinstall.
- **Absence is not an error.** `get` returns `null` only for a missing item; a locked or
  unreachable store throws.
- **Nothing secret in errors or logs.** Rust builds every message from a template. keyring-core's
  `Display` would print `Ambiguous` with its entries (service and account) and `BadDataFormat`
  with the platform error's `Debug`, and those variants carry the secret bytes themselves.
  `message_tests` checks canaries. Nothing logs a value or an account name.
- **Identity in the AAD.** Flatpak and Android files bind `service NUL account` (NUL is refused
  in names, so it parses one way only, RFC 5116 §3.3). SafeStorage takes an optional
  `associatedData` for the caller's record (Tink's pattern).
- **Versioned formats.** A version byte leads every format, and the key ids and HKDF info carry
  `v1` and the algorithm. One key is good for 2^32 random-nonce seals (NIST SP 800-38D §8.3),
  which is documented, not counted.
- **Best-effort wiping.**
  - `Zeroizing` buffers in Rust;
  - region copies across JNI (no pinning);
  - temporary UTF-8 buffers wiped in the `String` helpers;
  - results of abandoned or cancelled desktop calls wiped when they arrive.

  Strings cannot be wiped, which the KDoc says; nothing promises more.
- **A Rust panic is not an app crash.** `panic = "unwind"` and `catch_unwind` at every JNI entry
  point. No JNI call while an exception is pending.
- **Experimental opt-in.** `@ExperimentalNucleusSecureStorageApi` (level ERROR) on the whole
  public API. The error enum says new entries may come.

Not done, on purpose:

- **Length padding**: ciphertexts reveal the plaintext length, which is documented.
- **Keyed Flatpak file names**: SHA-256 names let someone who can list the sandbox's data confirm
  a guessed account. Keyed names would make `clear` and recovery need the key.
- **Dispatcher injection**: serialization is part of correctness.
- **A distinct timeout error**: it is `Unavailable`, with its own message.

## Crypto: cryptography-kotlin

All in-process crypto goes through [cryptography-kotlin](https://github.com/whyoleg/cryptography-kotlin):
AES-256-GCM, HKDF-SHA256, HMAC-SHA256, SHA-256 and the secure random. There is one provider per
platform rather than `provider-optimal`, which would also pull in OpenSSL and WebCrypto:

- the JDK's JCA (`provider-jdk`) on desktop and Android;
- CryptoKit (`provider-cryptokit`) on iOS, because CommonCrypto has no public AES-GCM.

The JDK provider registers through `META-INF/services`, which native-image keeps.

The one exception is Android's `SecretStore` and `SafeStorage`. Their keys are non-exportable
Android Keystore keys, which no library can hold, so they go through the platform `Cipher`.

`SealedBox` (desktop `SafeStorage`, the Flatpak files and iOS `SafeStorage`) uses the format
`[1][key id 8][nonce 12][ct][tag 16]`, with the header in the AAD:

- The key id is HMAC-SHA256(key, "…/key-id/v1") truncated to 8 bytes. It reveals nothing about
  the key, and is checked before the tag, so it is a hint: only the tag admits plaintext.
- It tells data sealed with another key (`KeyChanged`) apart from altered data (`Corrupted`).
  `KeyChanged` covers a key that was replaced, deleted and created again, or a changed portal
  secret.
- A forged key id still fails the tag check.

`StoredKey` keeps a `SafeStorage` key in the `SecretStore` as **base64 text**: KWallet 5 mangles
bytes above 0x7F (keyring-rs#347). It is created under `withKeyCreationLock`, and the store is read
again inside the lock:

- on desktop and Android the lock is a file lock (`ProcessFileLock`) in the user's cache
  directory, behind an in-process mutex per name;
- on iOS only the in-process mutex is used.

Without this, processes that all find no key each write their own and the last one wins.
Everything the others encrypted is then lost: the bug Chromium fixed in crbug 631171. The E2E lost
12 ciphertexts out of 20 before the lock.

## Desktop: keyring-rs

The crate uses keyring-rs's crates as published, with no fork:

| OS | Crate | Store |
|---|---|---|
| macOS | `apple-native-keyring-store` (`keychain` + `protected`) | legacy file keychain, Data Protection keychain |
| Windows | `windows-native-keyring-store` (no `search` feature, no regex) | Credential Manager, generic credentials |
| Linux | `zbus-secret-service-keyring-store` (`rt-async-io-crypto-rust`) | Secret Service over zbus, DH session encryption in Rust |

The Windows package store (opt-in) is not keyring-rs: see [Windows package store](#windows-package-store).

We go through `keyring-core`'s `Entry::new_in_store_with_modifiers`, never the process-wide
default store, so an app that uses keyring-rs's default store itself is not disturbed.

- **macOS**: each store is cached in a `OnceLock`. The Data Protection store gets the
  `access-policy` modifier from `SecretAccessibility`; the legacy keychain ignores it.
  keyring-core folds every `OSStatus` into `PlatformFailure`, so `store::platform::classify`
  downcasts to `security_framework::base::Error` to recover the real code:
  - `errSecUserCanceled` → `UserCanceled`;
  - `errSecMissingEntitlement` and `errSecAuthFailed` → `AccessDenied`;
  - `errSecInteractionNotAllowed` → `Unavailable`.
- **Windows**: the `persistence` modifier is `Local`. keyring-rs defaults to `Enterprise`, which
  roams the credential with a domain profile; an app's token should stay on the machine. The
  2560-byte blob limit surfaces as `TooLong("secret")`, mapped to `TooLarge`. Targets are
  `<account>@<service>` (store configuration `divider = "@"`, `service_no_divider = true`):
  keyring-rs's default `<account>.<service>` makes account `a.b` of service `c` and account `a` of
  service `b.c` one credential (go-keyring#102). `clear` enumerates with the `search` feature, a
  regex on the target, and checks the parsed service again.
- **Linux**:
  - **Connection**: `Store::new()` opens the Secret Service session. Failing to connect means no
    daemon (`Unavailable`), not a bug. The store is dropped after any `Unavailable` / `Platform`
    error, so a restarted daemon or a new session bus is picked up on the next call.
  - **Session retries**: opening the session is tried 3 times. kwalletd rejects a DH public key
    shorter than 128 bytes, which `secret-service` 5.2 does not pad; that happens once in ~256
    sessions (secretstorage#48).
  - **Errors**: the store folds a dismissed prompt, a locked collection and a missing result into
    `NoStorageAccess`. `classify` downcasts to `secret_service::Error`, so a dismissed prompt is
    `UserCanceled` and the rest is `Unavailable`.
  - **Labels**: items get a `label` modifier, `"<service> (<account>)"`, which is what Seahorse
    shows.

### Calls, prompts and timeouts

`DesktopStoreCalls` runs the blocking native calls one at a time on a single thread, for three
reasons: the stores block, Windows does not order concurrent calls, and two prompts at once
would confuse the user.

On Linux each call is also bounded by `-Dnucleus.secureStorage.promptTimeoutSeconds` (120 s by
default). gnome-keyring can leave an unlock prompt without its `Completed` signal
(secretstorage#33), and `secret-service` waits for it with no limit. Past the timeout:

- the call fails with `Unavailable`;
- its thread, stuck in native code, is abandoned;
- `nativeReset` drops the cached connection;
- the next call runs on a new thread over a new connection.

Secrets are zeroized in Rust after being copied to or from the JVM.

### JNI surface

`NativeSecureStorageBridge` has nine `external`s, all synchronous: `nativeProbe`, `nativeSet`,
`nativeGet`, `nativeDelete`, `nativeClear`, `nativeReset`, `nativePortalSecret`, and for the
Windows package store `nativePackageFamilyName` and `nativeDpapi`. Each one runs under `guarded`
(`catch_unwind`, the release profile unwinds).

- **Return codes**: an `int`, `0` for success, `-1` for not found (`get` / `delete`), otherwise
  `SecureStorageError.ordinal + 1`, with the message in `message[0]`.
- **Flags**: bit 0 selects the Data Protection keychain; bits 8–15 hold the
  `SecretAccessibility` ordinal + 1.
- **Mirrors**: `NativeMirrorTest` checks that the Rust `Error` enum and the `ACCESS_POLICIES`
  array follow the Kotlin enums.
- **GraalVM**: nothing calls back into Java, so `reachability-metadata.json` only registers the
  bridge class.

## Flatpak: the Secret portal

Inside a Flatpak (`ExecutableRuntime.isFlatpak()`), `org.freedesktop.secrets` is out of reach, and
Flathub refuses `--talk-name` on it. keyring-rs has no portal store, so `src/portal.rs` implements
`org.freedesktop.portal.Secret.RetrieveSecret` directly:

1. Subscribe to `Response` on the request path computed from the unique name and a
   `handle_token`, before the call, so the signal cannot be missed. If the portal returns another
   path anyway, the code subscribes to that one instead, as the Request specification asks.
2. Pass the write end of a pipe (`std::io::pipe`), and the `token` saved from the previous
   `Response`, if there was one, as the specification requires. Drop our copy of the write end.
3. Wait for `Response`, then read the pipe to EOF. The backend may first have to unlock the
   user's keyring (a password prompt; Chromium waits without any limit), so the wait follows the
   prompt timeout above, plus a margin.

`FlatpakSecretBackend` derives an AES-256 key from the portal's secret with HKDF-SHA256 (info
`dev.nucleusframework.secure-storage/flatpak/v1/aes-256-gcm`), as Chromium does. Each secret is stored as a
`SealedBox` in `$XDG_DATA_HOME/nucleus-secure-storage/<sha256(service)>/<sha256(account)>`, with
`service NUL account` as associated data, so a renamed file does not decrypt.

- **Files**: written to a temporary file and moved atomically, mode `0600` for files and `0700`
  for directories. The last atomic rename wins, so concurrent writers need no lock.
- **Token**: the `token`, when the portal returns one, is kept next to the files in
  `portal-token`.

The portal secret is meant to be stable, but it changes when the user switches keyring backend or
wipes their keyring, and KWallet 6.2.0 made a new one on every call (KDE 487348). Every file then
fails with `KeyChanged`, and `delete` clears it.

This is libsecret's scheme for sandboxed apps, but not its file format: libsecret's file keyring
is private to each app, so reusing its format would gain no interop.

## Windows package store

`SecretStoreOptions(windowsPackageStore = true)` keeps a packaged app's secrets in its package
instead of the Credential Manager, the way `macOsDataProtectionKeychain` opts in to the Data
Protection keychain. `WindowsSecretBackend` routes each call by its options;
`WindowsPackageSecretBackend` shares the file layer of the Flatpak store (`EncryptedFileBackend`:
one file per secret, SHA-256 names, `service NUL account` bound to each file, atomic writes) and
seals with DPAPI instead of `SealedBox`.

- **Location**: `%LOCALAPPDATA%\Packages\<family name>\LocalState\nucleus-secure-storage`, the
  folder WinRT's `ApplicationData.Current.LocalFolder` returns (the E2E compares them). Windows
  deletes it when the app is uninstalled. The family name comes from
  `GetCurrentPackageFamilyName`; `APPMODEL_ERROR_NO_PACKAGE` is `AccessDenied`, like a missing
  keychain entitlement on macOS.
- **Format**: `[1][DPAPI blob]`. `CryptProtectData` (user scope, `CRYPTPROTECT_UI_FORBIDDEN`) with
  `dev.nucleusframework.secure-storage/windows-package/v1 NUL service NUL account` as the entropy:
  a file moved to another name, an altered file, a DPAPI blob made for another purpose and another
  user's file are all `Corrupted` (`ERROR_INVALID_DATA`).
- **Why not the Credential Locker**: `PasswordVault` was measured first, in a loose-registered
  full-trust package. It has no 10-credential limit (the documentation's), refuses passwords
  between 10 000 and 100 000 characters, and isolates nothing: an unpackaged PowerShell and
  another package both read the first package's credentials. Its isolation is the AppContainer's.
- **What it is not**: an OS-enforced boundary. A full-trust app runs as the user; any process of
  that user can read `LocalState` and call DPAPI, as it can call `CredRead`. What the package
  brings is scope: secrets deleted with the app, no namespace shared with other apps, no
  2560-byte limit, nothing in the Credential Manager's UI.
- **Identity**: only the package's own executable has it. A process the app starts (a second
  `java.exe`, a helper) does not: `GetCurrentPackageFamilyName` answers
  `APPMODEL_ERROR_NO_PACKAGE` there. A jpackage or GraalVM launcher runs the JVM in its own
  process, so the app itself has it.

### Windows file writes

`AtomicSecretFile` (shared with the Flatpak store and Android) assumed POSIX. On Windows:

- `File.renameTo` refuses an existing target: the desktop `SecretFiles` moves with
  `Files.move(ATOMIC_MOVE)` (`MoveFileEx` with `MOVEFILE_REPLACE_EXISTING`);
- a `RandomAccessFile` is opened without `FILE_SHARE_DELETE`, so neither the writer's rename nor
  the sweep's delete worked on an open file: `SecretFiles` opens java.nio channels, which share
  delete;
- byte-range locks are mandatory, so a reader of a file still locked by its writer fails: the
  writer releases its lock before renaming (`SecretFiles.locksBlockReaders`, pinned to the OS by a
  test);
- `MoveFileEx` still refuses to replace a file another handle has open, share-delete or not (only a
  POSIX-semantics rename would): the move is retried with a backoff for about 1.3 s.

Android keeps `renameTo` and `RandomAccessFile` (java.nio.file needs API 26).

## Android

There is no OS credential store for app secrets. Each secret is a file in `noBackupFilesDir`,
sealed with a non-exportable Keystore AES key named `nucleus.secure-storage.<accessibility>`.
Keystore keys are never backed up, so a backed-up ciphertext could never be decrypted: that is why
`noBackupFilesDir` is used.

- **Format**: `[1][accessibility][key stamp 8][nonce 12][ct + tag]`, header in the AAD.
  - The accessibility byte names the key that sealed the data.
  - The stamp is the key's Keystore creation time: data sealed by a key that was since lost and
    created again is `KeyChanged`, not `Corrupted`.
  - A missing key and `KeyPermanentlyInvalidatedException` are `KeyChanged` too.
- **`setUnlockedDeviceRequired`**: only from Android 15 (API 35), for the `WhenUnlocked*` levels.
  On Android 12–14, Google documents that such keys cannot be created without a secure lock
  screen, are deleted when it is removed, and refuse face unlock. The E2E's probe sees creation
  fail on a Galaxy A12 (Android 12, no lock screen), where every default-level write used to fail.
- **Locked device**: on 15+, while the device is locked, keystore2 refuses `WhenUnlocked` keys with
  DEVICE_LOCKED, under several exception types. Any Keystore failure while
  `KeyguardManager.isDeviceLocked` is therefore reported as `Unavailable`; otherwise it is
  `Platform`.
- **Multi-process**: keys are generated under `ProcessFileLock`. Two `android:process` components
  generating one alias at once replaced each other's key; the E2E loses data in 3 runs out of 3
  without the lock.
- **SafeStorage**: a Keystore key of its own per `(service, keyName, accessibility)`. `deleteKey`
  deletes every accessibility's key.
- **Context**: the application context comes from `NucleusSecureStorageProvider`, which only runs
  in the main process. Other processes call `SecureStorage.initialize(context)`; until they do,
  calls fail with `Unavailable` and a message that says so.

## iOS

Generic password items, with the same mapping as `apple-native-keyring-store`'s protected store
(`kSecAttrService` = service, `kSecAttrAccount` = account). A macOS app on the Data Protection
keychain and its iOS counterpart sharing an access group therefore see the same items.

- **Writes**: `SecItemUpdate` first, then `SecItemAdd`.
- **`kSecAttrAccessible`**: only in the attributes, never in the query, so changing the
  accessibility does not orphan items (flutter_secure_storage#711).
- **SafeStorage**: a 256-bit key in the keychain, sealed with `SealedBox` (AES-GCM through
  CryptoKit).
- **Key creation**: the lock is in-process only. An app extension sharing the access group is not
  excluded, so create the key from the app first.

Run on the simulator by `scripts/secure-storage-ios-e2e.sh` (see Testing); not yet on a device.

## Web

There is no js or wasmJs target, on purpose. An IndexedDB store sealed with a non-extractable
WebCrypto key was written and then removed, and so was the `Unsupported` stub that replaced it:

- any script of the origin (an XSS, a compromised dependency) can call the same decrypt;
- the browser can evict the data at any time (storage pressure, "clear site data", Safari's 7-day
  ITP limit), and a lost key turns every record into `Corrupted`.

That stores nothing securely, so the module does not pretend it does. Electron makes the same
choice: `safeStorage` does not exist in the page. A multiplatform app with a web target keeps its
secure-storage calls out of the web source set.

## Testing

- **Unit and common tests**: `./gradlew :secure-storage:check` runs the common and JVM tests: `SealedBoxTest` (including the RFC 5869 HKDF vector), `StoredKeyTest`,
  `FlatpakSecretBackendTest` (a stand-in portal: secret change → `KeyChanged`, token round trip),
  and `NativeMirrorTest`. `cargo test` in `src/main/native` covers the Linux error classification.
- **Linux E2E**: run `NUCLEUS_SECURE_STORAGE_E2E=1 ./gradlew :secure-storage:jvmTest --rerun`.
  `LinuxSecretServiceE2eTest` runs child JVMs on a private D-Bus session bus, so the user's
  keyring is never touched. It covers:
  - no Secret Service at all;
  - a gnome-keyring unlocked as CI does it, with round trips across processes;
  - 4 processes racing to create a `SafeStorage` key, 5 rounds;
  - a locked keyring with no prompter;
  - a fake Secret Service (`e2e/hanging_secret_service.py`, python3 + Gio) whose prompt never
    completes (both calls time out, the second is not blocked), or is dismissed after two refused
    sessions (`UserCanceled`, the retries work).

  `SecureStorageE2eTest` round-trips through the user's real store.
- **macOS E2E**: the same `NUCLEUS_SECURE_STORAGE_E2E=1 ./gradlew :secure-storage:jvmTest --rerun`
  round-trips `SecureStorageE2eTest` through the user's login keychain (throwaway services,
  deleted again). An unsigned `java` gets no prompt: the items it creates trust it.
- **Data Protection keychain without the entitlement**: lookups answer (`-25300`, not found) while
  every add and delete is refused (`-34018`). `availability()` therefore probes with a delete of
  an item nobody writes, which reports `AccessDenied` and writes nothing; a lookup said
  "available".
- **iOS E2E**: `scripts/secure-storage-ios-e2e.sh [udid]` (default: the booted simulator) runs
  `IosKeychainE2eTortureTest`. A bare test binary cannot reach the keychain (`-25291`), nor an app
  without a `keychain-access-groups` entitlement (`-34018`), so the script links the test binary
  with the entitlements embedded the way Xcode does for the simulator (`__TEXT,__entitlements`
  and `__ents_der`, through `-PsecureStorageIosEntitlements=<dir>`), wraps it in an ad-hoc signed
  app (signing *with* `--entitlements` makes the simulator refuse to launch it) and runs it with
  `NUCLEUS_SECURE_STORAGE_E2E=1`. It covers round trips at every accessibility (read back as
  `pdmn`), an accessibility changed on update, `SafeStorage` with 1 MB and shredding, then the
  torture below. The oracle is a raw `SecItemCopyMatching` listing.
- **Flatpak E2E**: `FlatpakSandboxE2eTest` runs the child JVM under
  `flatpak run --no-documents-portal --filesystem=home --command=<jdk>/bin/java <app>` of an
  installed app (`dev.nucleusframework.Lab//master` by default,
  `NUCLEUS_SECURE_STORAGE_FLATPAK_APP` to change it). That gives a real sandbox, a real portal and
  a real app id.
- **Host portal**: `NUCLEUS_SECURE_STORAGE_PORTAL=1` also calls the portal from the host;
  xdg-desktop-portal answers unsandboxed callers with an empty app id.
- **Android E2E**: `scripts/secure-storage-android-e2e.sh` (`ANDROID_SERIAL` to pick a device)
  installs `examples/secure-storage-android-demo` and runs its suites:
  - the `setUnlockedDeviceRequired` probe;
  - round trips, every accessibility, edge cases (empty, 1 MB, unicode names) and 40 parallel
    calls;
  - no plaintext on disk;
  - `SafeStorage` tamper / `KeyChanged`, and a lost Keystore key;
  - 3 `android:process` services racing for the same keys, 4 rounds;
  - persistence across a `force-stop`.

  With `SECURE_STORAGE_E2E_LOCKED=1`, on a device with a PIN, it also reads while the device is
  locked: `AfterFirstUnlock` readable, `WhenUnlocked` `Unavailable` from 15. Verified on a Galaxy
  A12 (Android 12, no lock screen) and an Android 17 emulator, with and without a PIN.
- **Lab probe** `system.secureStorage`:
  - Write / Read / Delete on an account of service `dev.nucleusframework.lab` (check the item in
    Seahorse, Keychain Access or Credential Manager, and after a restart);
  - self-tests of `SecretStore` and `SafeStorage`;
  - a switch for the Data Protection keychain on macOS;
  - drivable with `-Dlab.probe=system.secureStorage?action=SelfTest`.
- **Torture** (`src/torture/kotlin`, `SecureStorageTorture`, common Kotlin shared by `jvmTest`,
  `iosTest` and the Android demo): seeded, model-checked sequences of every public operation (set, setString, get,
  getString, contains, delete, clear, `SafeStorage` with and without associated data, tampered
  and truncated ciphertexts, `deleteKey`) over hostile names (bidi controls, `${jndi:…}`, path
  traversal, 2 000 chars, emoji, lone surrogates) and values at every size boundary up to 1 MB.
  Every failure prints its step; the seed replays it.
  - **Linux**: `NUCLEUS_SECURE_STORAGE_TORTURE=1 ./gradlew :secure-storage:jvmTest --tests
    '*LinuxSecureStorageTortureTest*' --rerun`, seed printed as `[torture] … seed=`, replayed with
    `-PsecureStorageSeed=<seed>`, scaled with `-PsecureStorageIterations=<n>` (the main fuzz's length, 400 by default; every other
    count follows in proportion). All of it runs on a
    private bus with its own gnome-keyring, and the oracle is libsecret (`e2e/libsecret_dump.py`)
    reading the Secret Service directly, not the library:
    - the seeded fuzz, then a libsecret dump compared with the model;
    - 4 processes fuzzing their own services at once (no interference);
    - a storm of 16 coroutines on one service (own accounts, shared accounts that must hold a
      value some worker wrote, one shared `SafeStorage` key);
    - `kill -9` of a writer mid-loop (the item holds the last finished value or the attempted
      one, never anything else) and during `SafeStorage` key creation (every surviving
      ciphertext still opens);
    - gnome-keyring killed and restarted under a reading process (`Unavailable` while it is gone,
      reads back afterwards);
    - no file descriptor or thread leak over thousands of calls;
    - repeated hung prompts, each bounded by the prompt timeout;
    - the Flatpak store `kill -9`ed during writes (no torn file, leftover temp files swept).
  - **macOS**: `NUCLEUS_SECURE_STORAGE_TORTURE=1 ./gradlew :secure-storage:jvmTest --tests
    '*MacKeychainTortureTest*' --rerun` (same seed and scale properties), on the login keychain
    under throwaway services swept at the end. The oracle is `security dump-keychain`
    (attributes only: reading a secret with `security` would prompt, the items trust only the
    `java` that made them), and a fresh process reads values back:
    - the seeded fuzz, and 4 processes fuzzing at once, each compared with the dump;
    - the storm of 16 coroutines;
    - `kill -9` of a writer (whole value, never a duplicate item) and during key creation (one
      key item, surviving ciphertexts open, the lock released);
    - no descriptor (`/dev/fd`) or thread leak;
    - the Data Protection keychain without its entitlement: `AccessDenied` from `availability()`
      and from every call.
  - **iOS**: `scripts/secure-storage-ios-e2e.sh` runs the fuzz (3 rounds, every accessibility,
    1 MB values) checked against the raw keychain listing, and the storm.
    `NUCLEUS_SECURE_STORAGE_SEED` replays, `NUCLEUS_SECURE_STORAGE_ITERATIONS` scales.
  - **Android**: `examples/secure-storage-android-demo/scripts/torture.sh`
    (`ANDROID_SERIAL`, `ROUNDS`, `STEPS`, `KILLS`, `SEED`) runs the same fuzz and storm on the
    device, then kills a writer in its own `:writer` process at random points
    (`Process.killProcess`) and checks the value and that no temp file is left.

  Bugs it found: temp files of the Flatpak store left behind by `kill -9` (now written under a
  file lock and swept by the next write); a daemon that disappears under an open connection
  reported as `Platform` instead of `Unavailable`; two names differing only in an unpaired
  surrogate addressing the same secret (both encode to U+FFFD), so names must now be valid
  Unicode. On macOS it found `availability()` reporting the Data Protection keychain
  available on a build without the entitlement (above).
- **Windows E2E**: `NUCLEUS_SECURE_STORAGE_E2E=1 ./gradlew :secure-storage:jvmTest --rerun` on
  Windows round-trips `SecureStorageE2eTest` through the Credential Manager and, with Developer
  Mode on, runs `WindowsPackageE2eTest` in real packages registered loose for the run and removed
  after (`WindowsTestPackage`). Each package holds the test JDK (hard links, executables copied:
  an executable hard-linked into two registered packages belongs to the last one) and a copy of
  PowerShell, each reached through an execution alias, which is what gives a process the identity.
  The oracles are outside the library: WinRT's `LocalFolder`, .NET's `ProtectedData.Unprotect` from
  an unpackaged PowerShell, `cmdkey`. It covers:
  - identity, availability and the location;
  - round trips across processes, nothing in the Credential Manager, another package's empty
    store, `AccessDenied` without identity;
  - 4 processes racing to create a `SafeStorage` key, 3 rounds;
  - the seeded fuzz (same seed and scale properties) checked by the DPAPI oracle, and the storm;
  - 3 reader processes during a writer's rewrites (no error over ~900 rewrites);
  - a writer killed mid-write (whole value, temporaries swept);
  - a thread leak check, and uninstalling deleting the secrets.

  `WindowsPackageSecretBackendTest` covers the format with real DPAPI and a stand-in identity.
- **Headless Linux CI**: there is no Secret Service. Start one with
  `dbus-run-session -- sh -c 'echo -n pw | gnome-keyring-daemon --unlock --components=secrets; …'`,
  or reuse `PrivateSessionBus` from the tests.
