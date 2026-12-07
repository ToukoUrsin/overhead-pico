package fi.toukoursin.overhead.platform

import android.app.Application
import com.pico.spatial.ui.foundation.dsl.launch
import fi.toukoursin.overhead.mainApp

class SpatialApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        fi.toukoursin.overhead.orbit.Brightness.assets = assets
        fi.toukoursin.overhead.app.AgentClient.keepWarm()
        launch(::mainApp)
    }
}
