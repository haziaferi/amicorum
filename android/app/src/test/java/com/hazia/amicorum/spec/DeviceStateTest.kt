package com.hazia.amicorum.spec

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * What the app keeps on the device outside the sync folder (SPEC R12): every SharedPreferences
 * file is a DevicePrefs name, no other local storage appears outside the two known places, and
 * R12's "Kept on the device" table lists exactly those names plus the share folder.
 */
internal object DeviceState {
    const val DEVICE_PREFS = "com/hazia/amicorum/DevicePrefs.kt"

    /** R12's rows that are not preferences files, in table order. */
    val OTHER_STORAGE = listOf("`cacheDir/shared/`", "`noBackupFilesDir/amicorum-device-key.json`")

    /** The one other storage each known file may use; anything else on this list is new storage. */
    private val storage = mapOf(
        "cacheDir" to setOf("com/hazia/amicorum/integrations/ShareIntents.kt"),
        "DataStore" to setOf("com/hazia/amicorum/widget/FriendSummaryState.kt"),
        // getLocation()'s path, which Glance requires and may delete; nothing reads or writes it.
        // AppContainer: the phone's sealed copy of the vault's data key (DeviceKeyFile).
        "noBackupFilesDir" to setOf("com/hazia/amicorum/widget/FriendSummaryState.kt", "com/hazia/amicorum/AppContainer.kt"),
    ) + listOf(
        "filesDir", "getExternalFilesDir", "CacheDir", "dataDir", "openFileOutput", "openFileInput", "getDir(", "dataStore",
        "getDatabasePath", "openOrCreateDatabase", "SQLiteOpenHelper", "RoomDatabase",
        "getDefaultSharedPreferences", "createDeviceProtectedStorageContext",
    ).associateWith { emptySet() }

    /** Main sources, path below src/main/java to text. */
    fun sources(root: File): Map<String, String> {
        val main = File(root, "android/app/src/main/java")
        return main.walkTopDown().filter { it.isFile && it.extension == "kt" }
            .associate { it.relativeTo(main).invariantSeparatorsPath to it.readText() }
    }

    fun check(sources: Map<String, String>, spec: List<String>): List<String> {
        val problems = mutableListOf<String>()
        val names = Regex("""const val (\w+) = "([^"]+)"""").findAll(sources[DEVICE_PREFS].orEmpty())
            .associate { it.groupValues[1] to it.groupValues[2] }
        if (names.isEmpty()) return listOf("$DEVICE_PREFS: no names found")

        // A call names its file as DevicePrefs.X, or through a constant set to DevicePrefs.X.
        val ref = Regex("""^(?:[\w.]*\.)?DevicePrefs\.(\w+)$""")
        fun alias(id: String, rel: String): String? {
            val def = Regex("""const val $id = (?:[\w.]*\.)?DevicePrefs\.(\w+)""")
            return (sources[rel]?.let(def::find) ?: sources.values.firstNotNullOfOrNull(def::find))?.groupValues?.get(1)
        }
        val used = mutableSetOf<String>()
        for ((rel, text) in sources) for (m in Regex("""getSharedPreferences\(\s*([^,)]+)""").findAll(text)) {
            val arg = m.groupValues[1].trim()
            val name = ref.find(arg)?.groupValues?.get(1) ?: if (arg.matches(Regex("""\w+"""))) alias(arg, rel) else null
            if (name == null || name !in names) problems += "$rel: getSharedPreferences($arg) is not a DevicePrefs name"
            else used += name
        }
        (names.keys - used).forEach { problems += "$DEVICE_PREFS: $it is never opened" }

        for ((rel, text) in sources) {
            val code = text.lines().filterNot { it.trimStart().let { l -> l.startsWith("//") || l.startsWith("*") || l.startsWith("/*") } }
            for ((token, allowed) in storage) {
                if (rel !in allowed && code.any { token in it }) problems += "$rel: uses $token, storage R12 does not list"
            }
        }

        val start = spec.indexOfFirst { it.matches(Regex("""^### [A-Z]-R12 .*""")) }
        if (start < 0) return problems + "SPEC.md: no R12"
        val end = spec.drop(start + 1).indexOfFirst { it.startsWith("### ") }.let { if (it < 0) spec.size else start + 1 + it }
        val rows = spec.subList(start, end).dropWhile { !it.startsWith("| Kept on the device |") }.drop(2)
            .takeWhile { it.startsWith("|") }.map { it.split("|")[1].trim() }
        val listed = rows.filter { it.endsWith(" preferences") }.map { it.removeSuffix(" preferences").trim('`') }
        if (listed.sorted() != names.values.sorted()) problems += "SPEC.md R12 lists preferences $listed, the code opens ${names.values.sorted()}"
        val others = rows.filterNot { it.endsWith(" preferences") }
        if (others != OTHER_STORAGE) problems += "SPEC.md R12 lists other storage $others, the code keeps $OTHER_STORAGE"
        return problems
    }
}

class DeviceStateTest {
    private val root = repoRoot()
    private val sources = DeviceState.sources(root)
    private val spec = File(root, "SPEC.md").readLines()

    @Test fun theCodeKeepsOnlyWhatR12Lists() =
        assertEquals("", DeviceState.check(sources, spec).joinToString("\n"))

    /** Each check named above can fail: one fault at a time, and the right problem is reported. */
    @Test fun eachCheckCanFail() {
        assertTrue(sources.size > 50)
        val onboarding = "com/hazia/amicorum/ui/screens/home/Onboarding.kt"
        fun fails(expect: String, sources: Map<String, String> = this.sources, spec: List<String> = this.spec) {
            val problems = DeviceState.check(sources, spec)
            assertTrue("expected \"$expect\" in $problems", problems.any { expect in it })
        }
        fails("is not a DevicePrefs name", sources + ("x/New.kt" to """val p = c.getSharedPreferences("extra", 0)"""))
        fails("is not a DevicePrefs name", sources + ("x/New.kt" to "const val P = \"x\"\nval p = c.getSharedPreferences(P, 0)"))
        fails("ONBOARDING is never opened",
            sources + (onboarding to sources.getValue(onboarding).replace("com.hazia.amicorum.DevicePrefs.ONBOARDING", "DevicePrefs.WIDGET")))
        fails("uses filesDir", sources + ("x/New.kt" to "val f = File(context.filesDir, \"a\")"))
        fails("uses noBackupFilesDir", sources + ("x/New.kt" to "val f = File(context.noBackupFilesDir, \"a\")"))
        fails("uses cacheDir",sources + ("x/New.kt" to "val f = context.cacheDir"))
        fails("lists preferences", spec = spec.filterNot { it.startsWith("| `install` preferences") })
        fails("lists other storage", spec = spec.filterNot { it.startsWith("| `cacheDir/shared/`") })
        fails("no R12", spec = spec.map { it.replace("-R12 ", "-R99 ") })
    }
}
