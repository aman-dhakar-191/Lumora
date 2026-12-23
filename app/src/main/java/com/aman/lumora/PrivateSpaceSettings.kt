package com.aman.lumora

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager

/**
 * Settings that live only in Private Space, reachable while it is unlocked. The switches are off
 * until the owner turns them on, so nothing outside Private Space hints at it.
 */
object PrivateSpaceSettings {
    private const val PREFS = "private_space_settings"
    private const val ADD_PHOTOS = "add_photos_to_albums"
    private const val PULL_STYLE = "pull_style"

    /** Which animation the hidden pull-down on the Albums tab plays. */
    fun pullStyle(context: Context): PrivatePullStyle = PrivatePullStyle.of(
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(PULL_STYLE, null))

    fun setPullStyle(context: Context, style: PrivatePullStyle) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(PULL_STYLE, style.key).apply()
    }

    /** Lets photos be added straight into an existing private album (in Private Space and from the gallery). */
    fun addPhotosEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(ADD_PHOTOS, false)

    fun setAddPhotosEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(ADD_PHOTOS, enabled).apply()
        if (!enabled) setShareTargetEnabled(context, false)
    }

    private fun shareComponent(context: Context) =
        ComponentName(context, MainActivity::class.java.name.substringBeforeLast('.') + ".PrivateShareTarget")

    /** The "Save to Private Space" share-menu entry. While off, the component is disabled and no app can list it. */
    fun shareTargetEnabled(context: Context): Boolean =
        context.packageManager.getComponentEnabledSetting(shareComponent(context)) == PackageManager.COMPONENT_ENABLED_STATE_ENABLED

    fun setShareTargetEnabled(context: Context, enabled: Boolean) {
        context.packageManager.setComponentEnabledSetting(shareComponent(context),
            if (enabled) PackageManager.COMPONENT_ENABLED_STATE_ENABLED else PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
            PackageManager.DONT_KILL_APP)
    }

    /** True when [componentClassName] is the share entry and it is switched on. */
    fun isShareLaunch(context: Context, componentClassName: String?): Boolean =
        componentClassName == shareComponent(context).className && addPhotosEnabled(context) && shareTargetEnabled(context)
}
