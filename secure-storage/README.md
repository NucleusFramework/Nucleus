# Nucleus Secure Storage

Secrets kept by the operating system's credential store, for Kotlin Multiplatform. On desktop the
stores are [keyring-rs](https://github.com/open-source-cooperative/keyring-rs)'s, through a Rust
JNI bridge. All in-process crypto (AES-256-GCM, HKDF, SHA-256) is
[cryptography-kotlin](https://github.com/whyoleg/cryptography-kotlin)'s: the JDK on desktop and
Android, CryptoKit on iOS.

| Platform | `SecretStore` | `SafeStorage` key | Implementation |
|---|---|---|---|
| macOS | Keychain: legacy file keychain (default) or Data Protection keychain | 256-bit, in the Keychain | Rust (JNI), `apple-native-keyring-store` |
| Windows | Credential Manager, local-machine persistence | 256-bit, in the Credential Manager | Rust (JNI), `windows-native-keyring-store` |
| Linux | Secret Service (GNOME Keyring, KWallet, KeePassXC…) | 256-bit, in the Secret Service | Rust (JNI), `zbus-secret-service-keyring-store` |
| Linux, Flatpak | Files encrypted with a key derived from the Secret portal's app secret | 256-bit, in those files | Rust (JNI) portal call + Kotlin |
| iOS | Data Protection keychain | 256-bit, in the keychain | Kotlin/Native |
| Android | Files encrypted with an Android Keystore key | Android Keystore key | Kotlin |

```kotlin
implementation("dev.nucleusframework:nucleus.secure-storage:<version>")

kotlin {
    compilerOptions {
        // The API is new and may still change in a minor release.
        optIn.add("dev.nucleusframework.securestorage.ExperimentalNucleusSecureStorageApi")
    }
}
```

**What it protects against.** Other users of the machine, and anyone reading the disk (a stolen
laptop, a backup). It does not protect against other apps running as the same user on
desktop: Credential Manager, the Secret Service and an allowed keychain item do not isolate apps
from each other. Nothing falls back to an unprotected store: when the OS store is missing, calls
fail with `Unavailable`.

## Secrets: `SecretStore`

```kotlin
val store = SecretStore("com.example.app")

store.setString("refresh-token", token)
val token: String? = store.getString("refresh-token") // null when absent
store.delete("refresh-token")
store.clear() // on sign-out: every secret of the service, SafeStorage keys included
```

- **Bytes or text**: `set` / `get` / `delete` / `contains` take bytes, `setString` / `getString`
  UTF-8 text.
- **Memory**: prefer bytes for long-lived secrets. A returned array is yours to `fill(0)`; a
  `String` cannot be wiped.
- **Calls**: every call suspends and runs off the caller's thread, one at a time per process.
  The stores block on D-Bus or a keychain prompt, so the calls are main-safe.
- **`get`**: returns `null` only when there is no secret; a store that cannot be read throws.
- **Cancelling a call**: the caller resumes at once, but a write already inside the OS store may
  still complete.

**Names are not secret.** Service and account names are stored in the clear on several platforms
(Secret Service labels and attributes, Credential Manager targets): use identifiers, not e-mail
addresses. A reverse-DNS service keeps apps apart; on Windows it may not contain `@`. Names
must be non-empty, without NUL, and valid Unicode: a name with an unpaired surrogate throws
`IllegalArgumentException` (once encoded, two such names would address the same secret).

Keychain items survive the app's uninstallation on iOS and macOS, and desktop secrets survive it
everywhere. Call `clear()` when the user signs out, and on the first launch after a reinstall:
keep a flag in ordinary preferences, which uninstalling removes.

Failures throw `SecureStorageException` with a `SecureStorageError` (new entries may be added; keep
an `else` branch). The message never carries a secret or an account name:

- `Unavailable`: no Secret Service daemon, a locked keychain or device, or a prompt that never
  completed within the prompt timeout (Linux, 120 s, `-Dnucleus.secureStorage.promptTimeoutSeconds`,
  `0` for no limit);
- `AccessDenied`: a missing entitlement;
- `UserCanceled`: the user dismissed a prompt;
- `TooLarge`: Windows caps one secret at 2560 bytes;
- `KeyChanged`: the key that sealed the data is gone, so the data is lost: `delete` it and ask
  the user again;
- `Corrupted`: the data was altered.

Check before offering "remember me":

```kotlin
if (!SecureStorage.availability().isAvailable) hideRememberMe()
```

A secret written here is a plain keyring-rs credential on desktop: `service` / `username`
attributes on Linux, target `<account>@<service>` on Windows, a generic password on macOS. Any
keyring-rs client, `secret-tool` or Keychain Access can read it. The Windows target uses `@` rather
than keyring-rs's default `.`, which made account `a.b` of service `c` and account `a` of service
`b.c` the same credential.

## Encrypting data: `SafeStorage`

The counterpart of Electron's `safeStorage`: data of any size, encrypted with a key that never
leaves the secure store. Keep the ciphertext wherever you like.

```kotlin
val safe = SafeStorage("com.example.app")
val record = "profile:$userId".encodeToByteArray()
file.writeBytes(safe.encryptString(json, associatedData = record))
val json = safe.decryptString(file.readBytes(), associatedData = record)

safe.deleteKey() // every ciphertext of this key is unreadable from now on
```

`associatedData` binds a ciphertext to its record: it is authenticated, not stored, and must be
given again to `decrypt`. A ciphertext copied to another record's place then fails with
`Corrupted` instead of decrypting there.

A ciphertext hides the content, not the length: it is the plaintext's length plus a fixed
overhead. One key safely seals up to 2^32 messages (random 96-bit nonces, NIST SP 800-38D).

A ciphertext whose key is gone fails with `SecureStorageError.KeyChanged`. That happens after
`deleteKey`, after a key was deleted and created again, or on another machine. A ciphertext that
was altered fails with `Corrupted`.

The key is created by the first `encrypt`, under a lock shared by the app's processes. Two
processes starting together therefore end up with the same key, not one each.

## Options

```kotlin
SecretStore(
    "com.example.app",
    SecretStoreOptions(
        accessibility = SecretAccessibility.AfterFirstUnlockThisDeviceOnly, // iOS, macOS Data Protection, Android
        macOsDataProtectionKeychain = true, // needs a Team-ID-signed build with keychain-access-groups
        windowsPackageStore = true, // needs an MSIX / AppX install
    ),
)
```

The default accessibility, `WhenUnlockedThisDeviceOnly`, is the most restrictive one that suits an
app in the foreground, as Apple advises. `ThisDeviceOnly` keeps iOS secrets out of backups
restored on another device, as they already are on Android and desktop. `WhenUnlocked*` makes a
secret unreadable while the device is locked:

- on iOS;
- on the macOS Data Protection keychain;
- on Android 15+ with a secure lock screen (`Unavailable`).

Work that runs in the background (sync, push handlers) needs `AfterFirstUnlockThisDeviceOnly`. Before Android
15 the flag is not applied, because it is broken there.

The macOS **Data Protection keychain** fails with `AccessDenied` (`errSecMissingEntitlement`) in an
unsigned or ad-hoc build, including `gradlew run`: keep the default legacy keychain there. The
legacy keychain works unsigned and under the App Sandbox.

The Windows **package store** keeps the secrets in the app's MSIX package instead of the
Credential Manager: one file per secret in the package's `LocalState`, sealed with DPAPI. Windows
deletes them when the app is uninstalled, no other app shares their names, there is no 2560-byte
limit, and nothing shows in the Credential Manager. It needs package identity, so it fails with
`AccessDenied` in `gradlew run` and in NSIS / MSI installs: turn it on only in the MSIX build, for
example from `ExecutableRuntime.isAppX()`. Moving between the two stores does not copy secrets.

It is not an isolation boundary like the Data Protection keychain: a full-trust app runs as the
user, and any process of that user can read its files and call DPAPI, as it can read the
Credential Manager. Windows' own Credential Locker (`PasswordVault`) is no better there: entries a
packaged full-trust app writes are readable by unpackaged processes and other packages.

## Platform notes

- **Linux without a desktop keyring** (servers, CI, minimal window managers): no daemon owns
  `org.freedesktop.secrets`, so `availability()` reports `Unavailable`. Start `gnome-keyring-daemon`
  or KeePassXC's Secret Service integration.
- **Flatpak**: the Secret Service is out of reach (Flathub does not grant
  `--talk-name=org.freedesktop.secrets`), so the Secret portal is used instead, as libsecret does.
  Secrets live in `$XDG_DATA_HOME/nucleus-secure-storage` inside the sandbox's data directory and
  are not visible in Seahorse. No `finish-args` are needed.
- **Android**: files live in `noBackupFilesDir`, because Keystore keys are never backed up, and are
  deleted with the app. `minSdk` 23. The library's provider sets itself up in the main process.
  Other processes (`android:process` services) must call `SecureStorage.initialize(context)`
  first, for example from `Application.onCreate`.
- **No web target**: a browser keeps nothing out of reach of the page's own scripts, and it can
  evict the site's storage at any time.
- Desktop secrets **survive uninstalling the app**, except in the Windows package store: delete
  them when the user signs out.

Internals: [docs/internals/secure-storage.md](../docs/internals/secure-storage.md).
