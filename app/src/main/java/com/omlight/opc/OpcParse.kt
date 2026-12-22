package com.omlight.opc

import android.util.Xml
import java.util.Calendar
import org.xmlpull.v1.XmlPullParser

/** Pure parsers for the OPC wire formats. */
object OpcParse {

    /**
     * Parser factory. Production uses the platform parser; JVM tests
     * inject kxml2 (android.util.Xml is a stub there).
     */
    internal var newParser: () -> XmlPullParser = { Xml.newPullParser() }

    // -- get_imglist.cgi -------------------------------------------------------
    // "VER_100\r\n" then "<dir>,<file>,<size>,<attr>,<date>,<time>" lines.

    fun imgList(body: String): List<CamEntry> {
        val lines = body.lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("VER_") }
            .toList()
        val entries = lines.mapNotNull(::entry)
        if (entries.size < lines.size) Diag.warn("imglist: skipped ${lines.size - entries.size} unreadable line(s)")
        return entries
    }

    private fun entry(line: String): CamEntry? {
        val p = line.split(',')
        if (p.size != 6) return null
        val dir = p[0].trim()
        val file = p[1].trim()
        if (dir.isEmpty() || file.isEmpty()) return null
        val attr = p[3].trim().toIntOrNull() ?: 0
        // hidden / system / volume label
        if (attr and (ATTR_HIDDEN or ATTR_SYSTEM or ATTR_VOLUME) != 0) return null
        return CamEntry(
            path = if (dir.endsWith('/')) "$dir$file" else "$dir/$file",
            sizeBytes = p[2].trim().toLongOrNull() ?: 0L,
            isDirectory = attr and ATTR_DIR != 0,
            takenAtMillis = dcfToMillis(p[4].trim().toIntOrNull() ?: 0, p[5].trim().toIntOrNull() ?: 0),
        )
    }

    /**
     * FAT date/time bit fields. Camera clock has no zone: read as local.
     * date: 15-9 year-1980, 8-5 month, 4-0 day. time: 15-11 h, 10-5 m, 4-0 s/2.
     */
    fun dcfToMillis(date: Int, time: Int): Long {
        val year = 1980 + ((date shr 9) and 0x7F)
        val month = (date shr 5) and 0x0F
        val day = date and 0x1F
        val hour = (time shr 11) and 0x1F
        val min = (time shr 5) and 0x3F
        val sec = (time and 0x1F) * 2
        if (month !in 1..12 || day !in 1..31 || hour > 23 || min > 59 || sec > 59) return 0L
        return Calendar.getInstance().run {
            clear()
            set(year, month - 1, day, hour, min, sec)
            timeInMillis
        }
    }

    // -- small XML bodies -------------------------------------------------------

    /**
     * Depth-1 and depth-2 text elements as name -> text. Shipping bodies
     * often omit the `<response>` wrapper (`<connectmode>private</connectmode>`
     * at top level), so both shapes land here. Throws
     * [MalformedReplyException] on a broken document.
     */
    fun xmlFlat(body: String): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        if (body.isBlank()) return out
        try {
            val p = newParser()
            p.setInput(body.reader())
            var depth = 0
            var key: String? = null
            var keyDepth = 0
            p.events("xml") { ev ->
                when (ev) {
                    XmlPullParser.START_TAG -> {
                        depth++
                        if (depth <= 2) {
                            key = p.name
                            keyDepth = depth
                        }
                    }
                    XmlPullParser.TEXT -> {
                        val k = key
                        if (k != null && (keyDepth == 2 || (keyDepth == 1 && depth == 1))) {
                            val t = p.text.trim()
                            if (t.isNotEmpty()) out[k] = t
                        }
                    }
                    XmlPullParser.END_TAG -> {
                        if (depth == keyDepth) key = null
                        depth--
                    }
                }
            }
        } catch (e: Exception) {
            throw MalformedReplyException("xml", e)
        }
        return out
    }

    /** `get_camprop.cgi?com=desc&propname=desclist`. */
    fun camPropList(body: String): List<CamProp> {
        val out = ArrayList<CamProp>()
        try {
            val p = newParser()
            p.setInput(body.reader())
            var name: String? = null
            var attr: String? = null
            var value: String? = null
            var enum: String? = null
            var cur: String? = null
            p.events("camprop") { ev ->
                when (ev) {
                    XmlPullParser.START_TAG -> {
                        cur = p.name
                        if (cur == "desc") {
                            name = null; attr = null; value = null; enum = null
                        }
                    }
                    XmlPullParser.TEXT -> {
                        val t = p.text.trim()
                        if (t.isNotEmpty()) when (cur) {
                            "propname" -> name = t
                            "attribute" -> attr = t
                            "value" -> value = t
                            "enum" -> enum = t
                        }
                    }
                    XmlPullParser.END_TAG -> {
                        val n = name
                        val v = value
                        if (p.name == "desc" && n != null && v != null) {
                            out += CamProp(
                                name = n,
                                value = v,
                                writable = attr == "getset",
                                values = enum?.split(' ')?.filter { it.isNotEmpty() }.orEmpty(),
                            )
                        }
                        cur = null
                    }
                }
            }
        } catch (e: Exception) {
            throw MalformedReplyException("camprop", e)
        }
        return out
    }

    /**
     * `get_caminfo.cgi`, the liveness check. Only a complete document whose
     * root is `<caminfo>` counts as a camera: anything else at the address
     * (a router page, an error body) is rejected. Its inside may be sloppy:
     * the stock app only looks for the two tags.
     */
    fun camInfo(body: String): CameraInfo {
        if (!CAMINFO.containsMatchIn(body)) throw MalformedReplyException("caminfo: ${body.take(60)}")
        val m = try {
            flatOrLoose("get_caminfo", body)
        } catch (e: MalformedReplyException) {
            Diag.warn("get_caminfo: unreadable inside", e)
            emptyMap()
        }
        return CameraInfo(model = m["model"].orEmpty(), raw = m)
    }

    /** [xmlFlat]; from a broken document, just its complete `<name>text</name>` elements (none: throws). */
    private fun flatOrLoose(cgi: String, body: String): Map<String, String> = try {
        xmlFlat(body)
    } catch (e: MalformedReplyException) {
        val whole = LEAF.findAll(body).associate { it.groupValues[1] to it.groupValues[2].trim() }
        if (whole.isEmpty()) throw e
        Diag.warn("$cgi: broken XML, reading what is complete", e)
        whole
    }

    /**
     * `get_commandlist.cgi`. Handles `<cmd1>/<param1>/…` (shipping) and
     * `<cmd>/<param>` (draft), names with or without `.cgi`.
     * A broken document fails, or with [lenient] yields what came before.
     */
    fun capabilities(body: String, lenient: Boolean = false): Capabilities {
        var version = ""
        val support = LinkedHashSet<String>()
        val commands = LinkedHashMap<String, Capabilities.Command>()
        class ArgFrame(val name: String, val values: MutableList<Capabilities.Value> = ArrayList())
        class ValueFrame(val value: String, val nested: MutableList<Capabilities.Arg> = ArrayList())
        try {
            val p = newParser()
            p.setInput(body.reader())
            var cgi: String? = null
            var method = Capabilities.Method.GET
            var inMethod = false
            var inVersion = false
            val args = ArrayDeque<ArgFrame>()
            val vals = ArrayDeque<ValueFrame>()
            val top = ArrayList<Capabilities.Arg>()

            fun closeValue() {
                val v = vals.removeLastOrNull() ?: return
                args.lastOrNull()?.values?.add(Capabilities.Value(v.value, v.nested.toList()))
            }

            fun closeArg() {
                val a = args.removeLastOrNull() ?: return
                val tree = Capabilities.Arg(a.name, a.values.toList())
                vals.lastOrNull()?.nested?.add(tree) ?: top.add(tree)
            }

            p.events("commandlist") { ev ->
                when (ev) {
                    XmlPullParser.START_TAG -> {
                        val tag = p.name
                        val nameAttr = p.getAttributeValue(null, "name")?.trim().orEmpty()
                        when {
                            tag == "cgi" -> {
                                cgi = nameAttr.removeSuffix(".cgi").ifEmpty { null }
                                method = Capabilities.Method.GET
                                inMethod = false
                                args.clear(); vals.clear(); top.clear()
                            }
                            tag == "http_method" -> {
                                inMethod = true
                                method = if (p.getAttributeValue(null, "type")?.lowercase() == "post") {
                                    Capabilities.Method.POST
                                } else {
                                    Capabilities.Method.GET
                                }
                            }
                            tag == "version" -> inVersion = true
                            tag == "support" -> p.getAttributeValue(null, "func")?.let { support += it }
                            tag.startsWith("cmd") && cgi != null && inMethod -> args.addLast(ArgFrame(nameAttr))
                            tag.startsWith("param") && cgi != null && inMethod -> vals.addLast(ValueFrame(nameAttr))
                        }
                    }
                    XmlPullParser.TEXT -> if (inVersion) {
                        p.text.trim().takeIf { it.isNotEmpty() }?.let { version = it }
                    }
                    XmlPullParser.END_TAG -> {
                        val tag = p.name
                        when {
                            tag.startsWith("param") -> closeValue()
                            tag.startsWith("cmd") -> closeArg()
                            tag == "version" -> inVersion = false
                            tag == "cgi" -> {
                                while (vals.isNotEmpty()) closeValue()
                                while (args.isNotEmpty()) closeArg()
                                cgi?.let { commands[it] = Capabilities.Command(method, top.toList()) }
                                cgi = null
                            }
                        }
                    }
                }
            }
        } catch (e: Exception) {
            // A truncated list would silently turn features off: fail instead.
            if (!lenient) throw MalformedReplyException("commandlist", e)
            Diag.warn("commandlist: broken, using the ${commands.size} commands before that", e)
        }
        return Capabilities(version, support, commands)
    }

    /**
     * Command reply check. Shipping bodies answer `<errorcode>` on refusal;
     * takes answer `<take>ok|ng</take>`; old firmware ACKs with an empty
     * body. Throws on refusal.
     */
    fun checkOk(cgi: String, body: String) {
        if (body.isBlank()) return
        if (!body.trimStart('\uFEFF', ' ', '\t', '\r', '\n').startsWith('<')) {
            // Refusals always come as XML; plain text is an (old-firmware) ACK.
            Diag.warn("$cgi: non-XML reply taken as OK: ${body.take(40)}")
            return
        }
        val m = flatOrLoose(cgi, body)
        m["errorcode"]?.let { throw CameraErrorException(cgi, it, body) }
        m["take"]?.let { take ->
            if (!take.equals("ok", ignoreCase = true)) {
                throw TakeFailedException(focusFailed = m["affocus"].equals("ng", ignoreCase = true))
            }
            return
        }
        val r = m["result"]
        if (r != null && !r.equals("ok", ignoreCase = true)) throw CameraErrorException(cgi, null, body)
    }

    /**
     * Walk the document. Android's kxml reaches END_DOCUMENT on a body cut
     * off mid-element without complaint, so open elements are counted and
     * a truncated document fails.
     */
    private inline fun XmlPullParser.events(what: String, onEvent: (Int) -> Unit) {
        var open = 0
        var ev = eventType
        while (ev != XmlPullParser.END_DOCUMENT) {
            when (ev) {
                XmlPullParser.START_TAG -> open++
                XmlPullParser.END_TAG -> open--
            }
            onEvent(ev)
            ev = next()
        }
        if (open != 0) throw MalformedReplyException("$what (truncated)")
    }

    private val CAMINFO =
        Regex("""^\uFEFF?\s*(<\?xml[^>]*>)?\s*<caminfo[\s>].*</caminfo>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
    private val LEAF = Regex("""<(\w+)>([^<>]*)</\1>""")

    private const val ATTR_HIDDEN = 0x02
    private const val ATTR_SYSTEM = 0x04
    private const val ATTR_VOLUME = 0x08
    private const val ATTR_DIR = 0x10
}
