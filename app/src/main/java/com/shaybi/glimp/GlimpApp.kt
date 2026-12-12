package com.shaybi.glimp

import android.app.Application
import com.google.firebase.FirebaseApp
import com.shaybi.glimp.appcheck.AppCheckSetup

class GlimpApp : Application() {
    override fun onCreate() {
        super.onCreate()
        FirebaseApp.initializeApp(this)
        AppCheckSetup.install()
        AppCheckSetup.warmToken()
    }
}
