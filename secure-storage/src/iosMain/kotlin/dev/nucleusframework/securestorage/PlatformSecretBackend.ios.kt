@file:OptIn(ExperimentalForeignApi::class, BetaInteropApi::class)

package dev.nucleusframework.securestorage

import kotlinx.cinterop.BetaInteropApi
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.withContext
import platform.CoreFoundation.CFDictionaryAddValue
import platform.CoreFoundation.CFDictionaryCreateMutable
import platform.CoreFoundation.CFMutableDictionaryRef
import platform.CoreFoundation.CFRelease
import platform.CoreFoundation.CFStringRef
import platform.CoreFoundation.CFTypeRef
import platform.CoreFoundation.CFTypeRefVar
import platform.CoreFoundation.kCFBooleanFalse
import platform.CoreFoundation.kCFBooleanTrue
import platform.CoreFoundation.kCFTypeDictionaryKeyCallBacks
import platform.CoreFoundation.kCFTypeDictionaryValueCallBacks
import platform.Foundation.CFBridgingRelease
import platform.Foundation.CFBridgingRetain
import platform.Foundation.NSData
import platform.Foundation.create
import platform.Security.SecItemAdd
import platform.Security.SecItemCopyMatching
import platform.Security.SecItemDelete
import platform.Security.SecItemUpdate
import platform.Security.kSecAttrAccessible
import platform.Security.kSecAttrAccessibleAfterFirstUnlock
import platform.Security.kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly
import platform.Security.kSecAttrAccessibleWhenUnlocked
import platform.Security.kSecAttrAccessibleWhenUnlockedThisDeviceOnly
import platform.Security.kSecAttrAccount
import platform.Security.kSecAttrService
import platform.Security.kSecAttrSynchronizable
import platform.Security.kSecClass
import platform.Security.kSecClassGenericPassword
import platform.Security.kSecMatchLimit
import platform.Security.kSecMatchLimitOne
import platform.Security.kSecReturnData
import platform.Security.kSecValueData
import platform.posix.memcpy

// OSStatus values (Security/SecBase.h).
private const val ERR_SEC_SUCCESS = 0
private const val ERR_SEC_USER_CANCELED = -128
private const val ERR_SEC_NOT_AVAILABLE = -25291
private const val ERR_SEC_AUTH_FAILED = -25293
private const val ERR_SEC_DUPLICATE_ITEM = -25299
private const val ERR_SEC_ITEM_NOT_FOUND = -25300
private const val ERR_SEC_INTERACTION_NOT_ALLOWED = -25308
private const val ERR_SEC_MISSING_ENTITLEMENT = -34018

/** One call at a time, off the caller's thread: keychain calls block on `securityd`. */
private val keychainDispatcher: CoroutineDispatcher = Dispatchers.IO.limitedParallelism(1)

internal actual val platformSecretBackend: SecretBackend = IosKeychainSecretBackend

/**
 * Generic password items of the app's default access group in the (Data Protection) keychain:
 * `kSecAttrService` = service, `kSecAttrAccount` = account, the same mapping as keyring-rs's
 * `apple-native-keyring-store`, so a macOS app using the Data Protection keychain and its iOS
 * counterpart sharing an access group see the same items.
 */
internal object IosKeychainSecretBackend : SecretBackend {
    override val backend: SecureStorageBackend
        get() = SecureStorageBackend.DataProtectionKeychain

    override suspend fun probe(options: SecretStoreOptions) =
        withContext(keychainDispatcher) {
            // A lookup of an item nobody writes: not found means the keychain answered.
            val status = copyData("dev.nucleusframework.securestorage.probe", "probe")
            if (status.first != ERR_SEC_ITEM_NOT_FOUND && status.first != ERR_SEC_SUCCESS) throw failure(status.first)
        }

    override suspend fun set(
        service: String,
        account: String,
        secret: ByteArray,
        options: SecretStoreOptions,
    ) = withContext(keychainDispatcher) {
        val data = CFBridgingRetain(secret.toNSData())
        val accessible = options.accessibility.secAttr()
        try {
            val query = itemQuery(service, account)
            val update = dictionary(kSecValueData to data, kSecAttrAccessible to accessible)
            var status = SecItemUpdate(query, update)
            if (status == ERR_SEC_ITEM_NOT_FOUND) {
                CFDictionaryAddValue(query, kSecValueData, data)
                CFDictionaryAddValue(query, kSecAttrAccessible, accessible)
                // Never in iCloud Keychain, explicitly: ThisDeviceOnly levels require it, and the
                // secret stays on the devices the options say.
                CFDictionaryAddValue(query, kSecAttrSynchronizable, kCFBooleanFalse)
                status = SecItemAdd(query, null)
            }
            CFRelease(query)
            CFRelease(update)
            if (status != ERR_SEC_SUCCESS) throw failure(status)
        } finally {
            CFRelease(data)
        }
    }

    override suspend fun get(
        service: String,
        account: String,
        options: SecretStoreOptions,
    ): ByteArray? =
        withContext(keychainDispatcher) {
            val (status, data) = copyData(service, account)
            when (status) {
                ERR_SEC_SUCCESS -> data ?: ByteArray(0)
                ERR_SEC_ITEM_NOT_FOUND -> null
                else -> throw failure(status)
            }
        }

    override suspend fun delete(
        service: String,
        account: String,
        options: SecretStoreOptions,
    ): Boolean =
        withContext(keychainDispatcher) {
            val query = itemQuery(service, account)
            val status = SecItemDelete(query)
            CFRelease(query)
            when (status) {
                ERR_SEC_SUCCESS -> true
                ERR_SEC_ITEM_NOT_FOUND -> false
                else -> throw failure(status)
            }
        }

    /** Every generic password of [service] (the Data Protection keychain deletes all matches). */
    override suspend fun clear(
        service: String,
        options: SecretStoreOptions,
    ): Unit =
        withContext(keychainDispatcher) {
            val serviceRef = CFBridgingRetain(service)
            val query = dictionary(kSecClass to kSecClassGenericPassword, kSecAttrService to serviceRef)
            val status = SecItemDelete(query)
            CFRelease(query)
            CFRelease(serviceRef)
            if (status != ERR_SEC_SUCCESS && status != ERR_SEC_ITEM_NOT_FOUND) throw failure(status)
        }

    private fun copyData(
        service: String,
        account: String,
    ): Pair<Int, ByteArray?> {
        val query = itemQuery(service, account)
        CFDictionaryAddValue(query, kSecReturnData, kCFBooleanTrue)
        CFDictionaryAddValue(query, kSecMatchLimit, kSecMatchLimitOne)
        return try {
            memScoped {
                val result = alloc<CFTypeRefVar>()
                val status = SecItemCopyMatching(query, result.ptr)
                val data =
                    if (status ==
                        ERR_SEC_SUCCESS
                    ) {
                        (CFBridgingRelease(result.value) as? NSData)?.toByteArray()
                    } else {
                        null
                    }
                status to data
            }
        } finally {
            CFRelease(query)
        }
    }

    /** `kSecClass` = generic password, service and account. The caller releases it. */
    private fun itemQuery(
        service: String,
        account: String,
    ): CFMutableDictionaryRef? {
        // Kotlin strings cross into Objective-C as NSString.
        val serviceRef = CFBridgingRetain(service)
        val accountRef = CFBridgingRetain(account)
        val query =
            dictionary(
                kSecClass to kSecClassGenericPassword,
                kSecAttrService to serviceRef,
                kSecAttrAccount to accountRef,
            )
        CFRelease(serviceRef)
        CFRelease(accountRef)
        return query
    }

    private fun dictionary(vararg entries: Pair<CFStringRef?, CFTypeRef?>): CFMutableDictionaryRef? {
        val dictionary =
            CFDictionaryCreateMutable(
                null,
                entries.size.convert(),
                kCFTypeDictionaryKeyCallBacks.ptr,
                kCFTypeDictionaryValueCallBacks.ptr,
            )
        for ((key, value) in entries) CFDictionaryAddValue(dictionary, key, value)
        return dictionary
    }

    private fun SecretAccessibility.secAttr(): CFStringRef? =
        when (this) {
            SecretAccessibility.AfterFirstUnlock -> kSecAttrAccessibleAfterFirstUnlock
            SecretAccessibility.AfterFirstUnlockThisDeviceOnly -> kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly
            SecretAccessibility.WhenUnlocked -> kSecAttrAccessibleWhenUnlocked
            SecretAccessibility.WhenUnlockedThisDeviceOnly -> kSecAttrAccessibleWhenUnlockedThisDeviceOnly
        }

    private fun failure(status: Int): SecureStorageException {
        val error =
            when (status) {
                ERR_SEC_USER_CANCELED -> SecureStorageError.UserCanceled
                ERR_SEC_AUTH_FAILED, ERR_SEC_MISSING_ENTITLEMENT -> SecureStorageError.AccessDenied
                ERR_SEC_INTERACTION_NOT_ALLOWED, ERR_SEC_NOT_AVAILABLE -> SecureStorageError.Unavailable
                ERR_SEC_DUPLICATE_ITEM -> SecureStorageError.Ambiguous
                else -> SecureStorageError.Platform
            }
        return SecureStorageException(error, "Keychain OSStatus $status")
    }
}

internal fun ByteArray.toNSData(): NSData =
    if (isEmpty()) {
        NSData()
    } else {
        usePinned { NSData.create(bytes = it.addressOf(0), length = size.convert()) }
    }

internal fun NSData.toByteArray(): ByteArray {
    val size = length.toInt()
    if (size == 0) return ByteArray(0)
    return ByteArray(size).also { array -> array.usePinned { memcpy(it.addressOf(0), bytes, length) } }
}
