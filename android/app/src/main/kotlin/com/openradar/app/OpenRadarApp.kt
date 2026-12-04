package com.openradar.app

import android.app.Application
import com.openradar.app.engine.RadarEngineController
import org.maplibre.android.MapLibre

class OpenRadarApp : Application() {
    lateinit var engineController: RadarEngineController
        private set

    override fun onCreate() {
        super.onCreate()
        MapLibre.getInstance(this)
        engineController = RadarEngineController(this)
    }
}
