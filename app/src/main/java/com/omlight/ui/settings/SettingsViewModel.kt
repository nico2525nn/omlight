package com.omlight.ui.settings

import android.app.Application
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.omlight.session.CameraSession
import com.omlight.transfer.Transfers
import com.omlight.ui.common.Messages
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/** Camera sheet: card status, slot, power. Loaded when the sheet opens. */
class SettingsViewModel(app: Application) : AndroidViewModel(app) {

    var freeBytes by mutableStateOf<Long?>(null)
        private set
    var slot by mutableStateOf<Int?>(null)
        private set

    fun load() {
        val cam = CameraSession.camera ?: return
        viewModelScope.launch {
            freeBytes = cam.freeBytes()
            slot = cam.playSlot()
        }
    }

    fun switchSlot() {
        val cam = CameraSession.camera ?: return
        val next = if (slot == 1) 2 else 1
        viewModelScope.launch {
            try {
                cam.setPlaySlot(next)
                slot = next
                CameraSession.notifyLibraryChanged()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                CameraSession.report(cam, e)
                Messages.show("スロットを切り替えられませんでした")
            }
        }
    }

    fun powerOff() {
        val cam = CameraSession.camera ?: return
        Transfers.parkIfPending(getApplication())
        viewModelScope.launch {
            try {
                cam.powerOff()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Refused: the camera is still on and connected.
                CameraSession.report(cam, e)
                Messages.show("カメラの電源を切れませんでした")
                return@launch
            }
            CameraSession.disconnect(graceful = false)
            Messages.show("カメラの電源を切りました")
        }
    }

    fun clearHistory() {
        Transfers.clearHistory()
        CameraSession.notifyLibraryChanged()
        Messages.show("保存履歴を消去しました")
    }
}
