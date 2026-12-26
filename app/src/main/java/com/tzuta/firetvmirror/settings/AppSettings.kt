package com.tzuta.firetvmirror.settings

import android.content.Context
import android.content.SharedPreferences
import com.tzuta.firetvmirror.R

/** Persisted user settings. The receiver name is always stored and returned sanitized. */
class AppSettings(private val prefs: SharedPreferences, private val defaultName: String) {
    var startOnBoot: Boolean
        get() = prefs.getBoolean(KEY_START_ON_BOOT, true)
        set(value) = prefs.edit().putBoolean(KEY_START_ON_BOOT, value).apply()

    var receiverName: String
        get() = sanitizeName(prefs.getString(KEY_RECEIVER_NAME, null) ?: defaultName, defaultName)
        set(value) = prefs.edit().putString(KEY_RECEIVER_NAME, sanitizeName(value, defaultName)).apply()

    companion object {
        const val PREFS_NAME = "settings"
        const val KEY_START_ON_BOOT = "start_on_boot"
        const val KEY_RECEIVER_NAME = "receiver_name"

        private const val LAST_RESORT_NAME = "Fire TV"

        /** UxPlay registers the RAOP service as "<12-hex MAC>@<name>" (lib/mdnsd/dnssd_mdnsd.c): 12 + '@'. */
        const val RAOP_PREFIX_BYTES = 13

        /** A DNS label is at most 63 bytes (checked in lib/mdnsd/mdnsd.c), so the name gets what the RAOP prefix leaves. */
        const val MAX_NAME_BYTES = 63 - RAOP_PREFIX_BYTES

        private const val ZWJ = 0x200D
        private const val VS15 = 0xFE0E
        private const val VS16 = 0xFE0F
        private const val SPACE = ' '.code

        /**
         * Makes [raw] safe as an mDNS/AirPlay name: no dots; control, format (zero-width, bidi), private-use,
         * unassigned and unpaired surrogate code points dropped; every kind of whitespace collapsed to one
         * space; trimmed; at most [MAX_NAME_BYTES] UTF-8 bytes (never splitting a code point). A ZWJ or
         * variation selector survives only where it joins emoji (see [normalize]). Empty results become
         * [fallback] (sanitized the same way; never empty).
         */
        fun sanitizeName(raw: String, fallback: String): String =
            clean(raw).ifEmpty { clean(fallback) }.ifEmpty { LAST_RESORT_NAME }

        private fun clean(raw: String): String {
            val first = normalize(raw.codePoints().toArray())
            // Truncation can strand a trailing space or joiner, so normalize again.
            val cut = normalize(truncateUtf8(first, MAX_NAME_BYTES))
            return StringBuilder().also { sb -> cut.forEach { sb.appendCodePoint(it) } }.toString()
        }

        /**
         * Code-point filter. Kept: everything except dots and the categories above. Whitespace of any kind
         * (isWhitespace/isSpaceChar, which includes tab, NBSP, U+3000, U+2028/9) becomes a space; runs
         * collapse and the ends are trimmed. ZWJ needs a kept non-space code point on both sides; VS15/VS16
         * need one before them.
         */
        private fun normalize(input: IntArray): IntArray {
            val mapped = ArrayList<Int>(input.size)
            for (cp in input) {
                when {
                    cp == '.'.code -> {}
                    Character.isWhitespace(cp) || Character.isSpaceChar(cp) -> mapped.add(SPACE)
                    cp == ZWJ || cp == VS15 || cp == VS16 -> mapped.add(cp)
                    isDropped(Character.getType(cp)) -> {}
                    else -> mapped.add(cp)
                }
            }
            // Joiners are judged by their neighbours; dropping one must not leave a double space behind.
            val joined = ArrayList<Int>(mapped.size)
            for (i in mapped.indices) {
                val cp = mapped[i]
                val prev = joined.lastOrNull()
                val prevIsBase = prev != null && prev != SPACE && !isJoiner(prev)
                val keep = when (cp) {
                    ZWJ -> prevIsBase && mapped.getOrNull(i + 1)?.let { it != SPACE && !isJoiner(it) } == true
                    VS15, VS16 -> prevIsBase
                    else -> true
                }
                if (keep) joined.add(cp)
            }
            val out = ArrayList<Int>(joined.size)
            for (cp in joined) {
                if (cp == SPACE && (out.isEmpty() || out.last() == SPACE)) continue
                out.add(cp)
            }
            while (out.lastOrNull() == SPACE) out.removeAt(out.size - 1)
            return out.toIntArray()
        }

        private fun isJoiner(cp: Int) = cp == ZWJ || cp == VS15 || cp == VS16

        private fun isDropped(type: Int) = when (type.toByte()) {
            Character.CONTROL, Character.FORMAT, Character.LINE_SEPARATOR, Character.PARAGRAPH_SEPARATOR,
            Character.PRIVATE_USE, Character.UNASSIGNED, Character.SURROGATE -> true
            else -> false
        }

        private fun truncateUtf8(cps: IntArray, maxBytes: Int): IntArray {
            var bytes = 0
            var n = 0
            for (cp in cps) {
                val size = when {
                    cp < 0x80 -> 1
                    cp < 0x800 -> 2
                    cp < 0x10000 -> 3
                    else -> 4
                }
                if (bytes + size > maxBytes) break
                bytes += size
                n++
            }
            return cps.copyOf(n)
        }

        fun from(context: Context) = AppSettings(
            context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE),
            context.getString(R.string.app_name),
        )
    }
}
