package io.github.asaf400.handsfreecontrols

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioManager
import android.media.browse.MediaBrowser
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.KeyEvent
import de.robv.android.xposed.XposedBridge

/**
 * Starts playback in one chosen app. Runs inside the Bluetooth process, which Android keeps running
 * while Bespoke itself can be frozen seconds after a button press, and which may control the media
 * sessions of other apps. Everything here runs on the main thread.
 */
class PlaybackStarter(private val context: Context, private val classLoader: ClassLoader?) {
    private val handler = Handler(Looper.getMainLooper())
    private var activePackage: String? = null
    private var browser: MediaBrowser? = null
    private var browserController: MediaController? = null
    private var startedAt = 0L
    private var lastPlayAt = 0L
    private var opened = false

    fun start(packageName: String, browserClass: String?) {
        if (activePackage == packageName) {
            report("Still starting $packageName, ignored the extra press")
            return
        }
        finish()
        activePackage = packageName
        startedAt = SystemClock.elapsedRealtime()
        lastPlayAt = 0L
        opened = false
        if (session(packageName) == null && !browserClass.isNullOrBlank()) {
            connect(packageName, browserClass)
        }
        step(packageName)
    }

    private fun step(packageName: String) {
        if (activePackage != packageName) return
        try {
            val now = SystemClock.elapsedRealtime()
            val elapsed = now - startedAt
            val controller = session(packageName)
            if (isPlaying(controller)) {
                report("Playback started in $packageName after $elapsed ms")
                finish()
                return
            }
            if (elapsed > GIVE_UP_MS) {
                report("Gave up starting $packageName, session state ${controller?.playbackState?.state}")
                finish()
                return
            }
            if (!opened && elapsed >= OPEN_AFTER_MS) {
                opened = true
                openApp(packageName)
            }
            // A buffering app has already accepted play; another command could restart it.
            if (!isLoading(controller) && (lastPlayAt == 0L || now - lastPlayAt >= PLAY_INTERVAL_MS)) {
                lastPlayAt = now
                if (controller != null) {
                    controller.transportControls.play()
                    report("Sent play to the $packageName session, state ${controller.playbackState?.state}")
                } else {
                    sendPlayKey(packageName)
                }
            }
        } catch (t: Throwable) {
            report("Playback step for $packageName failed: $t")
        }
        handler.postDelayed({ step(packageName) }, STEP_MS)
    }

    private fun session(packageName: String): MediaController? {
        val active = try {
            context.getSystemService(MediaSessionManager::class.java)
                ?.getActiveSessions(null)
                ?.firstOrNull { it.packageName == packageName }
        } catch (t: Throwable) {
            XposedBridge.log("$TAG could not list media sessions: $t")
            null
        }
        return active ?: browserController
    }

    private fun isPlaying(controller: MediaController?): Boolean {
        if (controller != null) return controller.playbackState?.state == PlaybackState.STATE_PLAYING
        return context.getSystemService(AudioManager::class.java)?.isMusicActive == true
    }

    private fun isLoading(controller: MediaController?): Boolean {
        val state = controller?.playbackState?.state
        return state == PlaybackState.STATE_BUFFERING || state == PlaybackState.STATE_CONNECTING
    }

    private fun connect(packageName: String, browserClass: String) {
        try {
            val callback = object : MediaBrowser.ConnectionCallback() {
                override fun onConnected() {
                    if (activePackage != packageName) return
                    try {
                        val token = browser?.sessionToken ?: return
                        val controller = MediaController(context, token)
                        browserController = controller
                        report("Connected to $packageName")
                        if (!isPlaying(controller)) {
                            lastPlayAt = SystemClock.elapsedRealtime()
                            controller.transportControls.play()
                        }
                    } catch (t: Throwable) {
                        report("Could not use the $packageName session: $t")
                    }
                }

                override fun onConnectionFailed() {
                    report("$packageName refused the Bluetooth connection")
                }

                override fun onConnectionSuspended() {
                    browserController = null
                }
            }
            browser = MediaBrowser(context, ComponentName(packageName, browserClass), callback, null)
                .also { it.connect() }
        } catch (t: Throwable) {
            report("Could not connect to $packageName: $t")
        }
    }

    private fun finish() {
        handler.removeCallbacksAndMessages(null)
        activePackage = null
        browserController = null
        val finished = browser ?: return
        browser = null
        // Leave the app bound briefly so its playback service can move to the foreground.
        Handler(Looper.getMainLooper()).postDelayed({
            try {
                finished.disconnect()
            } catch (t: Throwable) {
                XposedBridge.log("$TAG media disconnect failed: $t")
            }
        }, DISCONNECT_MS)
    }

    private fun openApp(packageName: String) {
        try {
            val launch = context.packageManager.getLaunchIntentForPackage(packageName)
            if (launch == null) {
                report("$packageName has no launcher screen")
                return
            }
            context.startActivity(launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            report("Opened $packageName")
        } catch (t: Throwable) {
            report("Could not open $packageName: $t")
        }
    }

    private fun sendPlayKey(packageName: String) {
        val manager = context.packageManager
        val query = Intent(Intent.ACTION_MEDIA_BUTTON).setPackage(packageName)
        val receivers = manager.queryBroadcastReceivers(query, PackageManager.MATCH_ALL)
            .mapNotNull { it.activityInfo }
        val services = if (receivers.isNotEmpty()) emptyList() else {
            manager.queryIntentServices(query, PackageManager.MATCH_ALL).mapNotNull { it.serviceInfo }
        }
        val options = temporaryBroadcastOptions()
        val now = SystemClock.uptimeMillis()
        for (action in intArrayOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP)) {
            val key = KeyEvent(now, now, action, KeyEvent.KEYCODE_MEDIA_PLAY, 0)
            for (receiver in receivers) {
                context.sendBroadcast(
                    mediaButton(ComponentName(receiver.packageName, receiver.name), key),
                    null,
                    options
                )
            }
            for (service in services) {
                context.startService(mediaButton(ComponentName(service.packageName, service.name), key))
            }
        }
        report("Sent play key to $packageName, ${receivers.size + services.size} target(s)")
    }

    private fun mediaButton(component: ComponentName, key: KeyEvent) =
        Intent(Intent.ACTION_MEDIA_BUTTON)
            .setComponent(component)
            .putExtra(Intent.EXTRA_KEY_EVENT, key)

    /** Bluetooth's own options, which let the receiving app start a foreground service. */
    private fun temporaryBroadcastOptions(): Bundle? {
        return try {
            val utils = Class.forName("com.android.bluetooth.Utils", false, classLoader)
            val options = utils.getMethod("getTempBroadcastOptions").invoke(null)
            options?.javaClass?.getMethod("toBundle")?.invoke(options) as? Bundle
        } catch (t: Throwable) {
            XposedBridge.log("$TAG no temporary broadcast options: $t")
            null
        }
    }

    private fun report(message: String) {
        XposedBridge.log("$TAG $message")
        try {
            context.sendBroadcast(
                Intent()
                    .setComponent(ComponentName(APP_PACKAGE, "$APP_PACKAGE.PlaybackLogReceiver"))
                    .putExtra(PlaybackLogReceiver.EXTRA_MESSAGE, message)
            )
        } catch (t: Throwable) {
            XposedBridge.log("$TAG playback report failed: $t")
        }
    }

    private companion object {
        const val TAG = "Bespoke"
        const val APP_PACKAGE = "io.github.asaf400.handsfreecontrols"
        const val STEP_MS = 500L
        const val PLAY_INTERVAL_MS = 2_500L
        const val OPEN_AFTER_MS = 3_000L
        const val GIVE_UP_MS = 20_000L
        const val DISCONNECT_MS = 5_000L
    }
}
