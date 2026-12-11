package com.omlight

import android.app.Application
import com.omlight.session.CameraSession
import com.omlight.transfer.Transfers

class OMLightApp : Application() {
    override fun onCreate() {
        super.onCreate()
        CameraSession.init(this)
        Transfers.init(this)
    }
}
