package com.july.assistant

import android.app.Application

class JulyApp : Application() {
    override fun onCreate() {
        super.onCreate()
        AppSettings.init(this)
        AuditLog.init(this)
        MyPeople.init(this)
        ProtectedApps.load(this)
    }
}
