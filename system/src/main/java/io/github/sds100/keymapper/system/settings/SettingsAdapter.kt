package io.github.sds100.keymapper.system.settings

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.database.Cursor
import android.provider.Settings
import androidx.core.content.ContextCompat
import dagger.hilt.android.qualifiers.ApplicationContext
import io.github.sds100.keymapper.common.utils.KMError
import io.github.sds100.keymapper.common.utils.KMResult
import io.github.sds100.keymapper.common.utils.SettingsUtils
import io.github.sds100.keymapper.common.utils.Success
import io.github.sds100.keymapper.common.utils.isSuccess
import io.github.sds100.keymapper.common.utils.valueOrNull
import io.github.sds100.keymapper.sysbridge.manager.SystemBridgeConnectionManager
import io.github.sds100.keymapper.system.SystemError
import io.github.sds100.keymapper.system.permissions.Permission
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class AndroidSettingsAdapter @Inject constructor(
    @ApplicationContext private val context: Context,
    private val systemBridgeConnectionManager: SystemBridgeConnectionManager,
) : SettingsAdapter {
    private val ctx = context.applicationContext

    override fun getAll(settingType: SettingType): Map<String, String?> {
        val uri = when (settingType) {
            SettingType.SYSTEM -> Settings.System.CONTENT_URI
            SettingType.SECURE -> Settings.Secure.CONTENT_URI
            SettingType.GLOBAL -> Settings.Global.CONTENT_URI
        }

        val settings = mutableMapOf<String, String?>()
        var cursor: Cursor?
        try {
            cursor = ctx.contentResolver.query(
                uri,
                arrayOf("name", "value"),
                null,
                null,
                null,
            )

            cursor?.use {
                val nameIndex = it.getColumnIndex("name")
                val valueIndex = it.getColumnIndex("value")
                if (nameIndex >= 0) {
                    while (it.moveToNext()) {
                        val name = it.getString(nameIndex)
                        if (!name.isNullOrBlank()) {
                            val value = if (valueIndex >= 0) {
                                it.getString(valueIndex)
                            } else {
                                null
                            }
                            settings[name] = value
                        }
                    }
                }
            }
        } catch (e: Exception) {
            // Some devices may not allow querying all settings
        }
        return settings.toSortedMap()
    }

    override fun getValue(settingType: SettingType, key: String): String? {
        return when (settingType) {
            SettingType.SYSTEM -> SettingsUtils.getSystemSetting<String>(ctx, key)
            SettingType.SECURE -> SettingsUtils.getSecureSetting<String>(ctx, key)
            SettingType.GLOBAL -> SettingsUtils.getGlobalSetting<String>(ctx, key)
        }.valueOrNull()
    }

    override fun setValue(settingType: SettingType, key: String, value: String): KMResult<Unit> {
        val result = putSetting(settingType, key, value)

        // Only ask the user to grant the permission if that is actually the problem. Android
        // can also deny writing some settings to apps that have the permission. See #2341.
        if (result is KMError.SettingPermissionDenied) {
            when (settingType) {
                SettingType.SYSTEM -> if (!Settings.System.canWrite(ctx)) {
                    return SystemError.PermissionDenied(Permission.WRITE_SETTINGS)
                }

                SettingType.SECURE, SettingType.GLOBAL -> if (!isWriteSecureSettingsGranted()) {
                    return SystemError.PermissionDenied(Permission.WRITE_SECURE_SETTINGS)
                }
            }
        }

        return result
    }

    /**
     * Write the setting with Key Mapper first and fall back to the System Bridge if it is
     * connected because it has more privileges.
     */
    private fun putSetting(settingType: SettingType, key: String, value: String): KMResult<Unit> {
        // First try writing the setting with Key Mapper's permissions.
        val result = when (settingType) {
            SettingType.SYSTEM -> SettingsUtils.putSystemSetting(ctx, key, value)
            SettingType.SECURE -> SettingsUtils.putSecureSetting(ctx, key, value)
            SettingType.GLOBAL -> SettingsUtils.putGlobalSetting(ctx, key, value)
        }

        if (result.isSuccess) {
            return result
        }

        // Then try writing the setting with the system bridge's Shell permissions.
        val namespace = when (settingType) {
            SettingType.SYSTEM -> "system"
            SettingType.SECURE -> "secure"
            SettingType.GLOBAL -> "global"
        }

        val systemBridgeResult = systemBridgeConnectionManager.run { systemBridge ->
            systemBridge.putSetting(namespace, key, value)
        }

        return if (systemBridgeResult is Success && systemBridgeResult.value) {
            Success(Unit)
        } else {
            result
        }
    }

    private fun isWriteSecureSettingsGranted(): Boolean {
        return ContextCompat.checkSelfPermission(
            ctx,
            Manifest.permission.WRITE_SECURE_SETTINGS,
        ) == PackageManager.PERMISSION_GRANTED
    }
}

interface SettingsAdapter {
    fun getAll(settingType: SettingType): Map<String, String?>
    fun getValue(settingType: SettingType, key: String): String?
    fun setValue(settingType: SettingType, key: String, value: String): KMResult<Unit>
}
