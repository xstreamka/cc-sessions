package dev.xstreamka.ccsessions.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files
import java.nio.file.Path

class WslPathsTest {
    @Test
    fun parseLocalhost() {
        assertEquals(
            WslLocation("wsl.localhost", "Ubuntu", "/home/user/p"),
            WslPaths.parse("//wsl.localhost/Ubuntu/home/user/p"),
        )
    }

    @Test
    fun parseVariants() {
        assertEquals(
            WslLocation("wsl$", "Ubuntu-22.04", "/home/user/p"),
            WslPaths.parse("\\\\wsl$\\Ubuntu-22.04\\home\\user\\p\\"),
        )
        val upper = WslPaths.parse("\\\\WSL.LOCALHOST\\Ubuntu\\home\\user\\p")!!
        assertEquals("WSL.LOCALHOST", upper.host)
        assertEquals("Ubuntu", upper.distro)
        assertEquals("/", WslPaths.parse("//wsl.localhost/Ubuntu")!!.linuxPath)
        assertEquals("/", WslPaths.parse("//wsl.localhost/Ubuntu/")!!.linuxPath)
    }

    @Test
    fun parseRejects() {
        for (s in listOf("/home/user/p", "C:/Users/user/p", "C:\\Users\\user\\p", "//server/share/p", "//wsl.localhost/", "")) {
            assertNull(s, WslPaths.parse(s))
        }
    }

    @Test
    fun uncRoot() {
        assertEquals("\\\\wsl.localhost\\Ubuntu\\", WslLocation("wsl.localhost", "Ubuntu", "/x").uncRoot())
    }

    @Test
    fun identityWithoutWsl() {
        val tmp = Files.createTempDirectory("ccs-wsl")
        try {
            val p = ClaudePaths(tmp)
            assertEquals("/a/b", p.toClaude("/a/b"))
            assertEquals("/a/b", p.toHost("/a/b"))
            assertFalse(p.isWsl)
        } finally {
            tmp.toFile().deleteRecursively()
        }
    }

    @Test
    fun wslMapping() {
        val root = Files.createTempDirectory("ccs-wsl")
        try {
            val p = ClaudePaths.forWsl("Ubuntu", root, "/home/user")
            assertEquals(root.resolve("home/user/.claude"), p.configDir)
            assertEquals("/home/user/p", p.toClaude("//wsl.localhost/ubuntu/home/user/p"))
            assertEquals("//wsl.localhost/Debian/x", p.toClaude("//wsl.localhost/Debian/x"))
            assertEquals("C:/x", p.toClaude("C:/x"))
            assertEquals(root.resolve("home/user/p").toString(), p.toHost("/home/user/p"))
            assertEquals("relative/x", p.toHost("relative/x"))
            assertEquals(
                "/home/user/.claude/cc-sessions/bin/cc-sessions-hook",
                p.claudePathOf(root.resolve("home/user/.claude/cc-sessions/bin/cc-sessions-hook")),
            )
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    private fun withRoot(block: (Path) -> Unit) {
        val root = Files.createTempDirectory("ccs-wsl")
        try {
            Files.createDirectories(root.resolve("home/a"))
            Files.createDirectories(root.resolve("home/b"))
            Files.createDirectories(root.resolve("root"))
            block(root)
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun findHome() {
        withRoot { root ->
            // нет ни одной .claude: проект внутри home
            assertEquals("/home/b", WslPaths.findHome(root, "/home/b/p"))
            assertNull(WslPaths.findHome(root, "/srv/p"))
        }
        withRoot { root ->
            Files.createDirectories(root.resolve("home/a/.claude/projects/-srv-p"))
            assertEquals("/home/a", WslPaths.findHome(root, "/srv/p"))
        }
        withRoot { root ->
            Files.createDirectories(root.resolve("root/.claude"))
            assertEquals("/root", WslPaths.findHome(root, "/srv/p"))
        }
        withRoot { root ->
            Files.createDirectories(root.resolve("home/a/.claude"))
            Files.createDirectories(root.resolve("home/b/.claude"))
            assertNull(WslPaths.findHome(root, "/srv/p"))
        }
    }

    @Test
    fun isWithinComparesByPathSegments() {
        assertTrue(ClaudePaths.isWithin("/home/user/proj", "/home/user/proj/src"))
        assertTrue(ClaudePaths.isWithin("/home/user/proj", "/home/user/proj"))
        assertTrue(ClaudePaths.isWithin("/home/user/proj/", "/home/user/proj"))
        assertFalse(ClaudePaths.isWithin("/home/user/proj", "/home/user/proj2"))
        assertFalse(ClaudePaths.isWithin("/home/user/proj", "/home/user/Proj/src"))
        assertTrue(ClaudePaths.isWithin("C:\\p", "C:/p/x"))
    }
}
