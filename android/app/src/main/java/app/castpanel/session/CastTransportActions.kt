package app.castpanel.session

import android.app.Notification
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat

/**
 * WH018 A2 / WH019 T5/E03a: media-STYLE foreground notification for the
 * capture services (prev / play-pause toggle / next / stop). The actions
 * are PendingIntents to the OWNING capture service, which applies them via
 * [TransportRemote] — the source app (BitChord) stays the real media
 * session; we register NO competing MediaSession and NO media-button
 * receiver. Toggle icon/label follow the source PlaybackState.
 */
internal object CastTransportActions {

    const val ACTION_PREV = "app.castpanel.transport.PREVIOUS"
    const val ACTION_TOGGLE = "app.castpanel.transport.TOGGLE"
    const val ACTION_NEXT = "app.castpanel.transport.NEXT"

    private const val REQ_PREV = 7101
    private const val REQ_TOGGLE = 7102
    private const val REQ_NEXT = 7103
    private const val REQ_STOP = 7104

    /** Map a notification action string to a TransportRemote action word. */
    fun remoteAction(action: String?): String? = when (action) {
        ACTION_PREV -> "previous"
        ACTION_TOGGLE -> "toggle"
        ACTION_NEXT -> "next"
        else -> null
    }

    fun build(
        context: Context,
        channelId: String,
        serviceClass: Class<*>,
        stopAction: String,
        title: String,
        text: String,
        isPlaying: Boolean,
    ): Notification {
        fun actionIntent(action: String, requestCode: Int): PendingIntent {
            val intent = Intent(context, serviceClass).setAction(action)
            return PendingIntent.getService(
                context, requestCode, intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        }
        val stopIntent = PendingIntent.getService(
            context, REQ_STOP,
            Intent(context, serviceClass).setAction(stopAction),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        // MediaStyle WITHOUT a media session (ours would compete with the
        // source app's). setShowActionsInCompactView keeps prev/toggle/next
        // in the collapsed shade card; Stop remains a full-card action.
        val style = androidx.media.app.NotificationCompat.MediaStyle()
            .setShowActionsInCompactView(0, 1, 2)
        return NotificationCompat.Builder(context, channelId)
            .setSmallIcon(
                if (isPlaying) android.R.drawable.ic_media_pause
                else android.R.drawable.ic_media_play,
            )
            .setContentTitle(title)
            .setContentText(text)
            .setOngoing(true)
            .setStyle(style)
            .addAction(
                android.R.drawable.ic_media_previous, "Previous",
                actionIntent(ACTION_PREV, REQ_PREV),
            )
            .addAction(
                if (isPlaying) android.R.drawable.ic_media_pause
                else android.R.drawable.ic_media_play,
                if (isPlaying) "Pause" else "Play",
                actionIntent(ACTION_TOGGLE, REQ_TOGGLE),
            )
            .addAction(
                android.R.drawable.ic_media_next, "Next",
                actionIntent(ACTION_NEXT, REQ_NEXT),
            )
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Stop", stopIntent)
            .build()
    }
}
