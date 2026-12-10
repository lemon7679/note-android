package com.lemon7679.note

import android.app.Application
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import com.lemon7679.note.app.AppModel
import com.lemon7679.note.app.SyncWorker

class NoteApplication : Application() {
    lateinit var model: AppModel
        private set

    override fun onCreate() {
        super.onCreate()
        model = AppModel(this)
        // Sync on launch / return to foreground and every minute while active; SyncWorker takes
        // over when the app leaves the screen.
        runCatching { SyncWorker.schedulePeriodic(this) }
        ProcessLifecycleOwner.get().lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onStart(owner: LifecycleOwner) = model.becameActive()
            override fun onStop(owner: LifecycleOwner) = model.enteredBackground()
        })
    }
}
