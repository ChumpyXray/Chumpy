package slop.miho.chumpy.core

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import slop.miho.chumpy.sub.UpdateCheck
import slop.miho.chumpy.sub.UpdatePrefs

/**
 * The update notification's own buttons landing back in the app. The dismiss stands
 * entirely on its own — the shade line goes and the release's tag is waved away in
 * the prefs right here, so even a process with nobody listening remembers it on the
 * next cold start; cancel likewise cleans up the partial file and notification directly
 * so it still works after a UI process death.
 */
class UpdateActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (val action = intent.action) {
            UpdateIntents.DISMISS -> {
                intent.getStringExtra(UpdateIntents.EXTRA_TAG)?.let { tag ->
                    UpdatePrefs.hideTag(context, tag)
                    UpdateCheck.discardPartial(UpdatePrefs.apkFile(context, tag))
                }
                UpdateNotifier.cancel(context)
                UpdateRequests.post(action)
            }
            UpdateIntents.CANCEL -> {
                intent.getStringExtra(UpdateIntents.EXTRA_TAG)?.let { tag ->
                    UpdateCheck.discardPartial(UpdatePrefs.apkFile(context, tag))
                }
                UpdateNotifier.cancel(context)
                UpdateRequests.post(action)
            }
            UpdateIntents.PAUSE, UpdateIntents.RESUME ->
                UpdateRequests.post(action)
        }
    }
}
