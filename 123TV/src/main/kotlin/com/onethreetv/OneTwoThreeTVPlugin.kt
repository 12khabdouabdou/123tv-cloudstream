package com.onethreetv

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class OneTwoThreeTVPlugin : Plugin() {
    override fun load(context: Context) {
        registerMainAPI(OneTwoThreeTV())
    }
}
