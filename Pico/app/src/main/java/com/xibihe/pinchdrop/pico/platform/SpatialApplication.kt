package com.xibihe.pinchdrop.pico.platform

import android.app.Application
import com.pico.spatial.ui.foundation.dsl.launch
import com.xibihe.pinchdrop.pico.mainApp

class SpatialApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        launch(::mainApp)
    }
}
