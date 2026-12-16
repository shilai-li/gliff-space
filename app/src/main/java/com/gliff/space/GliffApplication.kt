package com.gliff.space

import android.app.Application
import android.util.Log
import androidx.compose.ui.unit.dp
import com.gliff.space.core.SpatialWindowSlotPlanner
import com.gliff.space.core.WindowSide
import com.pico.spatial.ui.foundation.dsl.DefaultWindowContainer
import com.pico.spatial.ui.foundation.dsl.Form
import com.pico.spatial.ui.foundation.dsl.Placement
import com.pico.spatial.ui.foundation.dsl.SpatialAppScope
import com.pico.spatial.ui.foundation.dsl.WindowContainer
import com.pico.spatial.ui.foundation.dsl.WindowContainerSize
import com.pico.spatial.ui.foundation.dsl.launch
import com.pico.spatial.ui.platform.resize.CaptionBarType
import com.pico.spatial.ui.platform.resize.ContainerResizeRestriction

private fun SpatialAppScope.registerWingContainer(side: WindowSide) {
    WindowContainer(
        id = side.containerId,
        form = Form.Planar,
        properties = {
            targetActivity = MainActivity::class.java
            enableMaterialBackground = false
            defaultResizeRestriction = ContainerResizeRestriction.UniformResizable
            defaultCaptionBarType = CaptionBarType.AutomaticHide
            SpatialWindowSlotPlanner.peekRequestedSize(side)?.let { size ->
                defaultSize = WindowContainerSize(
                    width = size.widthDp.dp,
                    height = size.heightDp.dp
                )
            }
            placement = {
                val anchor = containers.firstOrNull { !SpatialWindowSlotPlanner.isWingContainerId(it.id) }
                    ?: containers.firstOrNull { it.state.isFocused }
                    ?: containers.firstOrNull()
                Log.i(
                    "GliffWindow",
                    "Wing placement side=$side anchor=${anchor?.id}:${anchor?.tag} containers=${
                        containers.joinToString { "${it.id}:${it.tag}:focus=${it.state.isFocused}" }
                    }"
                )
                when {
                    anchor == null -> Placement.none()
                    side == WindowSide.LEFT -> Placement.left(anchor, SpatialWindowSlotPlanner.GAP_DP.dp)
                    else -> Placement.right(anchor, SpatialWindowSlotPlanner.GAP_DP.dp)
                }
            }
        }
    ) {}
}

fun mainApp(scope: SpatialAppScope) = with(scope) {
    // Primary Center window: MainActivity (SpatialLaunchActivity) owns activity_main.xml.
    DefaultWindowContainer {}

    // Dedicated Left and Right wing containers so placement is deterministic even when PICO OS
    // evaluates properties multiple times during openWindowContainer().
    registerWingContainer(WindowSide.LEFT)
    registerWingContainer(WindowSide.RIGHT)
}

class GliffApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        launch(::mainApp)
    }
}
