package com.kei.pulse.data

import android.content.Context
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.content.getSystemService
import com.kei.pulse.model.ThermalHeadroomSampler

/** The process-wide [ThermalHeadroomSampler]: the fan Hold, AutoTDP and the dashboard all read its one cached value. */
object ThermalHeadroomSource {
    private var sampler: ThermalHeadroomSampler? = null

    @Synchronized
    fun sample(context: Context): Float? {
        val app = context.applicationContext
        val s = sampler ?: ThermalHeadroomSampler { seconds ->
            app.getSystemService<PowerManager>()?.getThermalHeadroom(seconds) ?: Float.NaN
        }.also { sampler = it }
        return s.sample(SystemClock.elapsedRealtime())
    }
}
