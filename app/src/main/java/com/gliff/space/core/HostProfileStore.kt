package com.gliff.space.core

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.KeyStore
import java.util.Base64
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

internal object ProfileCrypto {
    private const val PREFIX = "GLIFFENC1:"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"
    private const val IV_LENGTH_BYTES = 12
    private const val TAG_LENGTH_BITS = 128

    fun isEncrypted(raw: String): Boolean = raw.startsWith(PREFIX)

    fun encrypt(plaintext: String, key: SecretKey): String {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key)
        val iv = cipher.iv
        require(iv != null && iv.size == IV_LENGTH_BYTES) {
            "Unexpected GCM IV size: ${iv?.size}"
        }
        val ciphertext = cipher.doFinal(plaintext.toByteArray(Charsets.UTF_8))
        val combined = ByteArray(iv.size + ciphertext.size)
        System.arraycopy(iv, 0, combined, 0, iv.size)
        System.arraycopy(ciphertext, 0, combined, iv.size, ciphertext.size)
        return PREFIX + Base64.getEncoder().encodeToString(combined)
    }

    fun decrypt(encoded: String, key: SecretKey): String {
        require(isEncrypted(encoded)) { "Payload is not encrypted with $PREFIX" }
        val raw = Base64.getDecoder().decode(encoded.substring(PREFIX.length).trim())
        require(raw.size > IV_LENGTH_BYTES + (TAG_LENGTH_BITS / 8)) {
            "Encrypted payload too short"
        }
        val iv = raw.copyOfRange(0, IV_LENGTH_BYTES)
        val ciphertext = raw.copyOfRange(IV_LENGTH_BYTES, raw.size)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_LENGTH_BITS, iv))
        return String(cipher.doFinal(ciphertext), Charsets.UTF_8)
    }
}

enum class TransportType {
    SSH,
    TCP
}

enum class ResolutionMode {
    /** Match the remote computer's primary Hyprland monitor (auto-probed over SSH, or fallback size over TCP). */
    MATCH_COMPUTER,
    /** Dynamically resize the headless output to match the PICO spatial window at 1x scale. */
    FIT_WINDOW,
    /** Fixed width x height @ scale. */
    CUSTOM
}

enum class DeskLayoutPreset(
    val title: String,
    val subtitle: String,
    val wingSides: List<WindowSide>
) {
    SINGLE("Single Screen", "Main window only", emptyList()),
    DUAL_LEFT("Dual · Left Wing", "Main + Left headless wing", listOf(WindowSide.LEFT)),
    DUAL_RIGHT("Dual · Right Wing", "Main + Right headless wing", listOf(WindowSide.RIGHT)),
    TRIPLE("Triple Desk", "Left + Main + Right wings", listOf(WindowSide.LEFT, WindowSide.RIGHT))
}

data class HostProfile(
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    val transportType: TransportType = TransportType.SSH,
    val host: String,
    val port: Int = 22,
    val username: String = "",
    val remoteCommand: String = DEFAULT_REMOTE_COMMAND,
    val privateKeyPem: String = "",
    val passphrase: String = "",
    val password: String = "",
    val hostKeyFingerprint: String = "",
    val resolutionMode: ResolutionMode = ResolutionMode.MATCH_COMPUTER,
    val fixedWidth: Int = DEFAULT_COMPUTER_WIDTH,
    val fixedHeight: Int = DEFAULT_COMPUTER_HEIGHT,
    val fixedScale: Float = DEFAULT_COMPUTER_SCALE,
    val prefer444: Boolean = true,
    val deskLayout: DeskLayoutPreset = DeskLayoutPreset.SINGLE,
    val macAddress: String = ""
) {
    fun displayLabel(): String {
        if (name.isNotBlank()) return name
        return when (transportType) {
            TransportType.SSH -> if (username.isNotBlank()) "$username@$host" else host
            TransportType.TCP -> "$host:$port"
        }
    }

    fun endpointSummary(): String = when (transportType) {
        TransportType.SSH -> "$username@$host:$port · $remoteCommand"
        TransportType.TCP -> "tcp://$host:$port (dev)"
    }

    companion object {
        const val DEFAULT_REMOTE_COMMAND = "gliff-server --stdio --output auto"
        const val DEFAULT_COMPUTER_WIDTH = 3072
        const val DEFAULT_COMPUTER_HEIGHT = 1920
        const val DEFAULT_COMPUTER_SCALE = 2.0f
    }
}

/**
 * Stores saved host profiles (including imported SSH private keys and TOFU host fingerprints)
 * in app-private internal storage, encrypted at rest with an Android Keystore AES-256-GCM key.
 * Transparently migrates legacy plaintext JSON files on first load.
 */
class HostProfileStore(context: Context) {
    private val file = File(context.filesDir, "host_profiles.json")
    private var cachedProfiles: List<HostProfile>? = null

    @Synchronized
    fun loadAll(): List<HostProfile> {
        cachedProfiles?.let { return it }
        if (!file.exists()) {
            cachedProfiles = emptyList()
            return emptyList()
        }
        val loaded = runCatching {
            val raw = file.readText()
            val wasEncrypted = ProfileCrypto.isEncrypted(raw)
            val json = if (wasEncrypted) {
                val key = getOrCreateKey() ?: error("Keystore key unavailable")
                ProfileCrypto.decrypt(raw, key)
            } else {
                raw
            }
            val arr = JSONArray(json)
            val profiles = buildList {
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    val type = runCatching {
                        TransportType.valueOf(o.optString("transportType", "SSH"))
                    }.getOrDefault(TransportType.SSH)
                    val resMode = runCatching {
                        ResolutionMode.valueOf(o.optString("resolutionMode", "MATCH_COMPUTER"))
                    }.getOrDefault(ResolutionMode.MATCH_COMPUTER)
                    val deskLayout = runCatching {
                        DeskLayoutPreset.valueOf(o.optString("deskLayout", "SINGLE"))
                    }.getOrDefault(DeskLayoutPreset.SINGLE)
                    add(
                        HostProfile(
                            id = o.optString("id", UUID.randomUUID().toString()),
                            name = o.optString("name", ""),
                            transportType = type,
                            host = o.optString("host", ""),
                            port = o.optInt("port", if (type == TransportType.SSH) 22 else 9000),
                            username = o.optString("username", ""),
                            remoteCommand = o.optString(
                                "remoteCommand",
                                HostProfile.DEFAULT_REMOTE_COMMAND
                            ),
                            privateKeyPem = o.optString("privateKeyPem", ""),
                            passphrase = o.optString("passphrase", ""),
                            password = o.optString("password", ""),
                            hostKeyFingerprint = o.optString("hostKeyFingerprint", ""),
                            resolutionMode = resMode,
                            fixedWidth = o.optInt("fixedWidth", HostProfile.DEFAULT_COMPUTER_WIDTH),
                            fixedHeight = o.optInt("fixedHeight", HostProfile.DEFAULT_COMPUTER_HEIGHT),
                            fixedScale = o.optDouble(
                                "fixedScale",
                                HostProfile.DEFAULT_COMPUTER_SCALE.toDouble()
                            ).toFloat(),
                            prefer444 = o.optBoolean("prefer444", true),
                            deskLayout = deskLayout,
                            macAddress = o.optString("macAddress", "")
                        )
                    )
                }
            }
            if (!wasEncrypted && profiles.isNotEmpty()) {
                // Transparently upgrade legacy plaintext profiles to AES-256-GCM at rest.
                runCatching { persist(profiles) }
            }
            profiles
        }.onFailure { err ->
            Log.e(TAG, "Failed to load saved host profiles", err)
        }.getOrDefault(emptyList())
        cachedProfiles = loaded
        return loaded
    }

    @Synchronized
    fun save(profile: HostProfile): List<HostProfile> {
        val current = loadAll().toMutableList()
        val idx = current.indexOfFirst { it.id == profile.id }
        if (idx >= 0) {
            current[idx] = profile
        } else {
            current.add(profile)
        }
        persist(current)
        return current
    }

    @Synchronized
    fun delete(profileId: String): List<HostProfile> {
        val updated = loadAll().filterNot { it.id == profileId }
        persist(updated)
        return updated
    }

    @Synchronized
    fun updateFingerprint(profileId: String, fingerprint: String) {
        val current = loadAll().toMutableList()
        val idx = current.indexOfFirst { it.id == profileId }
        if (idx >= 0 && current[idx].hostKeyFingerprint != fingerprint) {
            current[idx] = current[idx].copy(hostKeyFingerprint = fingerprint)
            persist(current)
        }
    }

    @Synchronized
    fun updateMacAddress(profileId: String, macAddress: String) {
        val normalized = WakeOnLan.normalizeMac(macAddress) ?: return
        val current = loadAll().toMutableList()
        val idx = current.indexOfFirst { it.id == profileId }
        if (idx >= 0 && current[idx].macAddress != normalized) {
            current[idx] = current[idx].copy(macAddress = normalized)
            persist(current)
        }
    }

    private fun persist(profiles: List<HostProfile>) {
        val arr = JSONArray()
        for (p in profiles) {
            val o = JSONObject()
                .put("id", p.id)
                .put("name", p.name)
                .put("transportType", p.transportType.name)
                .put("host", p.host)
                .put("port", p.port)
                .put("username", p.username)
                .put("remoteCommand", p.remoteCommand)
                .put("privateKeyPem", p.privateKeyPem)
                .put("passphrase", p.passphrase)
                .put("password", p.password)
                .put("hostKeyFingerprint", p.hostKeyFingerprint)
                .put("resolutionMode", p.resolutionMode.name)
                .put("fixedWidth", p.fixedWidth)
                .put("fixedHeight", p.fixedHeight)
                .put("fixedScale", p.fixedScale.toDouble())
                .put("prefer444", p.prefer444)
                .put("deskLayout", p.deskLayout.name)
                .put("macAddress", p.macAddress)
            arr.put(o)
        }
        val plaintext = arr.toString(2)
        val payload = getOrCreateKey()?.let { key ->
            runCatching { ProfileCrypto.encrypt(plaintext, key) }
                .onFailure { Log.w(TAG, "Profile encryption failed; falling back to app-private storage", it) }
                .getOrNull()
        } ?: plaintext
        val tmp = File(file.parentFile, "${file.name}.tmp")
        tmp.writeText(payload)
        tmp.renameTo(file)
        cachedProfiles = profiles.toList()
    }

    private fun getOrCreateKey(): SecretKey? = runCatching {
        val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        val existing = ks.getKey(KEY_ALIAS, null) as? SecretKey
        if (existing != null) return@runCatching existing
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        val spec = KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        gen.init(spec)
        gen.generateKey()
    }.onFailure { err ->
        Log.w(TAG, "AndroidKeyStore unavailable for profile encryption", err)
    }.getOrNull()

    companion object {
        private const val TAG = "HostProfileStore"
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val KEY_ALIAS = "gliff_space_profiles_v1"
    }
}
