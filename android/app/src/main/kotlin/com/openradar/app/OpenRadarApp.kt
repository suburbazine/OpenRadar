package com.openradar.app

import android.app.Application
import com.openradar.app.engine.RadarEngineController
import com.openradar.core.data.weather.RadarSmoothingInterceptor
import org.maplibre.android.MapLibre
import org.maplibre.android.module.http.HttpRequestUtil

class OpenRadarApp : Application() {
    lateinit var engineController: RadarEngineController
        private set

    override fun onCreate() {
        super.onCreate()
        MapLibre.getInstance(this)
        HttpRequestUtil.setOkHttpClient(RadarSmoothingInterceptor.createMapLibreClient())
        engineController = RadarEngineController(this)
    }
}
