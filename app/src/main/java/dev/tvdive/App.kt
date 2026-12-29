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
    lateinit var reporter: Reporter
        private set
    lateinit var upkeep: Upkeep
        private set

    override fun onCreate() {
        super.onCreate()
        prefs = Prefs(this)
        reporter = Reporter(this)
        reporter.watchForCrashes()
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
        noticeNewVersion()
        agent = Agent(this)
        server = SetupServer(this, prefs, http)
        server.start()
        NavSetup.keepOn(this)
        upkeep = Upkeep(this)
        upkeep.start()
    }

    /** Remembers which version ran last, so the first start after an update is known as such. */
    private fun noticeNewVersion() {
        val was = prefs.lastVersion
        val now = BuildConfig.VERSION_NAME
        if (was == now) return
        if (was.isNotEmpty()) {
            prefs.previousVersion = was
            prefs.updatedAt = System.currentTimeMillis()
            prefs.updateNote = "Updated from version $was to $now."
            AppLog.add("update", "first start of version $now, it was $was before")
        }
        prefs.lastVersion = now
    }
}
