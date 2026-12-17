// SPDX-License-Identifier: MPL-2.0
/*
 * The app's code that comes from the flavour: FlavourTexts, its texts by
 * the contract's keys, defaults filled in, which the managed screens show
 * and their tests check against the contract's vectors; and
 * FlavourProvider, which makes the flavour's provider (managed mode), or
 * none.
 */
import org.gradle.api.DefaultTask
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.tasks.InputDirectory
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import java.io.File

abstract class FlavourCodeTask : DefaultTask() {

    @get:InputDirectory
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val flavourDir: DirectoryProperty

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    @TaskAction
    fun generate() {
        val f = Flavour.load(flavourDir.get().asFile)
        val out = outputDir.get().asFile
        out.deleteRecursively()
        write(out, "FlavourTexts.kt", texts(f.texts))
        write(out, "FlavourProvider.kt", provider(f.provider))
    }

    private fun write(out: File, name: String, text: String) {
        val file = File(out, "io/uvpn/android/$name")
        file.parentFile.mkdirs()
        file.writeText(text)
    }

    companion object {
        const val HEADER = "// Generated from the flavour: do not edit\npackage io.uvpn.android\n\n"

        fun texts(texts: Map<String, String>): String {
            val b = StringBuilder(HEADER)
            b.append("/** The flavour's texts by key (GUI contract, section 5), defaults filled in */\n")
            b.append("internal object FlavourTexts {\n")
            b.append("    val all: Map<String, String> = mapOf(\n")
            for ((k, v) in texts) b.append("        ${kstr(k)} to ${kstr(v)},\n")
            b.append("    )\n\n")
            b.append("    /** The text of @key; \"\" for a key it does not have */\n")
            b.append("    operator fun get(key: String): String = all[key] ?: \"\"\n")
            b.append("}\n")
            return b.toString()
        }

        fun provider(provider: String?) = HEADER +
            "import io.uvpn.android.provider.Provider\n\n" +
            "/** The flavour's provider, or none: not a managed build */\n" +
            "internal object FlavourProvider {\n" +
            "    fun create(): Provider? = ${if (provider == null) "null" else "$provider()"}\n" +
            "}\n"

        /** @s as a Kotlin string literal */
        fun kstr(s: String): String {
            val b = StringBuilder("\"")
            for (c in s) when {
                c == '\\' -> b.append("\\\\")
                c == '"' -> b.append("\\\"")
                c == '$' -> b.append("\\$")
                c.code in 0x20..0x7e -> b.append(c)
                else -> b.append(String.format("\\u%04x", c.code))
            }
            return b.append('"').toString()
        }
    }
}
