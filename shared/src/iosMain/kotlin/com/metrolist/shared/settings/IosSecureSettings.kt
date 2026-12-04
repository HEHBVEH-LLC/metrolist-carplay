package com.metrolist.shared.settings

import com.russhwolf.settings.ExperimentalSettingsImplementation
import com.russhwolf.settings.KeychainSettings
import com.russhwolf.settings.Settings
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.ptr
import platform.CoreFoundation.CFDictionaryAddValue
import platform.CoreFoundation.CFDictionaryCreateMutable
import platform.CoreFoundation.CFRelease
import platform.CoreFoundation.CFStringCreateWithCString
import platform.CoreFoundation.kCFStringEncodingUTF8
import platform.CoreFoundation.kCFTypeDictionaryKeyCallBacks
import platform.CoreFoundation.kCFTypeDictionaryValueCallBacks
import platform.Security.SecItemUpdate
import platform.Security.kSecAttrAccessible
import platform.Security.kSecAttrAccessibleAfterFirstUnlock
import platform.Security.kSecAttrService
import platform.Security.kSecClass
import platform.Security.kSecClassGenericPassword

private const val KEYCHAIN_SERVICE = "com.metrolist.MetrolistApp.settings"

@OptIn(ExperimentalSettingsImplementation::class)
internal class IosSecureSettings(
    private val delegate: Settings,
    private val secure: Settings = KeychainSettings(KEYCHAIN_SERVICE),
) : Settings by delegate {
    init {
        migratePlaintextSecrets()
        allowSecretsAfterFirstUnlock()
    }

    override val keys: Set<String>
        get() = delegate.keys + runCatching { secure.keys }.getOrDefault(emptySet())

    override val size: Int
        get() = keys.size

    override fun clear() {
        secure.clear()
        delegate.clear()
    }

    override fun remove(key: String) {
        if (key in secureSettingsKeys) secure.remove(key)
        delegate.remove(key)
    }

    override fun hasKey(key: String): Boolean =
        if (key in secureSettingsKeys) runCatching { secure.hasKey(key) }.getOrDefault(false) else delegate.hasKey(key)

    override fun putString(
        key: String,
        value: String,
    ) {
        if (key !in secureSettingsKeys) {
            delegate.putString(key, value)
            return
        }
        secure.putString(key, value)
        allowSecretsAfterFirstUnlock()
        delegate.remove(key)
    }

    override fun getString(
        key: String,
        defaultValue: String,
    ): String = getStringOrNull(key) ?: defaultValue

    override fun getStringOrNull(key: String): String? =
        if (key in secureSettingsKeys) {
            secure.getStringOrNull(key)
        } else {
            delegate.getStringOrNull(key)
        }

    private fun migratePlaintextSecrets() {
        secureSettingsKeys.forEach { key ->
            val plaintext = delegate.getStringOrNull(key) ?: return@forEach
            if (!secure.hasKey(key)) secure.putString(key, plaintext)
            delegate.remove(key)
        }
    }
}

// KeychainSettings stores items readable only while the phone is unlocked, but CarPlay and lock-screen playback start
// the app with the phone locked; reading the session then fails. Fails harmlessly while locked and retries on the next write or launch.
@OptIn(ExperimentalForeignApi::class)
private fun allowSecretsAfterFirstUnlock() {
    val service = CFStringCreateWithCString(null, KEYCHAIN_SERVICE, kCFStringEncodingUTF8) ?: return
    val query = CFDictionaryCreateMutable(null, 2, kCFTypeDictionaryKeyCallBacks.ptr, kCFTypeDictionaryValueCallBacks.ptr)
    val attributes = CFDictionaryCreateMutable(null, 1, kCFTypeDictionaryKeyCallBacks.ptr, kCFTypeDictionaryValueCallBacks.ptr)
    CFDictionaryAddValue(query, kSecClass, kSecClassGenericPassword)
    CFDictionaryAddValue(query, kSecAttrService, service)
    CFDictionaryAddValue(attributes, kSecAttrAccessible, kSecAttrAccessibleAfterFirstUnlock)
    SecItemUpdate(query, attributes)
    CFRelease(attributes)
    CFRelease(query)
    CFRelease(service)
}
