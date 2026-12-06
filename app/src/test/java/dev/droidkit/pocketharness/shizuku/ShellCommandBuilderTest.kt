package dev.droidkit.pocketharness.shizuku

import dev.droidkit.pocketharness.core.SettingNamespace
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ShellCommandBuilderTest {
    @Test
    fun `input commands target the requested display`() {
        assertEquals("input tap 10 20", ShellCommandBuilder.tap(10, 20, displayId = 0))
        assertEquals("input -d 3 tap 10 20", ShellCommandBuilder.tap(10, 20, displayId = 3))
        assertEquals(
            "input -d 3 swipe 10 20 10 20 900",
            ShellCommandBuilder.longPress(10, 20, durationMs = 900L, displayId = 3)
        )
        assertEquals(
            "input -d 4 swipe 1 2 30 40 250",
            ShellCommandBuilder.swipe(1, 2, 30, 40, durationMs = 250L, displayId = 4)
        )
        assertEquals(
            "input swipe 1 2 30 40 250",
            ShellCommandBuilder.swipe(1, 2, 30, 40, durationMs = 250L, displayId = 0)
        )
    }

    @Test
    fun `typeText escapes spaces and shell metacharacters`() {
        assertEquals(
            "input text 'hello%sworld'",
            ShellCommandBuilder.typeText("hello world")
        )

        val metacharacters = "a;b${'$'}(c)`d`|e>&*"
        val command = ShellCommandBuilder.typeText(metacharacters, displayId = 2)
        assertEquals("input -d 2 text 'a;b${'$'}(c)`d`|e>&*'", command)
    }

    @Test
    fun `typeText splits literal percent-s sequences so Android does not decode them as spaces`() {
        assertEquals(
            "input text '50%' && input text 'sale'",
            ShellCommandBuilder.typeText("50%sale")
        )
        assertEquals(
            "input -d 2 text 'printf%' && input -d 2 text 's%sworld'",
            ShellCommandBuilder.typeText("printf%s world", displayId = 2)
        )
    }

    @Test
    fun `typeText escapes embedded single quotes using shell safe quoting`() {
        val command = ShellCommandBuilder.typeText("don't stop")
        assertEquals("input text 'don'\\''t%sstop'", command)
    }

    @Test
    fun `typeText turns newlines into enter key events`() {
        assertEquals(
            "input text 'hello' && input keyevent KEYCODE_ENTER && input text 'world'",
            ShellCommandBuilder.typeText("hello\nworld")
        )
        assertEquals(
            "input -d 7 text 'one' && input -d 7 keyevent KEYCODE_ENTER && input -d 7 keyevent KEYCODE_ENTER && input -d 7 text 'two'",
            ShellCommandBuilder.typeText("one\n\ntwo", displayId = 7)
        )
        assertEquals(
            "input text 'a' && input keyevent KEYCODE_ENTER && input text 'b'",
            ShellCommandBuilder.typeText("a\r\nb")
        )
    }

    @Test
    fun `typeText empty input remains a valid no-op input command`() {
        assertEquals("input text ''", ShellCommandBuilder.typeText(""))
        assertEquals("input -d 2 text ''", ShellCommandBuilder.typeText("", displayId = 2))
    }

    @Test
    fun `typeText rejects NUL bytes`() {
        assertThrows(IllegalArgumentException::class.java) {
            ShellCommandBuilder.typeText("bad\u0000text")
        }
    }

    @Test
    fun `pressKey maps friendly names and accepts numeric keycodes`() {
        assertEquals("input keyevent KEYCODE_HOME", ShellCommandBuilder.pressKey("HOME"))
        assertEquals("input keyevent KEYCODE_HOME", ShellCommandBuilder.pressKey("home"))
        assertEquals("input keyevent KEYCODE_APP_SWITCH", ShellCommandBuilder.pressKey("RECENTS"))
        assertEquals("input keyevent KEYCODE_APP_SWITCH", ShellCommandBuilder.pressKey("APP_SWITCH"))
        assertEquals("input keyevent KEYCODE_BACK", ShellCommandBuilder.pressKey("BACK"))
        assertEquals("input keyevent KEYCODE_DPAD_CENTER", ShellCommandBuilder.pressKey("DPAD_CENTER"))
        assertEquals("input keyevent KEYCODE_ENTER", ShellCommandBuilder.pressKey("KEYCODE_ENTER"))
        assertEquals("input keyevent 4", ShellCommandBuilder.pressKey("4"))
        assertEquals("input -d 9 keyevent KEYCODE_POWER", ShellCommandBuilder.pressKey("POWER", displayId = 9))
    }

    @Test
    fun `pressKey rejects shell injection tokens`() {
        listOf("", "HOME;rm", "HOME && rm", "${'$'}(bad)", "bad key", "bad\nkey").forEach { invalid ->
            assertThrows("expected rejection for $invalid", IllegalArgumentException::class.java) {
                ShellCommandBuilder.pressKey(invalid)
            }
        }
    }

    @Test
    fun `openApp builds monkey launcher command for main display`() {
        assertEquals(
            "monkey -p com.example.app -c android.intent.category.LAUNCHER 1",
            ShellCommandBuilder.openApp("com.example.app")
        )
    }

    @Test
    fun `openApp builds explicit activity command with display targeting`() {
        assertEquals(
            "am start -n com.example.app/.MainActivity",
            ShellCommandBuilder.openApp("com.example.app", activityName = ".MainActivity")
        )
        assertEquals(
            "am start --display 5 -n com.example.app/.MainActivity",
            ShellCommandBuilder.openApp("com.example.app", displayId = 5, activityName = ".MainActivity")
        )
        assertEquals(
            "am start -n com.example.app/.MainActivity",
            ShellCommandBuilder.openApp("com.example.app", activityName = "MainActivity")
        )
        assertEquals(
            "am start -n com.example.app/com.example.app.MainActivity",
            ShellCommandBuilder.openApp("com.example.app", activityName = "com.example.app.MainActivity")
        )
    }

    @Test
    fun `openApp rejects explicit components outside the vetted package`() {
        assertEquals(
            "am start -n com.example.app/.MainActivity",
            ShellCommandBuilder.openApp("com.example.app", activityName = "com.example.app/.MainActivity")
        )
        assertThrows(IllegalArgumentException::class.java) {
            ShellCommandBuilder.openApp("com.example.app", activityName = "com.evil/.MainActivity")
        }
        assertThrows(IllegalArgumentException::class.java) {
            ShellCommandBuilder.openApp("com.example.app", activityName = "com.evil/com.evil.MainActivity")
        }
    }

    @Test
    fun `typeText rejects control characters other than newline`() {
        listOf("bad\ttext", "bad\u0007text", "bad\u001Btext", "bad\u007Ftext").forEach { invalid ->
            assertThrows("expected control character rejection", IllegalArgumentException::class.java) {
                ShellCommandBuilder.typeText(invalid)
            }
        }
    }

    @Test
    fun `openApp quotes inner-class dollar signs`() {
        assertEquals(
            "am start -n 'com.example.app/.Outer${'$'}Inner'",
            ShellCommandBuilder.openApp("com.example.app", activityName = ".Outer${'$'}Inner")
        )
    }

    @Test
    fun `openApp resolves launcher component for virtual displays`() {
        val command = ShellCommandBuilder.openApp("com.example.app", displayId = 8)
        assertTrue(command.contains("cmd package resolve-activity --brief com.example.app"))
        assertTrue(command.contains("am start --display 8 -n \"\$component\""))
        assertTrue(command.startsWith("component=\$("))
    }

    @Test
    fun `openApp validates package and activity names`() {
        listOf("com.example;rm", "com example", "com/example", "").forEach { invalid ->
            assertThrows("expected package rejection for $invalid", IllegalArgumentException::class.java) {
                ShellCommandBuilder.openApp(invalid)
            }
        }
        assertThrows(IllegalArgumentException::class.java) {
            ShellCommandBuilder.openApp("com.example.app", activityName = ".Main;rm")
        }
        assertThrows(IllegalArgumentException::class.java) {
            ShellCommandBuilder.openApp("com.example.app", displayId = -1)
        }
    }

    @Test
    fun `createAlarm builds a skip-ui set-alarm intent command`() {
        assertEquals(
            "am start -W -a android.intent.action.SET_ALARM" +
                " --ei android.intent.extra.alarm.HOUR 7" +
                " --ei android.intent.extra.alarm.MINUTES 30" +
                " --es android.intent.extra.alarm.MESSAGE 'don'\\''t snooze'" +
                " --ez android.intent.extra.alarm.SKIP_UI true",
            ShellCommandBuilder.createAlarm(7, 30, "don't snooze")
        )
        assertThrows(IllegalArgumentException::class.java) {
            ShellCommandBuilder.createAlarm(24, 0, "bad")
        }
        assertThrows(IllegalArgumentException::class.java) {
            ShellCommandBuilder.createAlarm(7, 60, "bad")
        }
    }

    @Test
    fun `settings commands validate keys and quote values`() {
        assertEquals(
            "settings get secure default_input_method",
            ShellCommandBuilder.getSetting(SettingNamespace.SECURE, "default_input_method")
        )
        assertEquals(
            "settings get system screen_brightness",
            ShellCommandBuilder.getSetting("system", "screen_brightness")
        )
        assertEquals(
            "settings put global policy_control 'immersive.full=*'",
            ShellCommandBuilder.setSetting(SettingNamespace.GLOBAL, "policy_control", "immersive.full=*")
        )
        assertEquals(
            "settings put system key 'don'\\''t'",
            ShellCommandBuilder.setSetting("system", "key", "don't")
        )
        assertThrows(IllegalArgumentException::class.java) {
            ShellCommandBuilder.getSetting(SettingNamespace.SYSTEM, "bad;key")
        }
        assertThrows(IllegalArgumentException::class.java) {
            ShellCommandBuilder.setSetting("invalid", "key", "value")
        }
    }

    @Test
    fun `screencap targets the requested display`() {
        assertEquals("screencap -p", ShellCommandBuilder.screencap(0))
        assertEquals("screencap -d 11 -p", ShellCommandBuilder.screencap(11))
        assertThrows(IllegalArgumentException::class.java) {
            ShellCommandBuilder.screencap(-1)
        }
    }

    @Test
    fun `parseTopPackage extracts package from resumed activity records`() {
        val dumpsys = """
            ACTIVITY MANAGER ACTIVITIES
            mResumedActivity: ActivityRecord{9f00d1e u0 com.example.app/.MainActivity t42}
        """.trimIndent()

        assertEquals("com.example.app", ShellCommandBuilder.parseTopPackage(dumpsys, displayId = 0))
    }

    @Test
    fun `parseTopPackage handles topResumedActivity and ResumedActivity spellings`() {
        assertEquals(
            "com.example.top",
            ShellCommandBuilder.parseTopPackage(
                "topResumedActivity=ActivityRecord{111 u0 com.example.top/.Top t7}",
                displayId = 0
            )
        )
        assertEquals(
            "com.example.resumed",
            ShellCommandBuilder.parseTopPackage(
                "ResumedActivity: ActivityRecord{222 u0 com.example.resumed/.Main t8}",
                displayId = 0
            )
        )
    }

    @Test
    fun `parseTopPackage prefers display level resumed markers over focus fallbacks`() {
        val dumpsys = """
            mCurrentFocus=Window{abc u0 com.example.focused/.Popup}
            mResumedActivity: ActivityRecord{111 u0 com.example.mresumed/.Main t1}
            topResumedActivity=ActivityRecord{222 u0 com.example.top/.Main t2}
            ResumedActivity: ActivityRecord{333 u0 com.example.resumed/.Main t3}
        """.trimIndent()

        assertEquals("com.example.resumed", ShellCommandBuilder.parseTopPackage(dumpsys, displayId = 0))
    }

    @Test
    fun `parseTopPackage selects the matching display block`() {
        val dumpsys = """
            Display #0 (activities from top to bottom):
              mResumedActivity: ActivityRecord{111 u0 com.example.zero/.Main t1}
            Display #2 (activities from top to bottom):
              mResumedActivity: ActivityRecord{222 u0 com.example.two/.Ghost t2}
        """.trimIndent()

        assertEquals("com.example.zero", ShellCommandBuilder.parseTopPackage(dumpsys, displayId = 0))
        assertEquals("com.example.two", ShellCommandBuilder.parseTopPackage(dumpsys, displayId = 2))
        assertNull(ShellCommandBuilder.parseTopPackage(dumpsys, displayId = 9))
    }

    @Test
    fun `parseTopPackage uses explicit activity record display suffixes`() {
        val dumpsys = """
            Resumed activities in task display areas (from top to bottom):
              ResumedActivity: ActivityRecord{111 u0 com.example.zero/.Main t1 d0}
              ResumedActivity: ActivityRecord{222 u0 com.example.two/.Ghost t2 d2}
        """.trimIndent()

        assertEquals("com.example.zero", ShellCommandBuilder.parseTopPackage(dumpsys, displayId = 0))
        assertEquals("com.example.two", ShellCommandBuilder.parseTopPackage(dumpsys, displayId = 2))
        assertNull(ShellCommandBuilder.parseTopPackage(dumpsys, displayId = 1))
    }

    @Test
    fun `parseTopPackage supports focused activity fallback lines`() {
        val dumpsys = """
            Display #1 (activities from top to bottom):
              mFocusedActivity: ActivityRecord{222 u0 com.example.focused/.Main t2}
        """.trimIndent()

        assertEquals("com.example.focused", ShellCommandBuilder.parseTopPackage(dumpsys, displayId = 1))
    }

    @Test
    fun `parseTopPackage parses window display focus as a fallback`() {
        val dumpsys = """
            Display: mDisplayId=3 rootTasks=1
              mCurrentFocus=Window{abc123 u0 com.ghost.app/com.ghost.app.MainActivity}
        """.trimIndent()

        assertEquals("com.ghost.app", ShellCommandBuilder.parseTopPackage(dumpsys, displayId = 3))
    }

    @Test
    fun `parseTopPackage uses global top resumed activity as display zero fallback`() {
        val dumpsys = """
            Display #2 (activities from top to bottom):
              mResumedActivity: ActivityRecord{222 u0 com.example.two/.Ghost t2}
            topResumedActivity=ActivityRecord{111 u0 com.example.zero/.Main t1}
        """.trimIndent()

        assertEquals("com.example.two", ShellCommandBuilder.parseTopPackage(dumpsys, displayId = 2))
        assertEquals("com.example.zero", ShellCommandBuilder.parseTopPackage(dumpsys, displayId = 0))
    }

    @Test
    fun `parseTopPackage returns null for malformed or empty output`() {
        assertNull(ShellCommandBuilder.parseTopPackage("", displayId = 0))
        assertNull(ShellCommandBuilder.parseTopPackage("no activity records here", displayId = 0))
        assertNull(
            ShellCommandBuilder.parseTopPackage(
                "mResumedActivity: not-an-activity-record",
                displayId = 0
            )
        )
    }
}
