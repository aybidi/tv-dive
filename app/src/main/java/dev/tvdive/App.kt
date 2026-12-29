package dev.tvdive

import android.app.Application
import android.os.Build
import java.util.concurrent.TimeUnit
import okhttp3.OkHttpClient

class App : Application() {
    lateinit var prefs: Prefs
        private set
    lateinit var http: OkHttpClient
        private set
    lateinit var server: SetupServer
        private set
    lateinit var agent: Agent
        private set

    override fun onCreate() {
        super.onCreate()
        prefs = Prefs(this)
        http = OkHttpClient.Builder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .build()
        AppLog.add(
            "app",
            "TV Dive " + BuildConfig.VERSION_NAME + " on " + Build.MANUFACTURER + " " + Build.MODEL +
                ", Android " + Build.VERSION.RELEASE + " (API " + Build.VERSION.SDK_INT + ")"
        )
        agent = Agent(this)
        server = SetupServer(this, prefs, http)
        server.start()
        NavSetup.keepOn(this)
    }
}
