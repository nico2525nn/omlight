package com.omlight

import android.app.Application
import android.util.Log
import com.omlight.opc.Diag
import com.omlight.session.CameraSession
import com.omlight.transfer.Transfers

class OMLightApp : Application() {
    override fun onCreate() {
        super.onCreate()
        // Tolerated failures (fallbacks taken) go to Logcat, never nowhere.
        Diag.sink = { tag, msg, e -> Log.w(tag, msg, e) }
        CameraSession.init(this)
        Transfers.init(this)
    }
}
