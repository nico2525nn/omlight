package com.omlight.ui.connect

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.omlight.opc.OpcCamera
import com.omlight.session.ApCredentials
import com.omlight.session.CameraSession
import com.omlight.session.Problem
import com.omlight.session.SessionState
import com.omlight.transfer.Transfers
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/** Connection screen + app-level session ownership. */
class ConnectionViewModel(app: Application) : AndroidViewModel(app) {

    val state: StateFlow<SessionState<OpcCamera>> = CameraSession.state

    init {
        // The UI keeps the session alive while it exists; the download
        // service holds its own claim.
        CameraSession.retain(OWNER)
    }

    fun connect() {
        viewModelScope.launch { CameraSession.connect() }
    }

    fun join(ssid: String, passphrase: String, wpa3: Boolean = false) {
        viewModelScope.launch { CameraSession.connect(ApCredentials(ssid.trim(), passphrase, wpa3)) }
    }

    fun disconnect() {
        // Park first so the transfer worker doesn't reconnect behind the user's back.
        Transfers.parkIfPending()
        viewModelScope.launch { CameraSession.disconnect() }
    }

    override fun onCleared() {
        CameraSession.release(OWNER)
    }

    companion object {
        private const val OWNER = "ui"

        fun title(p: Problem): String = when (p) {
            Problem.WIFI_OFF -> "Wi-Fiがオフです"
            Problem.LOCAL_NETWORK_DENIED -> "ローカルネットワークの許可が必要です"
            Problem.NOT_FOUND -> "カメラが見つかりません"
            Problem.NO_ANSWER -> "カメラが応答しません"
            Problem.JOIN_DECLINED -> "Wi-Fiに参加できませんでした"
            Problem.LINK_LOST -> "接続が切れました"
        }

        fun hint(p: Problem): String = when (p) {
            Problem.WIFI_OFF -> "Wi-Fiをオンにして、カメラのSSIDに接続してください"
            Problem.LOCAL_NETWORK_DENIED -> "「接続」を押して許可してください"
            Problem.NOT_FOUND -> "カメラのWi-Fiに接続しているか確認してください"
            Problem.NO_ANSWER -> "カメラのWi-Fi接続をやり直してください"
            Problem.JOIN_DECLINED -> "SSIDとパスワードを確認してください"
            Problem.LINK_LOST -> "カメラの電源とWi-Fiを確認してください"
        }
    }
}
