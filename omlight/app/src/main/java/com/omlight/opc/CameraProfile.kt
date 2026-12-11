package com.omlight.opc

/**
 * Everything body-specific, decided ONCE at connect from the camera's own
 * answers (connect mode + command list + caminfo). Feature code asks the
 * profile instead of sprinkling capability checks and probes.
 *
 * Two wire dialects exist:
 * - Shipping OM-D / PEN / OM (OI.Share "private"): `switch_cammode`,
 *   `starttake`, `ctrlzoom&move=`, optional `exec_shutter` + mode=shutter.
 * - AIR A01 era (spec 1.0a): `switch_cameramode`, `newstarttake`,
 *   `newctrlzoom`, delete/protect under mode=playmaintenance.
 *
 * Unknown bodies (no command list) get permissive defaults; the few
 * spellings that differ are probed once by [OpcCamera] and pinned.
 */
data class CameraProfile(
    val connectMode: ConnectMode,
    val info: CameraInfo,
    val caps: Capabilities,
    /** Mode switch CGI, null = unknown (probe). */
    val modeCgi: String?,
    val takeCom: String,
    val movieStartCom: String,
    val movieStopCom: String,
    val zoom: Zoom,
    /** Body has the remote-release path (mode=shutter + exec_shutter). */
    val shutterMode: Boolean,
    /** Liveview sizes advertised under mode=rec, ascending. */
    val liveviewSizes: List<String>,
    val pushEvents: Boolean,
    val canErase: Boolean,
    val canProtect: Boolean,
    /** Delete/protect need mode=playmaintenance (AIR dialect). */
    val adminInMaintenance: Boolean,
    val canSelfTimer: Boolean,
    val canTakeReady: Boolean,
    val afLock: AfLock,
    val canZoomToEnd: Boolean,
    val canProps: Boolean,
    val dualSlot: Boolean,
    val canPowerOff: Boolean,
    val canClearReservations: Boolean,
) {
    enum class Zoom { CTRLZOOM, NEWCTRLZOOM, NONE }

    enum class AfLock { ASSIGN_AFLOCK, ASSIGN_AFFRAME, NONE }

    val model: String get() = info.model.ifEmpty { "OPC camera" }
    val isOneTime: Boolean get() = connectMode == ConnectMode.ONETIME
    val isAir: Boolean get() = modeCgi == CGI_CAMERAMODE

    /** Preferred liveview size: 640x480 is the bandwidth sweet spot. */
    val liveviewSize: String
        get() = when {
            liveviewSizes.isEmpty() -> DEFAULT_LVQTY
            DEFAULT_LVQTY in liveviewSizes -> DEFAULT_LVQTY
            else -> liveviewSizes.first()
        }

    companion object {
        const val CGI_CAMMODE = "switch_cammode"
        const val CGI_CAMERAMODE = "switch_cameramode"
        const val DEFAULT_LVQTY = "0640x0480"

        fun resolve(connectMode: ConnectMode, info: CameraInfo, caps: Capabilities): CameraProfile {
            val unknown = caps.isUnknown
            val modeCgi = when {
                caps.has(CGI_CAMMODE) -> CGI_CAMMODE
                caps.has(CGI_CAMERAMODE) -> CGI_CAMERAMODE
                else -> null
            }
            // Spelling: advertised takes win; otherwise the dialect implied by
            // the mode CGI / connect mode; private bodies are the default.
            val air = when {
                caps.hasArg("exec_takemotion", "com", "starttake") -> false
                caps.hasArg("exec_takemotion", "com", "newstarttake") -> true
                modeCgi == CGI_CAMERAMODE -> true
                connectMode == ConnectMode.OPC && modeCgi == null -> true
                else -> false
            }
            val zoom = when {
                caps.hasArg("exec_takemisc", "com", "ctrlzoom") -> Zoom.CTRLZOOM
                caps.hasArg("exec_takemisc", "com", "newctrlzoom") -> Zoom.NEWCTRLZOOM
                unknown -> if (air) Zoom.NEWCTRLZOOM else Zoom.CTRLZOOM
                else -> Zoom.NONE
            }
            val sizes = (if (modeCgi != null) caps.nestedValues(modeCgi, "mode", "rec", "lvqty") else emptyList())
                .ifEmpty { caps.nestedValues("exec_takemisc", "com", "startliveview", "lvqty") }
                .sortedBy { s -> s.split('x').mapNotNull { it.toIntOrNull() }.fold(1) { a, b -> a * b } }
            val afLock = when {
                caps.hasArg("exec_takemotion", "com", "assignaflock") -> AfLock.ASSIGN_AFLOCK
                caps.hasArg("exec_takemotion", "com", "assignafframe") -> AfLock.ASSIGN_AFFRAME
                unknown -> AfLock.ASSIGN_AFFRAME
                else -> AfLock.NONE
            }
            return CameraProfile(
                connectMode = connectMode,
                info = info,
                caps = caps,
                modeCgi = modeCgi,
                takeCom = if (air) "newstarttake" else "starttake",
                movieStartCom = if (air) "newstartmovietake" else "startmovietake",
                movieStopCom = if (air) "newstopmovietake" else "stopmovietake",
                zoom = zoom,
                shutterMode = caps.has("exec_shutter") &&
                    modeCgi == CGI_CAMMODE && caps.hasArg(CGI_CAMMODE, "mode", "shutter"),
                liveviewSizes = sizes,
                pushEvents = caps.has("start_pushevent"),
                canErase = caps.has("exec_erase"),
                canProtect = caps.has("exec_protect"),
                adminInMaintenance = modeCgi == CGI_CAMERAMODE,
                canSelfTimer = caps.has("set_takemode"),
                canTakeReady = caps.allowsArg("exec_takemotion", "com", "takeready"),
                afLock = afLock,
                canZoomToEnd = zoom == Zoom.CTRLZOOM &&
                    (unknown || caps.hasArg("exec_takemisc", "move", "teleterm")),
                canProps = caps.allows("get_camprop"),
                dualSlot = caps.has("set_playtargetslot"),
                canPowerOff = caps.allows("exec_pwoff"),
                canClearReservations = caps.has("clear_resvflg"),
            )
        }
    }
}
