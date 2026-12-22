package dev.xstreamka.ccsessions.core

import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CancellationException
import java.util.concurrent.TimeUnit
import javax.net.ssl.HttpsURLConnection

/** Отдельные установки терминала и ACP. Версии и имена пакетов не берём из команд проекта. */
internal class AgentPackages(
    private val env: AgentEnvironment, private val active: () -> Boolean = { true },
) {
    private val workingDir by lazy {
        require(env.trusted(env.systemDir))
        Files.createDirectories(env.systemDir.resolve("cc-sessions")).also {
            require(!Files.isSymbolicLink(it) && env.trusted(it))
        }
    }

    fun detect(tool: AgentTool, configured: String): InstalledAgent? =
        if (tool.chat) ChatAgentUpdates.detect(env, tool, configured)
        else CliAgentUpdates.detect(env, tool, configured) { path ->
            val text = run(listOf(path.toString(), "--version"), 10, readVersion = true)
            Regex("""(?m)^(?:codex-cli |claude )?(\d+\.\d+\.\d+)(?: \(Claude Code\))?\s*$""")
                .find(text)?.groupValues?.get(1)?.takeIf(::stableVersion)
        }

    fun latest(tool: AgentTool): String {
        val url = URI.create(REGISTRY + tool.pkg.replace("/", "%2F") + "/latest").toURL()
        val connection = url.openConnection() as HttpsURLConnection
        try {
            connection.connectTimeout = 8_000
            connection.readTimeout = 12_000
            connection.instanceFollowRedirects = false
            connection.useCaches = false
            check(connection.responseCode == 200) { "npm HTTP " + connection.responseCode }
            val json = connection.inputStream.use { it.readNBytes(1024 * 1024) }.toString(Charsets.UTF_8)
            return checkNotNull(agentPackageVersion(json, tool.pkg)) { "Unexpected npm metadata" }
        } finally {
            connection.disconnect()
        }
    }

    private data class Npm(val node: Path, val script: Path)

    private val npm by lazy {
        // Берём тот же Node, которым запускаем чат, даже при нескольких версиях в PATH.
        val node = env.node() ?: return@lazy null
        val script = node.resolveSibling(if (env.windows) "node_modules/npm/bin/npm-cli.js" else "npm")
        if (!env.trusted(script) || !Files.isRegularFile(script)) return@lazy null
        val real = script.toRealPath()
        if (real.fileName.toString() != "npm-cli.js") return@lazy null
        Npm(node, real)
    }

    fun hasInstaller(agent: InstalledAgent): Boolean =
        agent.method == AgentMethod.NATIVE || (agent.method != AgentMethod.EXTERNAL && npm != null)

    fun install(tool: AgentTool, agent: InstalledAgent, version: String) {
        require(newerVersion(version, agent.version))
        when (agent.method) {
            AgentMethod.NATIVE -> {
                require(tool == AgentTool.CLAUDE_CLI && env.executable(agent.path))
                run(listOf(agent.path.toString(), "update"), 180)
            }
            AgentMethod.NPM -> {
                require(!tool.chat)
                val prefix = requireNotNull(agent.prefix)
                require(env.trusted(prefix) && Files.isDirectory(prefix))
                installNpm(tool, version, prefix, global = true)
            }
            AgentMethod.CHAT -> {
                require(tool.chat)
                ChatAgentUpdates.install(env, tool, version) { prefix ->
                    installNpm(tool, version, prefix, global = false)
                }
            }
            AgentMethod.EXTERNAL -> error("Externally managed agent")
        }
    }

    private fun installNpm(tool: AgentTool, version: String, prefix: Path, global: Boolean) {
        val runtime = checkNotNull(npm)
        require(env.trusted(prefix))
        val cmd = buildList {
            add(runtime.node.toString())
            add(runtime.script.toString())
            add("install")
            add("--prefix")
            add(prefix.toString())
            add("--registry=$REGISTRY")
            // Не отправляем запросы к зеркалу, заданному для конкретного scope в конфигурации npm.
            for (scope in listOf("@openai", "@anthropic-ai", "@agentclientprotocol")) add("--$scope:registry=$REGISTRY")
            addAll(listOf("--no-audit", "--no-fund", "--engine-strict", "--fetch-retries=1", "--include=optional"))
            if (global) add("--global") else addAll(listOf("--no-save", "--no-package-lock"))
            // Официальный npm-пакет Claude Code устанавливает бинарник через install.cjs.
            if (tool != AgentTool.CLAUDE_CLI) add("--ignore-scripts")
            add(tool.pkg + "@" + version)
        }
        run(cmd, 240)
    }

    private fun run(command: List<String>, timeout: Long, readVersion: Boolean = false): String {
        val builder = ProcessBuilder(command).directory(workingDir.toFile())
        val child = builder.environment()
        child.clear()
        for ((key, value) in env.env) if (key.uppercase() in ALLOWED_ENV) child[key] = value
        child["PATH"] = env.binDirs.joinToString(if (env.windows) ";" else ":")
        child["CI"] = "1"
        builder.redirectError(ProcessBuilder.Redirect.DISCARD)
        if (!readVersion) builder.redirectOutput(ProcessBuilder.Redirect.DISCARD)
        val process = builder.start()
        try {
            process.outputStream.close()
            val start = System.nanoTime()
            while (!process.waitFor(500, TimeUnit.MILLISECONDS)) {
                if (!active()) throw CancellationException()
                check(System.nanoTime() - start < TimeUnit.SECONDS.toNanos(timeout)) { "Agent command timed out" }
            }
            check(process.exitValue() == 0) { "Agent command exit " + process.exitValue() }
            return if (readVersion) process.inputStream.use { it.readNBytes(1024) }.toString(Charsets.UTF_8) else ""
        } finally {
            if (process.isAlive) {
                process.descendants().use { children -> children.forEach { it.destroyForcibly() } }
                process.destroyForcibly()
            }
        }
    }

    private companion object {
        const val REGISTRY = "https://registry.npmjs.org/"
        val ALLOWED_ENV = setOf("HOME", "USER", "USERPROFILE", "APPDATA", "LOCALAPPDATA", "SYSTEMROOT", "WINDIR",
            "TEMP", "TMP", "TMPDIR", "LANG", "HTTP_PROXY", "HTTPS_PROXY", "NO_PROXY", "NODE_EXTRA_CA_CERTS",
            "SSL_CERT_FILE", "CLAUDE_CONFIG_DIR", "XDG_DATA_HOME", "XDG_CONFIG_HOME", "XDG_CACHE_HOME")
    }
}
