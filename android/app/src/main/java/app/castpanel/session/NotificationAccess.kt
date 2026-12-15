package app.castpanel.session

import android.content.ComponentName
import android.media.session.MediaSessionManager
import android.os.Handler
import android.os.Looper
import android.service.notification.NotificationListenerService

/**
 * Notification listener that will back MediaSessionMonitor (PLAN.md §5.2):
 * enabling it is what lets the panel call
 * `MediaSessionManager.getActiveSessions(component)`.
 *
 * M0 scope: the service is declared so the permission flow exists; session
 * monitoring itself lands in M1/M2 and nothing reads sessions yet.
 */
class NotificationAccess : NotificationListenerService() {

    /**
     * WH018 A1: the active-session set changed — rebuild the live
     * MediaController in TransportRemote now instead of waiting for the
     * next poll tick, so transport targets the right session immediately.
     * (NotificationListenerService has no onActiveSessionsChanged override;
     * the MediaSessionManager listener is the supported hook.)
     */
    private val sessionsListener = MediaSessionManager.OnActiveSessionsChangedListener {
        TransportRemote.refresh(applicationContext)
    }

    override fun onListenerConnected() {
        super.onListenerConnected()
        runCatching {
            val manager = getSystemService(MediaSessionManager::class.java)
            manager.addOnActiveSessionsChangedListener(
                sessionsListener,
                ComponentName(this, NotificationAccess::class.java),
                Handler(Looper.getMainLooper()),
            )
        }
        TransportRemote.refresh(applicationContext)
    }

    override fun onListenerDisconnected() {
        runCatching {
            val manager = getSystemService(MediaSessionManager::class.java)
            manager.removeOnActiveSessionsChangedListener(sessionsListener)
        }
        super.onListenerDisconnected()
    }
}
