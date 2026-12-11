package com.altv.tv

import android.app.Application
import com.altv.tv.data.ChannelRepository
import com.altv.tv.data.DatabaseHelper
import com.altv.tv.util.ImageLoader
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

class AltvApp : Application() {

    lateinit var database: DatabaseHelper
        private set
    lateinit var repository: ChannelRepository
        private set

    /** Escrituras cortas que no deben cancelarse al cerrar una pantalla. */
    val appScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** La comprobación previa de canales corre una vez por arranque del proceso. */
    @Volatile
    var channelPreCheckRunning: Boolean = false

    @Volatile
    var channelPreCheckDone: Boolean = false

    override fun onCreate() {
        super.onCreate()
        instance = this
        ImageLoader.init(this)
        // Una única conexión SQLite (WAL) y un único scope de sincronización EPG
        database = DatabaseHelper(this)
        repository = ChannelRepository(this, database)
    }

    companion object {
        lateinit var instance: AltvApp
            private set
    }
}
