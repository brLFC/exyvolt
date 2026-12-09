package com.exyvolt.app.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Tests the persistent session protocol using plain sh instead of su. */
class RootSessionTest {
    private fun <T> withSession(block: (RootSession) -> T): T {
        val s = RootSession.start(listOf("sh"))
        try {
            return block(s)
        } finally {
            s.close()
        }
    }

    @Test
    fun runsCommandsInTheSameOpenShell() = withSession { s ->
        assertEquals(ShellResult(0, "oi", ""), s.run("echo oi", 5_000))
        assertEquals(ShellResult(3, "saida", "erro"), s.run("echo saida; echo erro >&2; exit 3", 5_000))
        // No trailing \n.
        assertEquals("abc", s.run("printf abc", 5_000)!!.stdout)
        // Many read chunks before the sentinel marker.
        val many = s.run("i=0; while [ \$i -lt 3000 ]; do echo linha\$i; i=\$((i+1)); done", 5_000)!!.stdout.lines()
        assertEquals(3000, many.size)
        assertEquals("linha2999", many.last())
        assertTrue(s.alive)
    }

    @Test
    fun eachCommandIsIsolated() = withSession { s ->
        s.run("X=1; cd /", 5_000)
        assertEquals("vazio", s.run("echo \${X:-vazio}", 5_000)!!.stdout)
        // Unclosed quote: syntax error stays inside the subshell, just like su -c.
        assertNotEquals(0, s.run("echo 'sem fim", 5_000)!!.exitCode)
        // stdin is /dev/null: a command reading stdin cannot consume subsequent commands.
        assertEquals(ShellResult(0, "", ""), s.run("cat", 5_000))
        // Leading '-': treated as a command, not an option to eval.
        assertNotEquals(0, s.run("-x", 5_000)!!.exitCode)
        assertEquals("ainda", s.run("echo ainda", 5_000)!!.stdout)
        assertTrue(s.alive)
    }

    @Test
    fun timeoutClosesTheSession() = withSession { s ->
        val res = s.run("sleep 5", 300)!!
        assertEquals(124, res.exitCode)
        assertEquals(CoreText.Res(CoreTextKey.SHELL_TIMEOUT, 0L), res.stderrUi)
        assertFalse(s.alive)
    }

    @Test
    fun deadSessionIsReported() = withSession { s ->
        // Command kills the session's own shell.
        assertNotEquals(0, s.run("kill \$\$", 5_000)!!.exitCode)
        assertFalse(s.alive)
        // Already closed: command is not even written and can be retried on a fresh session without running twice.
        assertNull(s.run("echo oi", 5_000))
    }
}
