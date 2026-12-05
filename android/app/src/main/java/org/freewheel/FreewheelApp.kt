package org.freewheel

import android.app.Application
import org.freewheel.sync.SyncEngine

class FreewheelApp : Application() {
    val engine: SyncEngine by lazy { SyncEngine(this) }
}
