package com.gliff.space.core

import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.Base64
import java.util.UUID
import java.util.zip.Inflater

/**
 * Quick Pairing client for Omarchy hosts configured via `scripts/gliff-pair.sh`.
 *
 * Supports two zero-manual-SSH-key flows:
 * 1. **LAN 6-digit PIN fetch:** Connects to `scripts/gliff-pair.sh`'s one-shot local HTTP server
 *    (`http://<host>:<port>/pair?pin=<6-digit>`) discovered via `_gliffpair._tcp.` or typed `host:port`.
 * 2. **Pairing Code (`gliffpair://v1/<base64url>`):** Decodes a self-contained zlib-compressed or
 *    plain Base64url JSON token directly (works over Tailscale or copy-paste).
 */
object QuickPairClient {
    const val SCHEME_PREFIX = "gliffpair://v1/"
    private const val CONNECT_TIMEOUT_MS = 4000
    private const val READ_TIMEOUT_MS = 5000

    /**
     * Parse either a `gliffpair://v1/<base64url>` pairing code or raw JSON payload into a
     * ready-to-save [HostProfile].
     */
    fun parsePairingToken(rawInput: String): Result<HostProfile> = runCatching {
        val trimmed = rawInput.trim()
        require(trimmed.isNotEmpty()) { "Pairing code is empty" }
        val jsonText = when {
            trimmed.startsWith("{") -> trimmed
            trimmed.startsWith(SCHEME_PREFIX, ignoreCase = true) -> {
                val encoded = trimmed.substring(SCHEME_PREFIX.length)
                    .replace("\\s+".toRegex(), "")
                val rawBytes = Base64.getUrlDecoder().decode(encoded)
                decodeMaybeZlib(rawBytes)
            }
            else -> error("Expected a gliffpair://v1/… code or host:port + PIN")
        }
        parseProfileJson(jsonText)
    }

    /**
     * Fetch pairing credentials from a running `scripts/gliff-pair.sh` one-shot LAN server using
     * its 6-digit PIN (must be called off the main thread).
     */
    fun fetchFromLanServer(endpoint: String, pin: String): Result<HostProfile> = runCatching {
        val cleanPin = pin.trim().filter { it.isDigit() }
        require(cleanPin.length == 6) { "Enter the 6-digit PIN shown on Omarchy" }

        val cleanEndpoint = endpoint.trim()
            .removePrefix("http://")
            .removePrefix("https://")
            .trimEnd('/')
        require(cleanEndpoint.contains(':')) { "Expected host:port (e.g. 192.168.10.42:54321)" }

        val url = URL("http://$cleanEndpoint/pair?pin=$cleanPin")
        val conn = (url.openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            useCaches = false
        }
        try {
            val code = conn.responseCode
            val body = (if (code in 200..299) conn.inputStream else conn.errorStream)
                ?.bufferedReader(Charsets.UTF_8)
                ?.use { it.readText() }
                .orEmpty()
            if (code == 403) error("Invalid PIN")
            if (code == 410) error("Pairing session expired — re-run gliff-pair.sh")
            if (code !in 200..299) error("Pairing server returned HTTP $code")
            parseProfileJson(body)
        } finally {
            conn.disconnect()
        }
    }

    internal fun parseProfileJson(jsonText: String): HostProfile {
        val fields = parseFlatJsonObject(jsonText)
        val host = fields["host"].orEmpty().trim()
        require(host.isNotEmpty()) { "Pairing payload missing host" }
        val username = (fields["username"] ?: fields["user"]).orEmpty().trim()
        require(username.isNotEmpty()) { "Pairing payload missing SSH username" }
        val port = (fields["port"]?.toIntOrNull() ?: 22).coerceIn(1, 65535)
        val name = fields["name"].orEmpty().trim().ifEmpty { host }
        val remoteCmd = (fields["remoteCommand"] ?: fields["cmd"])
            .orEmpty()
            .trim()
            .ifEmpty { "gliff-server --stdio --headless" }
        val keyPem = (fields["privateKeyPem"] ?: fields["key"]).orEmpty().trim()
        val mac = WakeOnLan.normalizeMac((fields["macAddress"] ?: fields["mac"]).orEmpty())
            .orEmpty()

        return HostProfile(
            id = UUID.randomUUID().toString(),
            name = name,
            transportType = TransportType.SSH,
            host = host,
            port = port,
            username = username,
            remoteCommand = remoteCmd,
            privateKeyPem = keyPem,
            macAddress = mac,
            prefer444 = true
        )
    }

    /**
     * Minimal RFC-8259 flat JSON object parser (string & primitive values) with zero Android
     * `org.json` stub dependency so Quick Pairing works identically in JVM unit tests and Android.
     */
    internal fun parseFlatJsonObject(src: String): Map<String, String> {
        var i = 0
        val n = src.length
        fun skipWs() {
            while (i < n && src[i].isWhitespace()) i++
        }
        fun readString(): String {
            require(i < n && src[i] == '"') { "Expected JSON string at $i" }
            i++
            val sb = StringBuilder()
            while (i < n) {
                val c = src[i++]
                when (c) {
                    '"' -> return sb.toString()
                    '\\' -> {
                        require(i < n) { "Unterminated escape" }
                        when (val esc = src[i++]) {
                            '"' -> sb.append('"')
                            '\\' -> sb.append('\\')
                            '/' -> sb.append('/')
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000C')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'u' -> {
                                require(i + 4 <= n) { "Invalid unicode escape" }
                                sb.append(src.substring(i, i + 4).toInt(16).toChar())
                                i += 4
                            }
                            else -> sb.append(esc)
                        }
                    }
                    else -> sb.append(c)
                }
            }
            error("Unterminated JSON string")
        }
        fun readPrimitive(): String {
            val start = i
            while (i < n && src[i] != ',' && src[i] != '}' && !src[i].isWhitespace()) i++
            return src.substring(start, i)
        }

        skipWs()
        require(i < n && src[i] == '{') { "Expected JSON object" }
        i++
        val map = LinkedHashMap<String, String>()
        skipWs()
        if (i < n && src[i] == '}') return map
        while (i < n) {
            skipWs()
            val key = readString()
            skipWs()
            require(i < n && src[i] == ':') { "Expected ':' after key $key" }
            i++
            skipWs()
            require(i < n) { "Missing value for key $key" }
            val value = if (src[i] == '"') {
                readString()
            } else {
                readPrimitive().takeUnless { it == "null" }.orEmpty()
            }
            map[key] = value
            skipWs()
            if (i < n && src[i] == ',') {
                i++
                continue
            }
            require(i < n && src[i] == '}') { "Expected ',' or '}' at $i" }
            return map
        }
        error("Unterminated JSON object")
    }

    private fun decodeMaybeZlib(bytes: ByteArray): String {
        if (bytes.isNotEmpty() && bytes[0] == '{'.code.toByte()) {
            return String(bytes, Charsets.UTF_8)
        }
        val inflater = Inflater()
        return try {
            inflater.setInput(bytes)
            val out = ByteArrayOutputStream()
            val buf = ByteArray(4096)
            while (!inflater.finished()) {
                val n = inflater.inflate(buf)
                if (n <= 0) break
                out.write(buf, 0, n)
                if (out.size() > 256 * 1024) error("Pairing payload too large")
            }
            String(out.toByteArray(), Charsets.UTF_8)
        } finally {
            inflater.end()
        }
    }
}
