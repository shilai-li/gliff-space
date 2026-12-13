package com.gliff.space.core

/**
 * Helpers for inspecting and rewriting `gliff-server` SSH remote command flags between
 * mirror mode (`--output auto` / `--output <name>`) and headless mode (`--headless`).
 */
object RemoteCommandUtils {

    /**
     * Returns true when [command] explicitly passes `--headless` as a CLI token.
     */
    fun isHeadless(command: String): Boolean {
        val tokens = tokenize(command)
        return tokens.any { it == "--headless" }
    }

    /**
     * Rewrites [command] so `gliff-server` creates a dedicated `--headless` virtual output
     * instead of mirroring a physical output, while preserving other flags (e.g. `--stdio`,
     * `--low-bandwidth`, `env ...`).
     */
    fun toHeadless(command: String): String {
        val tokens = tokenize(command)
        if (tokens.isEmpty()) {
            return "gliff-server --stdio --headless"
        }

        val out = ArrayList<String>(tokens.size + 1)
        var i = 0
        var hasHeadless = false
        while (i < tokens.size) {
            val tok = tokens[i]
            when {
                tok == "--output" -> {
                    i += 1
                    if (i < tokens.size && !tokens[i].startsWith("-")) {
                        i += 1
                    }
                    continue
                }
                tok.startsWith("--output=") -> {
                    i += 1
                    continue
                }
                tok == "--headless" -> {
                    if (!hasHeadless) {
                        out.add(tok)
                        hasHeadless = true
                    }
                }
                else -> out.add(tok)
            }
            i += 1
        }

        if (!hasHeadless) {
            val stdioIdx = out.indexOf("--stdio")
            if (stdioIdx >= 0) {
                out.add(stdioIdx + 1, "--headless")
            } else {
                out.add("--headless")
            }
        }
        return out.joinToString(" ")
    }

    /**
     * Rewrites [command] so `gliff-server` mirrors an output (`--output auto` if no `--output`
     * was already specified), stripping any `--headless` flag.
     */
    fun toMirror(command: String): String {
        val tokens = tokenize(command)
        if (tokens.isEmpty()) {
            return HostProfile.DEFAULT_REMOTE_COMMAND
        }

        val out = ArrayList<String>(tokens.size + 2)
        var hasOutput = false
        for (tok in tokens) {
            if (tok == "--headless") {
                continue
            }
            if (tok == "--output" || tok.startsWith("--output=")) {
                hasOutput = true
            }
            out.add(tok)
        }

        if (!hasOutput) {
            val stdioIdx = out.indexOf("--stdio")
            if (stdioIdx >= 0) {
                out.add(stdioIdx + 1, "--output")
                out.add(stdioIdx + 2, "auto")
            } else {
                out.add("--output")
                out.add("auto")
            }
        }
        return out.joinToString(" ")
    }

    private fun tokenize(command: String): List<String> =
        command.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
}
