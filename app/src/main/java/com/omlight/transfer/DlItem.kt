package com.omlight.transfer

/**
 * One original-file download. Saved-ness is keyed on camera path + size
 * ([key]): [takenAt] is derived in the phone's time zone, so it changes
 * when the phone travels and can't be part of the identity.
 */
data class DlItem(val path: String, val sizeBytes: Long, val takenAt: Long = 0L) {
    val name: String get() = path.substringAfterLast('/')
    val key: String get() = "$path|$sizeBytes"
}
