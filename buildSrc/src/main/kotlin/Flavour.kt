// SPDX-License-Identifier: MPL-2.0
/*
 * The flavour: a build's branding and mode, from a folder holding one
 * flavour.json and its assets, the file every uvpn GUI builds from
 * (uvpn's docs/GUI-CONTRACT.md, section 5).  Its rules are checked here,
 * and a file they refuse fails the build, naming the key at fault; the
 * contract's flavour.json vectors are their cases.
 *
 * Android adds an "android" object, which the other platforms ignore:
 * "package", the application id a branded build is published under
 * (uvpn's own flavour keeps io.uvpn.android; any other names its own);
 * in managed mode "provider", the class of the flavour's provider,
 * "sources", the folder in the flavour holding its Kotlin sources, and
 * "native", the folder holding its CMakeLists.txt, for native code.
 */
import groovy.json.JsonSlurper
import java.io.File

class FlavourRefused(val key: String, why: String) : Exception("$key: $why")

class Flavour(
    val dir: File?,
    val id: String,
    val product: String,
    val managed: Boolean,
    val logo: String?,
    val icon: String?,
    val colours: Map<String, String>,
    val texts: Map<String, String>,
    val support: String?,
    val packageName: String,
    val provider: String?,
    val sources: String?,
    val native: String?,
) {
    companion object {
        const val UVPN_PACKAGE = "io.uvpn.android"

        /** The English defaults, and every text key a flavour may set */
        val TEXTS: Map<String, String> = linkedMapOf(
            "sign_in" to "Sign in",
            "sign_out" to "Sign out",
            "remove_device" to "Remove this device",
            "remove_confirm" to "Remove this device? It will need to be set up again the next time you sign in.",
            "remove_confirm_ok" to "Remove",
            "removing" to "Removing this device…",
            "set_up" to "Sign in to set up this device.",
            "signed_out" to "Signed out.",
            "connect" to "Connect",
            "disconnect" to "Disconnect",
            "cancel" to "Cancel",
            "signing_in" to "Signing in…",
            "connecting" to "Connecting…",
            "disconnecting" to "Disconnecting…",
            "in_use" to "In use by another user",
            "not_set_up" to "This app is not set up on this computer. Ask your administrator.",
            "starting" to "Starting…",
            "error.generic" to "Something went wrong.",
            "error.network" to "Cannot reach the server. Check your connection.",
            "error.denied" to "The sign-in was refused.",
            "error.revoked" to "This device was removed. Sign in again.",
            "error.device" to "This device was not accepted.",
            "error.timeout" to "There was no answer. Try again.",
            "error.server" to "The server failed. Try again later.",
            "error.cancelled" to "",
            "reason.user" to "",
            "reason.signed-out" to "Signed out.",
            "reason.error" to "The connection stopped because of an error.",
            "reason.suspended" to "Your organisation has paused your access.",
            "reason.posture" to "This device does not meet your organisation's requirements.",
        )
        val COLOURS = listOf("accent", "background", "text", "orb-on", "orb-off")

        // what a shown text drops before it is measured: controls, and the
        // marks that reorder or hide text
        private val DROP = Regex("[\\u0000-\\u001f\\u007f-\\u009f\\u061c\\u200b-\\u200f" +
            "\\u202a-\\u202e\\u2060-\\u2069\\ufeff]")
        private val ID = Regex("[a-z0-9-]{1,32}")
        private val CODE_KEY = Regex("(error|reason)\\.[a-z0-9-]{1,32}")
        private val ASSET = Regex("[A-Za-z0-9_-][A-Za-z0-9._-]*\\.(svg|png)")
        private val COLOUR = Regex("#[0-9A-Fa-f]{6}")
        private val PACKAGE = Regex("[a-zA-Z][a-zA-Z0-9_]*(\\.[a-zA-Z][a-zA-Z0-9_]*)+")
        private val CLASS = Regex("[a-zA-Z_][a-zA-Z0-9_]*(\\.[a-zA-Z_][a-zA-Z0-9_]*)+")
        private val FOLDER = Regex("[A-Za-z0-9_-][A-Za-z0-9._-]*")

        private fun text(v: Any?, key: String, lo: Int, hi: Int): String {
            if (v !is String) throw FlavourRefused(key, "not a string")
            if ('\n' in v || '\r' in v) throw FlavourRefused(key, "more than one line")
            val kept = DROP.replace(v.replace('\t', ' '), "")
            val n = kept.codePointCount(0, kept.length)
            if (n !in lo..hi) throw FlavourRefused(key, "$n characters, not $lo to $hi")
            return v
        }

        private fun obj(v: Any?, key: String): Map<*, *> =
            v as? Map<*, *> ?: throw FlavourRefused(key, "not an object")

        /** The values a GUI takes from the parsed flavour file @f; with
         *  @android false, the contract's rules alone (the package left "") */
        fun check(f: Any?, dir: File? = null, android: Boolean = true): Flavour {
            if (f !is Map<*, *>) throw FlavourRefused("format", "not an object")
            val format = f["format"]
            if (format !is Number || format.toDouble() != 1.0) throw FlavourRefused("format", "not 1")
            val id = f["id"]
            if (id !is String || !ID.matches(id)) throw FlavourRefused("id", "not [a-z0-9-]{1,32}")
            val product = text(f["product"], "product", 1, 32)
            val mode = f["mode"] ?: "vanilla"
            if (mode != "vanilla" && mode != "managed")
                throw FlavourRefused("mode", "not vanilla or managed")
            val managed = mode == "managed"

            val assets = obj(f["assets"] ?: emptyMap<String, Any>(), "assets")
            val got = HashMap<String, String?>()
            for (k in listOf("logo", "icon")) {
                val v = assets[k]
                if (v == null) {
                    if (managed) throw FlavourRefused("assets.$k", "required in managed mode")
                    got[k] = null
                    continue
                }
                if (v !is String || !ASSET.matches(v))
                    throw FlavourRefused("assets.$k", "not a .svg or .png file name in the flavour's folder")
                got[k] = v
            }

            val colours = obj(f["colours"] ?: emptyMap<String, Any>(), "colours")
            val cols = LinkedHashMap<String, String>()
            for (k in COLOURS) {
                if (!colours.containsKey(k)) continue
                val v = colours[k]
                if (v !is String || !COLOUR.matches(v)) throw FlavourRefused("colours.$k", "not #RRGGBB")
                cols[k] = v
            }

            val texts = obj(f["texts"] ?: emptyMap<String, Any>(), "texts")
            val flat = LinkedHashMap<String, Any?>()
            for ((k, v) in texts) {
                if (k == "error" || k == "reason") {
                    for ((c, t) in obj(v, "texts.$k")) flat["$k.$c"] = t
                } else {
                    flat[k.toString()] = v
                }
            }
            val out = LinkedHashMap(TEXTS)
            for ((k, v) in flat) {
                if (k !in TEXTS && !CODE_KEY.matches(k)) continue // a key of a later contract
                val t = text(v, "texts.$k", 1, 128)
                if ('{' in t || '}' in t) throw FlavourRefused("texts.$k", "a placeholder: texts have none")
                out[k] = t
            }

            val support = f["support"]
            if (support != null) {
                if (support !is String) throw FlavourRefused("support", "not a string")
                val host = runCatching { java.net.URI(support).host }.getOrNull()
                if (!support.lowercase().startsWith("https://") || host.isNullOrEmpty())
                    throw FlavourRefused("support", "not https:// with a host name")
            }

            if (!android)
                return Flavour(dir, id, product, managed, got["logo"], got["icon"], cols, out,
                    support as String?, "", null, null, null)

            // Android's own: the application id
            val droid = obj(f["android"] ?: emptyMap<String, Any>(), "android")
            val pkg = droid["package"]
            val packageName = when {
                pkg == null && id == "uvpn" -> UVPN_PACKAGE
                pkg == null -> throw FlavourRefused("android.package", "required for a flavour other than uvpn")
                pkg !is String || !PACKAGE.matches(pkg) || pkg.length > 128 ->
                    throw FlavourRefused("android.package", "not an Android application id")
                id != "uvpn" && (pkg == UVPN_PACKAGE || pkg.startsWith("$UVPN_PACKAGE.")) ->
                    throw FlavourRefused("android.package", "uvpn's own")
                else -> pkg
            }
            val provider = droid["provider"]
            if (managed && provider == null)
                throw FlavourRefused("android.provider", "required in managed mode")
            if (!managed && provider != null)
                throw FlavourRefused("android.provider", "only in managed mode")
            if (provider != null && (provider !is String || !CLASS.matches(provider)))
                throw FlavourRefused("android.provider", "not a class name")
            val sources = droid["sources"]
            if (sources != null && (sources !is String || !FOLDER.matches(sources)))
                throw FlavourRefused("android.sources", "not a folder in the flavour's folder")
            val native = droid["native"]
            if (native != null && (native !is String || !FOLDER.matches(native)))
                throw FlavourRefused("android.native", "not a folder in the flavour's folder")

            return Flavour(dir, id, product, managed, got["logo"], got["icon"], cols, out,
                support as String?, packageName, provider as String?, sources as String?,
                native as String?)
        }

        /** The flavour in folder @dir, its assets checked as Android takes them */
        fun load(dir: File): Flavour {
            val file = File(dir, "flavour.json")
            try {
                if (!file.isFile) throw FlavourRefused("flavour.json", "no such file")
                val f = check(JsonSlurper().parse(file, "UTF-8"), dir)
                for ((k, name) in listOf("logo" to f.logo, "icon" to f.icon)) {
                    if (name == null) continue
                    val asset = File(dir, name)
                    if (!asset.isFile) throw FlavourRefused("assets.$k", "$name: no such file")
                    if (!name.endsWith(".png"))
                        throw FlavourRefused("assets.$k", "the Android build needs a PNG")
                    val (w, h) = pngSize(asset) ?: throw FlavourRefused("assets.$k", "$name: not a PNG file")
                    if (k == "icon" && (w != h || w < 192))
                        throw FlavourRefused("assets.icon", "${w}x$h: the icon must be square, at least 192")
                }
                if (f.sources != null && !File(dir, f.sources).isDirectory)
                    throw FlavourRefused("android.sources", "${f.sources}: no such folder")
                if (f.native != null && !File(dir, "${f.native}/CMakeLists.txt").isFile)
                    throw FlavourRefused("android.native", "${f.native}: no CMakeLists.txt")
                return f
            } catch (e: FlavourRefused) {
                throw org.gradle.api.GradleException("$file: refused: ${e.message}")
            } catch (e: groovy.json.JsonException) {
                throw org.gradle.api.GradleException("$file: not JSON: ${e.message}")
            }
        }

        /** A PNG's width and height, or null if @f is not one */
        fun pngSize(f: File): Pair<Int, Int>? {
            val b = f.inputStream().use { it.readNBytes(24) }
            val sig = byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte(),
                0x0d, 0x0a, 0x1a, 0x0a)
            if (b.size < 24 || !b.copyOfRange(0, 8).contentEquals(sig)) return null
            fun be(o: Int) = (b[o].toInt() and 0xff shl 24) or (b[o + 1].toInt() and 0xff shl 16) or
                (b[o + 2].toInt() and 0xff shl 8) or (b[o + 3].toInt() and 0xff)
            return be(16) to be(20)
        }
    }
}
