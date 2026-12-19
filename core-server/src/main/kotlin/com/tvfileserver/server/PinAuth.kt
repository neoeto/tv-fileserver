package com.tvfileserver.server

import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap

/**
 * Optional 4-digit PIN authentication manager for protecting LAN uploads and file ops.
 */
class PinAuth(
    @Volatile var enabled: Boolean = false,
    @Volatile private var pinCode: String = generatePin()
) {
    private val random = SecureRandom()
    private val tokens = ConcurrentHashMap<String, Long>()

    fun currentPin(): String = pinCode

    fun updateConfig(enabled: Boolean, newPin: String? = null) {
        val changedPin = newPin != null && newPin != pinCode
        this.enabled = enabled
        if (newPin != null) {
            require(newPin.matches(Regex("^\\d{4,6}$"))) { "PIN must be 4-6 digits" }
            this.pinCode = newPin
        }
        if (!enabled || changedPin) {
            tokens.clear()
        }
    }

    fun regeneratePin(): String {
        val next = generatePin()
        pinCode = next
        tokens.clear()
        return next
    }

    fun isAuthorized(request: HttpRequest): Boolean {
        if (!enabled) return true
        val token = extractToken(request) ?: return false
        val expiresAt = tokens[token] ?: return false
        if (System.currentTimeMillis() > expiresAt) {
            tokens.remove(token)
            return false
        }
        return true
    }

    fun login(submittedPin: String): String? {
        if (!enabled) {
            return createToken()
        }
        if (submittedPin.trim() != pinCode) {
            return null
        }
        return createToken()
    }

    private fun createToken(): String {
        val bytes = ByteArray(24)
        random.nextBytes(bytes)
        val token = bytes.joinToString("") { "%02x".format(it) }
        // Session valid for 12 hours
        tokens[token] = System.currentTimeMillis() + 12L * 60L * 60L * 1000L
        return token
    }

    private fun extractToken(request: HttpRequest): String? {
        request.header("x-auth-token")?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
        request.cookie(COOKIE_NAME)?.takeIf { it.isNotEmpty() }?.let { return it }
        request.queryParams["token"]?.takeIf { it.isNotEmpty() }?.let { return it }
        return null
    }

    companion object {
        const val COOKIE_NAME = "tvfs_token"

        fun generatePin(): String {
            val rnd = SecureRandom()
            return (1000 + rnd.nextInt(9000)).toString()
        }
    }
}
