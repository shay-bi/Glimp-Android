package com.shaybi.glimp.appcheck

import android.util.Log
import com.google.firebase.appcheck.FirebaseAppCheck
import com.google.firebase.appcheck.debug.DebugAppCheckProviderFactory
import com.google.firebase.appcheck.playintegrity.PlayIntegrityAppCheckProviderFactory
import com.shaybi.glimp.BuildConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await

object AppCheckSetup {
    private const val TAG = "AppCheck"

    fun install() {
        val factory = if (BuildConfig.DEBUG) {
            DebugAppCheckProviderFactory.getInstance()
        } else {
            PlayIntegrityAppCheckProviderFactory.getInstance()
        }
        FirebaseAppCheck.getInstance().installAppCheckProviderFactory(factory)
    }

    fun warmToken() {
        CoroutineScope(Dispatchers.IO).launch {
            try {
                FirebaseAppCheck.getInstance().getAppCheckToken(false).await()
            } catch (e: Exception) {
                Log.w(TAG, "App Check token warmup failed", e)
            }
        }
    }
}
