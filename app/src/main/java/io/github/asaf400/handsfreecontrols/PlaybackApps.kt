package io.github.asaf400.handsfreecontrols

import android.app.BroadcastOptions
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioManager
import android.os.Build

object PlaybackApps {
    const val ACTION_START_PLAYBACK = "io.github.asaf400.handsfreecontrols.START_PLAYBACK"
    const val EXTRA_PACKAGE = "package"
    const val EXTRA_BROWSER = "browser"

    enum class Kind { BROWSER, BUTTON, SERVICE, LAUNCH }

    data class Target(
        val packageName: String,
        val className: String,
        val label: String,
        val kind: Kind,
    ) {
        val id: String = "${kind.name}|$packageName|$className"
    }

    fun targets(context: Context): List<Target> {
        val manager = context.packageManager
        val found = linkedMapOf<String, Target>()
        val browserServices = manager.queryIntentServices(Intent(MEDIA_BROWSER_SERVICE), PackageManager.MATCH_ALL)
        for (resolve in browserServices) {
            val service = resolve.serviceInfo ?: continue
            if (service.packageName in SKIPPED_PACKAGES) continue
            val label = appLabel(manager, service.packageName, resolve.loadLabel(manager).toString())
            found.putIfAbsent(
                service.packageName,
                Target(service.packageName, service.name, label, Kind.BROWSER)
            )
        }
        addComponents(
            context,
            found,
            manager.queryBroadcastReceivers(Intent(Intent.ACTION_MEDIA_BUTTON), PackageManager.MATCH_ALL),
            Kind.BUTTON
        ) { it.activityInfo }
        addComponents(
            context,
            found,
            manager.queryIntentServices(Intent(Intent.ACTION_MEDIA_BUTTON), PackageManager.MATCH_ALL),
            Kind.SERVICE
        ) { it.serviceInfo }
        addLaunchers(context, found, Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_APP_MUSIC))
        addLaunchers(context, found, Intent("android.intent.action.MUSIC_PLAYER"))
        return found.values.sortedBy { it.label.lowercase() }
    }

    fun fromId(id: String): Target? {
        val parts = id.split('|', limit = 3)
        if (parts.size != 3 || parts[1].isBlank()) return null
        val kind = runCatching { Kind.valueOf(parts[0]) }.getOrNull() ?: return null
        return Target(parts[1], parts[2], parts[1], kind)
    }

    fun isPlaybackActive(context: Context): Boolean {
        val audio = context.getSystemService(AudioManager::class.java) ?: return false
        return audio.isMusicActive
    }

    /** Asks the Bluetooth hook to start [target]. See [PlaybackStarter] for the sequence. */
    fun play(context: Context, target: Target) {
        try {
            val intent = Intent(ACTION_START_PLAYBACK)
                .setPackage(DeviceProfiles.BLUETOOTH_PACKAGE)
                .putExtra(EXTRA_PACKAGE, target.packageName)
            if (target.kind == Kind.BROWSER) intent.putExtra(EXTRA_BROWSER, target.className)
            val options = if (Build.VERSION.SDK_INT >= 34) {
                BroadcastOptions.makeBasic().setShareIdentityEnabled(true).toBundle()
            } else {
                null
            }
            context.sendBroadcast(intent, null, options)
        } catch (error: Exception) {
            EventLog.append(context, "Could not reach the Bluetooth hook: ${error.message}")
        }
    }
    private fun addComponents(
        context: Context,
        found: MutableMap<String, Target>,
        resolves: List<android.content.pm.ResolveInfo>,
        kind: Kind,
        component: (android.content.pm.ResolveInfo) -> android.content.pm.ComponentInfo?,
    ) {
        val manager = context.packageManager
        for (resolve in resolves) {
            val info = component(resolve) ?: continue
            if (info.packageName in SKIPPED_PACKAGES || found.containsKey(info.packageName)) continue
            val label = appLabel(manager, info.packageName, resolve.loadLabel(manager).toString())
            found[info.packageName] = Target(info.packageName, info.name, label, kind)
        }
    }

    private fun addLaunchers(context: Context, found: MutableMap<String, Target>, intent: Intent) {
        val manager = context.packageManager
        for (resolve in manager.queryIntentActivities(intent, PackageManager.MATCH_ALL)) {
            val activity = resolve.activityInfo ?: continue
            if (activity.packageName in SKIPPED_PACKAGES || found.containsKey(activity.packageName)) continue
            val label = appLabel(manager, activity.packageName, resolve.loadLabel(manager).toString())
            found[activity.packageName] = Target(activity.packageName, activity.name, label, Kind.LAUNCH)
        }
    }

    private fun appLabel(manager: PackageManager, packageName: String, fallback: String): String {
        val application = runCatching { manager.getApplicationLabel(manager.getApplicationInfo(packageName, 0)).toString() }.getOrNull()
        return application?.takeIf { it.isNotBlank() } ?: fallback.ifBlank { packageName }
    }

    private const val MEDIA_BROWSER_SERVICE = "android.media.browse.MediaBrowserService"
    private val SKIPPED_PACKAGES = setOf(
        "com.android.bluetooth",
        "com.google.android.googlequicksearchbox",
    )
}
