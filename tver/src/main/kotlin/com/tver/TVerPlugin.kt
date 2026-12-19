package com.tver

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class TVerPlugin : Plugin() {
    override fun load(context: Context) {
        registerMainAPI(TVerProvider())
    }
}