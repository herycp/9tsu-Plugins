package com.example.abemavod

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class AbemaVodPlugin : Plugin() {
    override fun load(context: Context) {
        registerMainAPI(AbemaVodProvider())
    }
}