package com.omlight.net

/**
 * Wi-Fi QR payloads.
 *
 * Cameras show their own format (stock OI.Share v1.5 decodes it):
 * - `OIS1,<ssid>,<pass>`
 * - `OIS2,<n>,<ssid>,<pass>[,<bleName>,<blePass>]`
 * - `OIS3,<n>,<security>,<ssid>,<pass>[,<bleName>,<blePass>]`
 *   (security 2 = WPA3-SAE capable)
 * where every field is obfuscated with a fixed self-inverse character
 * table ([decode]). Plain `WIFI:` payloads are accepted too.
 */
object WifiQr {

    data class Cred(
        val ssid: String,
        val pass: String,
        val hidden: Boolean = false,
        /** QR security type; 2 = WPA3-SAE. */
        val security: Int = 1,
        val bleName: String? = null,
        val blePass: String? = null,
    ) {
        val wpa3: Boolean get() = security == 2
    }

    /** Camera (`OIS*`) or standard (`WIFI:`) payload; null when neither. */
    fun parse(raw: String): Cred? {
        val t = raw.trim()
        if (t.startsWith("OIS")) return parseOis(t)
        return parseWifi(t)
    }

    private fun parseOis(t: String): Cred? {
        val f = t.split(',').map(::decode)
        val ble = { i: Int -> f.getOrNull(i)?.takeIf { it.isNotEmpty() } }
        val c = when (t.substringBefore(',')) {
            "OIS1" -> if (f.size >= 3) Cred(f[1], f[2]) else null
            "OIS2" -> if (f.size >= 4) Cred(f[2], f[3], bleName = ble(4), blePass = ble(5)) else null
            "OIS3" -> if (f.size >= 5) {
                Cred(f[3], f[4], security = f[2].toIntOrNull() ?: 1, bleName = ble(5), blePass = ble(6))
            } else null
            else -> null
        }
        return c?.takeIf { it.ssid.isNotEmpty() }
    }

    /**
     * The camera's character table: self-inverse, so the same map encodes
     * and decodes. Characters outside it are dropped (stock behaviour).
     */
    fun decode(s: String): String = buildString { s.forEach { c -> TABLE[c]?.let(::append) } }

    private val TABLE: Map<Char, Char> = buildMap {
        fun pair(a: Char, b: Char) {
            put(a, b)
            put(b, a)
        }
        for (c in 'A'..'K') pair(c, (151 - c.code).toChar()) // A<->V ... K<->L
        for (c in 'a'..'m') pair(c, (219 - c.code).toChar()) // a<->z ... m<->n
        pair('W', '9'); pair('X', '8'); pair('Y', '7'); pair('Z', '6')
        pair('0', '/'); pair('1', '-'); pair('2', '+'); pair('3', '*'); pair('4', '%'); pair('5', '$')
        put(',', ','); put(' ', ' ')
    }

    private fun parseWifi(t: String): Cred? {
        if (!t.startsWith("WIFI:")) return null
        // Unescape \; \" \, \: per the WIFI: scheme.
        fun unesc(s: String): String {
            val sb = StringBuilder(s.length)
            var i = 0
            while (i < s.length) {
                val c = s[i]
                if (c == '\\' && i + 1 < s.length) {
                    sb.append(s[i + 1])
                    i += 2
                } else {
                    sb.append(c)
                    i++
                }
            }
            return sb.toString()
        }
        var ssid: String? = null
        var pass = ""
        var hidden = false
        // Split on unescaped ';'.
        val parts = ArrayList<String>()
        val cur = StringBuilder()
        var i = 5
        while (i < t.length) {
            val c = t[i]
            if (c == '\\' && i + 1 < t.length) {
                cur.append(c).append(t[i + 1])
                i += 2
            } else if (c == ';') {
                parts.add(cur.toString())
                cur.clear()
                i++
            } else {
                cur.append(c)
                i++
            }
        }
        for (p in parts) {
            when {
                p.startsWith("S:") -> ssid = unesc(p.substring(2))
                p.startsWith("P:") -> pass = unesc(p.substring(2))
                p.startsWith("H:") -> hidden = p.substring(2).equals("true", true)
            }
        }
        if (ssid.isNullOrEmpty()) return null
        return Cred(ssid, pass, hidden)
    }

    /** Heuristic: does this look like a camera AP SSID? */
    fun looksLikeCamera(ssid: String): Boolean {
        val u = ssid.uppercase()
        return u.startsWith("OLYMPUS") || u.startsWith("OM-") ||
            u.startsWith("OM_") || u.startsWith("E-M") ||
            u.contains("OLYMPUS") || u.contains("OM SYSTEM")
    }
}
