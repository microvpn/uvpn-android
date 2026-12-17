// SPDX-License-Identifier: MPL-2.0
/*
 * The app's resources that come from the flavour: its name and colours
 * (values/flavour.xml), the launcher icon and the logo.  uvpn's own
 * flavour, with no assets, keeps the diamond icon drawn in the app's
 * resources.
 */
import org.gradle.api.DefaultTask
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.tasks.InputDirectory
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import java.io.File

abstract class FlavourResTask : DefaultTask() {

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

        val bg = f.colours["background"] ?: "#1C1C1C"
        val accent = f.colours["accent"] ?: "#00FF9C"
        val values = StringBuilder()
        values.append(HEADER).append("<resources>\n")
        values.append("    <string name=\"app_name\" translatable=\"false\">${esc(f.product)}</string>\n")
        values.append("    <color name=\"uvpn_bg\">$bg</color>\n")
        values.append("    <color name=\"accent\">$accent</color>\n")
        values.append("    <color name=\"on_accent\">${onAccent(accent)}</color>\n")
        values.append("    <color name=\"text\">${f.colours["text"] ?: "#FFFFFF"}</color>\n")
        values.append("    <color name=\"orb_on\">${f.colours["orb-on"] ?: accent}</color>\n")
        values.append("    <color name=\"orb_off\">${f.colours["orb-off"] ?: "#8A8F98"}</color>\n")
        values.append("    <bool name=\"flavour_has_logo\">${f.logo != null}</bool>\n")
        values.append("</resources>\n")
        write(out, "values/flavour.xml", values.toString())

        if (f.icon == null) {
            write(out, "mipmap-anydpi-v26/ic_launcher.xml", UVPN_ADAPTIVE)
            write(out, "mipmap/ic_launcher.xml", UVPN_LEGACY)
        } else {
            File(f.dir, f.icon).copyTo(File(out, "drawable-nodpi/flavour_icon.png"))
            write(out, "mipmap-anydpi-v26/ic_launcher.xml", ICON_ADAPTIVE)
            write(out, "mipmap/ic_launcher.xml", ICON_LEGACY)
        }
        if (f.logo == null)
            write(out, "drawable/flavour_logo.xml", NO_LOGO)
        else
            File(f.dir, f.logo).copyTo(File(out, "drawable-nodpi/flavour_logo.png"))
    }

    private fun write(out: File, path: String, text: String) {
        val f = File(out, path)
        f.parentFile.mkdirs()
        f.writeText(text)
    }

    companion object {
        /** A string resource's text: XML, then Android's own escapes */
        fun esc(s: String): String {
            val b = StringBuilder()
            for (c in s) when (c) {
                '&' -> b.append("&amp;")
                '<' -> b.append("&lt;")
                '>' -> b.append("&gt;")
                '\\' -> b.append("\\\\")
                '\'' -> b.append("\\'")
                '"' -> b.append("\\\"")
                '\t' -> b.append(' ')
                else -> b.append(c)
            }
            if (b.startsWith("@") || b.startsWith("?")) b.insert(0, '\\')
            return b.toString()
        }

        /** The label colour on the accent: dark or white, whichever contrasts
         *  more (WCAG relative luminance) */
        fun onAccent(accent: String): String {
            fun lin(c: Int): Double {
                val s = c / 255.0
                return if (s <= 0.03928) s / 12.92 else Math.pow((s + 0.055) / 1.055, 2.4)
            }
            fun lum(hex: String): Double {
                val v = hex.removePrefix("#").toInt(16)
                return 0.2126 * lin(v shr 16 and 0xff) + 0.7152 * lin(v shr 8 and 0xff) + 0.0722 * lin(v and 0xff)
            }
            val dark = "#0B1A13"
            val a = lum(accent)
            val vsDark = (a + 0.05) / (lum(dark) + 0.05)
            val vsWhite = 1.05 / (a + 0.05)
            return if (vsDark >= vsWhite) dark else "#FFFFFF"
        }

        private const val HEADER = "<?xml version=\"1.0\" encoding=\"utf-8\"?>\n" +
            "<!-- Generated from the flavour: do not edit -->\n"

        private const val UVPN_ADAPTIVE = HEADER +
            "<adaptive-icon xmlns:android=\"http://schemas.android.com/apk/res/android\">\n" +
            "    <background android:drawable=\"@color/uvpn_bg\" />\n" +
            "    <foreground android:drawable=\"@drawable/ic_launcher_foreground\" />\n" +
            "    <monochrome android:drawable=\"@drawable/ic_launcher_monochrome\" />\n" +
            "</adaptive-icon>\n"

        // before adaptive icons (Android 7): the diamond on a dark disc
        private const val UVPN_LEGACY = HEADER +
            "<layer-list xmlns:android=\"http://schemas.android.com/apk/res/android\">\n" +
            "    <item>\n" +
            "        <shape android:shape=\"oval\">\n" +
            "            <solid android:color=\"@color/uvpn_bg\" />\n" +
            "        </shape>\n" +
            "    </item>\n" +
            "    <item android:drawable=\"@drawable/ic_launcher_foreground\" />\n" +
            "</layer-list>\n"

        // the flavour's icon whole, inside the mask's safe zone (72 of 108 dp)
        private const val ICON_ADAPTIVE = HEADER +
            "<adaptive-icon xmlns:android=\"http://schemas.android.com/apk/res/android\">\n" +
            "    <background android:drawable=\"@color/uvpn_bg\" />\n" +
            "    <foreground>\n" +
            "        <inset android:drawable=\"@drawable/flavour_icon\" android:inset=\"16.7%\" />\n" +
            "    </foreground>\n" +
            "</adaptive-icon>\n"

        private const val ICON_LEGACY = HEADER +
            "<bitmap xmlns:android=\"http://schemas.android.com/apk/res/android\"\n" +
            "    android:src=\"@drawable/flavour_icon\" />\n"

        // no logo: the orb draws uvpn's diamond (flavour_has_logo false)
        private const val NO_LOGO = HEADER +
            "<color xmlns:android=\"http://schemas.android.com/apk/res/android\"\n" +
            "    android:color=\"@android:color/transparent\" />\n"
    }
}
