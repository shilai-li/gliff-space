package com.gliff.space

import android.app.Application
import com.pico.spatial.ui.foundation.dsl.DefaultWindowContainer
import com.pico.spatial.ui.foundation.dsl.SpatialAppScope
import com.pico.spatial.ui.foundation.dsl.launch

fun mainApp(scope: SpatialAppScope) = with(scope) {
    // MainActivity (SpatialLaunchActivity) owns the Android View hierarchy (`activity_main.xml`).
    DefaultWindowContainer {}
}

class GliffApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        launch(::mainApp)
    }
}
