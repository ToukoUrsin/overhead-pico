package fi.toukoursin.overhead

import com.pico.spatial.ui.foundation.dsl.DefaultStage
import com.pico.spatial.ui.foundation.dsl.SpatialAppScope
import fi.toukoursin.overhead.content.OverheadStage

fun mainApp(scope: SpatialAppScope) =
    with(scope) {
        DefaultStage {
            OverheadStage()
        }
    }
