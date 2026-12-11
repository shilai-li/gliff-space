package com.gliff.space.core

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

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
    val fixedScale: Float = DEFAULT_COMPUTER_SCALE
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
 * in app-private internal storage.
 */
class HostProfileStore(context: Context) {
    private val file = File(context.filesDir, "host_profiles.json")

    @Synchronized
    fun loadAll(): List<HostProfile> {
        if (!file.exists()) return emptyList()
        return runCatching {
            val arr = JSONArray(file.readText())
            buildList {
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    val type = runCatching {
                        TransportType.valueOf(o.optString("transportType", "SSH"))
                    }.getOrDefault(TransportType.SSH)
                    val resMode = runCatching {
                        ResolutionMode.valueOf(o.optString("resolutionMode", "MATCH_COMPUTER"))
                    }.getOrDefault(ResolutionMode.MATCH_COMPUTER)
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
                            ).toFloat()
                        )
                    )
                }
            }
        }.getOrDefault(emptyList())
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
            arr.put(o)
        }
        val tmp = File(file.parentFile, "${file.name}.tmp")
        tmp.writeText(arr.toString(2))
        tmp.renameTo(file)
    }
}
