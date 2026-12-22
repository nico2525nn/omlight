package com.omlight.transfer

import com.omlight.formatSpeed

/** What the transfer notification says, apart from how Android shows it. */
data class TransferNotice(
    val title: String,
    val text: String,
    /** 0..1 of the current file; null while its size is unknown. */
    val progress: Float?,
    /** Offer "resume" instead of "pause". */
    val paused: Boolean,
) {
    companion object {
        fun of(s: TransferState) = TransferNotice(
            title = when (s.phase) {
                TransferPhase.PAUSED -> "一時停止中"
                TransferPhase.WAITING -> "カメラを待っています"
                // Stopped while the last file is still being written.
                TransferPhase.PARKED, TransferPhase.IDLE -> "終了しています"
                TransferPhase.RUNNING -> "保存中 ${minOf(s.done + 1, s.total)}/${s.total}"
            },
            text = listOfNotNull(
                s.active?.name,
                formatSpeed(s.speedBps).takeIf { s.speedBps > 0 && s.phase == TransferPhase.RUNNING },
            ).joinToString(" ・ "),
            progress = s.activeProgress.takeIf { s.activeTotal > 0 },
            paused = s.phase == TransferPhase.PAUSED,
        )
    }
}
