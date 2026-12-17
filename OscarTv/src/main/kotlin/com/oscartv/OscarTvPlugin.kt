package com.oscartv

import android.content.Context
import androidx.fragment.app.FragmentActivity
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class OscarTvPlugin : Plugin() {
    override fun load(context: Context) {
        registerMainAPI(OscarTvProvider(context))
        openSettings = { activityContext ->
            (activityContext as? FragmentActivity)?.let { activity ->
                val settingsFragment = OscarTvSettings()
                settingsFragment.show(activity.supportFragmentManager, "OscarTvSettings")
            }
        }
    }
}
