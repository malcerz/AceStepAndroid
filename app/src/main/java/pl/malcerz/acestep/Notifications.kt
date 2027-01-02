package pl.malcerz.acestep

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context

object Notifications {
    const val WORK = "work"
    const val DONE = "done"
    const val ENGINE_ID = 1
    const val DOWNLOAD_ID = 2
    const val DONE_ID = 3
    const val ASSISTANT_ID = 4

    fun createChannels(context: Context) {
        context.getSystemService(NotificationManager::class.java).createNotificationChannels(
            listOf(
                NotificationChannel(WORK, "Postęp pracy", NotificationManager.IMPORTANCE_LOW),
                NotificationChannel(DONE, "Gotowe piosenki", NotificationManager.IMPORTANCE_DEFAULT),
            ),
        )
    }
}
