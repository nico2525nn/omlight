package com.omlight.opc

/**
 * `get_commandlist.cgi` as a tree.
 *
 * Real bodies nest `cmd1/param1/cmd2/param2/...`: flattening to
 * `arg=value` strings loses WHICH value enables a nested argument (lvqty
 * exists only under mode=rec). The tree keeps that.
 *
 * An empty document means "unknown" (old firmware without the CGI), and
 * [allows] is then permissive so the caller may try the command.
 */
data class Capabilities(
    val version: String = "",
    /** `<support func="…">` flags. */
    val support: Set<String> = emptySet(),
    /** cgi name (no `.cgi`) -> tree. */
    val commands: Map<String, Command> = emptyMap(),
) {
    val isUnknown: Boolean get() = commands.isEmpty()

    fun has(cgi: String): Boolean = commands.containsKey(cgi)

    /** True when advertised, or when the list is unknown. */
    fun allows(cgi: String): Boolean = isUnknown || has(cgi)

    /** True when `arg=value` appears anywhere under [cgi]. */
    fun hasArg(cgi: String, arg: String, value: String): Boolean =
        commands[cgi]?.args?.any { it.contains(arg, value) } == true

    /** Advertised, or unknown list. */
    fun allowsArg(cgi: String, arg: String, value: String): Boolean =
        isUnknown || hasArg(cgi, arg, value)

    /** Values of [nested] valid under [arg]=[value] in [cgi]. */
    fun nestedValues(cgi: String, arg: String, value: String, nested: String): List<String> {
        val out = ArrayList<String>()
        commands[cgi]?.args?.forEach { it.collectNested(arg, value, nested, out) }
        return out.distinct()
    }

    /** Top-level values of [arg] in [cgi]. */
    fun values(cgi: String, arg: String): List<String> =
        commands[cgi]?.args.orEmpty()
            .filter { it.name == arg }
            .flatMap { a -> a.values.map { it.value } }
            .distinct()

    data class Command(
        val method: Method = Method.GET,
        val args: List<Arg> = emptyList(),
    )

    enum class Method { GET, POST }

    data class Arg(val name: String, val values: List<Value> = emptyList()) {
        fun contains(arg: String, value: String): Boolean =
            values.any { v ->
                (name == arg && v.value == value) || v.nested.any { it.contains(arg, value) }
            }

        internal fun collectNested(arg: String, value: String, nested: String, out: MutableList<String>) {
            for (v in values) {
                if (name == arg && v.value == value) {
                    v.nested.filter { it.name == nested }.forEach { n -> out += n.values.map { it.value } }
                }
                v.nested.forEach { it.collectNested(arg, value, nested, out) }
            }
        }
    }

    data class Value(val value: String, val nested: List<Arg> = emptyList())
}
