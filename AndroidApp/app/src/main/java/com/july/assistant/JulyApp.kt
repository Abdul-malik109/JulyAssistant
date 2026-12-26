package com.july.assistant

import android.app.Application
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class JulyApp : Application() {
    override fun onCreate() {
        super.onCreate()
        AppSettings.init(this)
        MyPeople.init(this)
        ApiKeys.init(this)
        Profiles.init(this)
        VoiceProfileStore.init(this)
        ProtectedApps.load(this)
        // Warn (in the log and the home screen) about finance-looking apps that
        // are not covered yet. This only lists local packages; nothing leaves
        // the phone.
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            runCatching {
                val unknown = ProtectedApps.scanUnknownFinance(this@JulyApp)
                FinanceWatch.update(unknown)
                if (unknown.isNotEmpty()) {
                    Log.w(
                        "JulyFinanceWatch",
                        "Not protected yet: " + unknown.joinToString { "${it.label} (${it.packageName})" }
                    )
                }
            }
        }
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= TRIM_MEMORY_BACKGROUND) {
            VoiceOutput.onTrimMemory()
        }
    }
}

/** Home-screen state for the finance-app drift check. */
object FinanceWatch {
    private val _apps = kotlinx.coroutines.flow.MutableStateFlow<List<ProtectedApps.FinanceApp>>(emptyList())
    val apps: kotlinx.coroutines.flow.StateFlow<List<ProtectedApps.FinanceApp>> = _apps

    fun update(list: List<ProtectedApps.FinanceApp>) {
        _apps.value = list
    }
}
