package com.hermesagent.hermes_android.assist

import android.app.Activity
import android.app.role.RoleManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.Settings
import io.flutter.plugin.common.BinaryMessenger
import io.flutter.plugin.common.MethodChannel

/**
 * Settings → System Assistant: whether Hermes is the digital assistant, a way
 * to Android's own picker (Android doesn't let an app make itself the
 * assistant), and the overlay's switches.
 */
internal object AssistPlatform {
    const val CHANNEL = "com.hermesagent.hermes_android/assist"

    fun install(activity: Activity, messenger: BinaryMessenger) {
        MethodChannel(messenger, CHANNEL).setMethodCallHandler { call, result ->
            when (call.method) {
                "status" -> result.success(status(activity))
                "openAssistantSettings" -> result.success(openAssistantSettings(activity))
                "setPreference" -> {
                    val key = call.argument<String>("key")
                    val value = call.argument<Boolean>("value")
                    if (key !in AssistPrefs.keys || value == null) {
                        result.error("invalid_arguments", "Unknown assistant preference", null)
                    } else {
                        val prefs = AssistPrefs(activity)
                        when (key) {
                            AssistPrefs.LISTENS_AT_ONCE -> prefs.listensAtOnce = value
                            AssistPrefs.ENTER_SENDS -> prefs.enterSends = value
                        }
                        result.success(true)
                    }
                }
                else -> result.notImplemented()
            }
        }
    }

    fun status(context: Context): Map<String, Any?> {
        val prefs = AssistPrefs(context)
        return mapOf(
            "selected" to isSelected(context),
            "listensAtOnce" to prefs.listensAtOnce,
            "enterSends" to prefs.enterSends,
        )
    }

    /** True or false when Android says; null when this version won't tell. */
    fun isSelected(context: Context): Boolean? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val roles = context.getSystemService(RoleManager::class.java) ?: return null
            return runCatching {
                if (!roles.isRoleAvailable(RoleManager.ROLE_ASSISTANT)) null
                else roles.isRoleHeld(RoleManager.ROLE_ASSISTANT)
            }.getOrNull()
        }
        val current = runCatching {
            Settings.Secure.getString(context.contentResolver, "voice_interaction_service")
        }.getOrNull() ?: return null
        val component = ComponentName.unflattenFromString(current) ?: return false
        return component.packageName == context.packageName
    }

    fun openAssistantSettings(activity: Activity): Boolean {
        val candidates = buildList {
            add(Intent(Settings.ACTION_VOICE_INPUT_SETTINGS))
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                add(Intent(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS))
            }
            add(Intent(Settings.ACTION_SETTINGS))
        }
        return candidates.any { intent ->
            runCatching { activity.startActivity(intent) }.isSuccess
        }
    }
}
