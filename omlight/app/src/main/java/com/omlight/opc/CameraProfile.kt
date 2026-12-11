package com.omlight.opc

/**
 * Everything body-specific, decided ONCE at connect from the camera's own
 * answers (connect mode + command list + caminfo), following the stock
 * OI.Share v1.5 rules. Feature code asks the profile instead of probing.
 *
 * The stock app speaks one dialect (`switch_cammode`, `starttake`,
 * `ctrlzoom&move=`, `exec_shutter`) and decides support from command-list
 * presence: a body is remote-capable only when all of [REMOTE_REQUIRED]
 * are listed. Model names are not used for protocol decisions.
 */
data class CameraProfile(
    val connectMode: ConnectMode,
    val info: CameraInfo,
    val caps: Capabilities,
    /** Command-list `<version>`, e.g. "4.00"; "" when absent. */
    val version: String,
    /** Remote shooting (liveview, take, props) is available. */
    val remote: Boolean,
    val zoom: Boolean,
    val canZoomToEnd: Boolean,
    /** Body has remote release (mode=shutter + exec_shutter). */
    val shutterMode: Boolean,
    /** Shutter uses the one-shot pair `1st2ndpush` / `2nd1strelease` (stock default). */
    val oneShotShutter: Boolean,
    /** Liveview sizes advertised under mode=rec, ascending by area. */
    val liveviewSizes: List<String>,
    val canErase: Boolean,
    val canSelfTimer: Boolean,
    val canTakeReady: Boolean,
    val afLock: AfLock,
    val canProps: Boolean,
    val dualSlot: Boolean,
    val canPowerOff: Boolean,
    /** `exec_pwoff.cgi?mode=withble` (play-only private bodies that list it). */
    val powerOffWithBle: Boolean,
    val canClearReservations: Boolean,
    /** Periodic `set_timeout` (stock: play-only private bodies that list it). */
    val keepAlive: Boolean,
    /** `get_resizeimg` size for display previews. */
    val previewSize: String,
    /** RAW previews via `get_screennail`. */
    val rawPreview: Boolean,
    /** Version 2.20 bodies want DIR/utctime URL-encoded (stock quirk). */
    val encodeQuery: Boolean,
) {
    enum class AfLock { ASSIGN_AFLOCK, ASSIGN_AFFRAME, NONE }

    val model: String get() = info.model.ifEmpty { "カメラ" }
    val isOneTime: Boolean get() = connectMode == ConnectMode.ONETIME

    /** Preferred liveview size: 640x480 is the bandwidth sweet spot. */
    val liveviewSize: String
        get() = when {
            liveviewSizes.isEmpty() -> DEFAULT_LVQTY
            DEFAULT_LVQTY in liveviewSizes -> DEFAULT_LVQTY
            else -> liveviewSizes.first()
        }

    companion object {
        const val DEFAULT_LVQTY = "0640x0480"
        private const val MODE_CGI = "switch_cammode"

        /** Stock support check (all must be listed). */
        val REMOTE_REQUIRED = listOf("get_connectmode", "switch_cammode", "exec_takemotion", "exec_takemisc", "get_camprop")

        fun resolve(connectMode: ConnectMode, info: CameraInfo, caps: Capabilities): CameraProfile {
            val remote = REMOTE_REQUIRED.all(caps::has)
            val sizes = caps.nestedValues(MODE_CGI, "mode", "rec", "lvqty")
                .sortedBy { s -> s.split('x').mapNotNull { it.toIntOrNull() }.fold(1) { a, b -> a * b } }
            val afLock = when {
                caps.hasArg("exec_takemotion", "com", "assignaflock") &&
                    caps.hasArg("exec_takemotion", "com", "releaseaflock") -> AfLock.ASSIGN_AFLOCK
                caps.hasArg("exec_takemotion", "com", "assignafframe") -> AfLock.ASSIGN_AFFRAME
                else -> AfLock.NONE
            }
            val zoom = caps.hasArg("exec_takemisc", "com", "ctrlzoom")
            val version = normalizeVersion(caps.version)
            return CameraProfile(
                connectMode = connectMode,
                info = info,
                caps = caps,
                version = version,
                remote = remote,
                zoom = remote && zoom,
                canZoomToEnd = remote && zoom && caps.hasArg("exec_takemisc", "move", "teleterm"),
                shutterMode = caps.has("exec_shutter") && caps.hasArg(MODE_CGI, "mode", "shutter"),
                oneShotShutter = caps.hasArg("exec_shutter", "com", "1st2ndpush") &&
                    caps.hasArg("exec_shutter", "com", "2nd1strelease"),
                liveviewSizes = sizes,
                canErase = caps.has("exec_erase"),
                canSelfTimer = remote && caps.has("set_takemode"),
                canTakeReady = caps.hasArg("exec_takemotion", "com", "takeready"),
                afLock = if (remote) afLock else AfLock.NONE,
                canProps = remote,
                dualSlot = caps.has("set_playtargetslot") || info.dualSlot,
                canPowerOff = caps.has("exec_pwoff"),
                powerOffWithBle = connectMode == ConnectMode.PLAY_ONLY_PRIVATE &&
                    caps.hasArg("exec_pwoff", "mode", "withble"),
                canClearReservations = caps.has("clear_resvflg"),
                keepAlive = connectMode == ConnectMode.PLAY_ONLY_PRIVATE && caps.has("set_timeout"),
                previewSize = pickPreviewSize(caps),
                rawPreview = info.rawPreview ?: caps.has("get_screennail"),
                encodeQuery = version == "2.20",
            )
        }

        /** "\n  4.00 \n" -> "4.00". */
        fun normalizeVersion(v: String): String = v.trim()

        /**
         * Largest advertised resize ≤ 1920 (sharp enough for a phone, cheap
         * for the body); the stock default 1024 when nothing is listed.
         */
        private fun pickPreviewSize(caps: Capabilities): String {
            val listed = (caps.nestedValues("get_resizeimg", "DIR", "", "size") +
                caps.nestedValues("get_resizeimg_witherr", "DIR", "", "size"))
                .mapNotNull { it.toIntOrNull() }
            return listed.filter { it <= 1920 }.maxOrNull()?.toString() ?: "1024"
        }
    }
}
