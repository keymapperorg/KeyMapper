package io.github.sds100.keymapper.common.utils

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.database.ContentObserver
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import androidx.core.os.bundleOf
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import timber.log.Timber

object SettingsUtils {
    const val DEVELOPER_OPTIONS_SETTING = "development_settings_enabled"
    const val ADB_WIRELESS_SETTING = "adb_wifi_enabled"
    const val ADB_USB_SETTING = "adb_enabled"
    const val ADB_ALLOWED_CONNECTION_TIME_SETTING = "adb_allowed_connection_time"
    const val MIUI_OPTIMIZATION_SETTING = "miui_optimization"

    /**
     * This never throws so callers must handle the result.
     *
     * @return Success(null) if the setting can't be found.
     */
    inline fun <reified T> getSystemSetting(ctx: Context, name: String): KMResult<T?> {
        val contentResolver = ctx.contentResolver

        return getSetting(name) {
            when (T::class) {
                Int::class -> Settings.System.getInt(contentResolver, name) as T?
                String::class -> Settings.System.getString(contentResolver, name) as T?
                Float::class -> Settings.System.getFloat(contentResolver, name) as T?
                Long::class -> Settings.System.getLong(contentResolver, name) as T?

                else -> {
                    throw Exception("Setting type ${T::class} is not supported")
                }
            }
        }
    }

    /**
     * This never throws so callers must handle the result.
     *
     * @return Success(null) if the setting can't be found.
     */
    inline fun <reified T> getSecureSetting(ctx: Context, name: String): KMResult<T?> {
        val contentResolver = ctx.contentResolver

        return getSetting(name) {
            when (T::class) {
                Int::class -> Settings.Secure.getInt(contentResolver, name) as T?
                String::class -> Settings.Secure.getString(contentResolver, name) as T?
                Float::class -> Settings.Secure.getFloat(contentResolver, name) as T?
                Long::class -> Settings.Secure.getLong(contentResolver, name) as T?

                else -> {
                    throw Exception("Setting type ${T::class} is not supported")
                }
            }
        }
    }

    /**
     * This never throws so callers must handle the result.
     *
     * @return Success(null) if the setting can't be found.
     */
    inline fun <reified T> getGlobalSetting(ctx: Context, name: String): KMResult<T?> {
        val contentResolver = ctx.contentResolver

        return getSetting(name) {
            when (T::class) {
                Int::class -> Settings.Global.getInt(contentResolver, name) as T?
                String::class -> Settings.Global.getString(contentResolver, name) as T?
                Float::class -> Settings.Global.getFloat(contentResolver, name) as T?
                Long::class -> Settings.Global.getLong(contentResolver, name) as T?

                else -> {
                    throw Exception("Setting type ${T::class} is not supported")
                }
            }
        }
    }

    /**
     * Requires WRITE_SETTINGS. This never throws so callers must handle the result.
     */
    inline fun <reified T> putSystemSetting(ctx: Context, name: String, value: T): KMResult<Unit> {
        val contentResolver = ctx.contentResolver

        return putSetting(name) {
            when (T::class) {
                Int::class -> Settings.System.putInt(contentResolver, name, value as Int)
                String::class -> Settings.System.putString(contentResolver, name, value as String)
                Float::class -> Settings.System.putFloat(contentResolver, name, value as Float)
                Long::class -> Settings.System.putLong(contentResolver, name, value as Long)

                else -> {
                    throw Exception("Setting type ${T::class} is not supported")
                }
            }
        }
    }

    /**
     * Requires WRITE_SECURE_SETTINGS. This never throws so callers must handle the result.
     */
    inline fun <reified T> putSecureSetting(ctx: Context, name: String, value: T): KMResult<Unit> {
        val contentResolver = ctx.contentResolver

        return putSetting(name) {
            when (T::class) {
                Int::class -> Settings.Secure.putInt(contentResolver, name, value as Int)
                String::class -> Settings.Secure.putString(contentResolver, name, value as String)
                Float::class -> Settings.Secure.putFloat(contentResolver, name, value as Float)
                Long::class -> Settings.Secure.putLong(contentResolver, name, value as Long)

                else -> {
                    throw Exception("Setting type ${T::class} is not supported")
                }
            }
        }
    }

    /**
     * Requires WRITE_SECURE_SETTINGS. This never throws so callers must handle the result.
     */
    inline fun <reified T> putGlobalSetting(ctx: Context, name: String, value: T): KMResult<Unit> {
        val contentResolver = ctx.contentResolver

        return putSetting(name) {
            when (T::class) {
                Int::class -> Settings.Global.putInt(contentResolver, name, value as Int)
                String::class -> Settings.Global.putString(contentResolver, name, value as String)
                Float::class -> Settings.Global.putFloat(contentResolver, name, value as Float)
                Long::class -> Settings.Global.putLong(contentResolver, name, value as Long)

                else -> {
                    throw Exception("Setting type ${T::class} is not supported")
                }
            }
        }
    }

    /**
     * Android restricts reading some settings, so catch everything rather than crashing.
     */
    @PublishedApi
    internal inline fun <T> getSetting(name: String, get: () -> T?): KMResult<T?> {
        return try {
            Success(get())
        } catch (_: Settings.SettingNotFoundException) {
            Success(null)
        } catch (e: SecurityException) {
            // This is expected for some settings such as adb_wifi_enabled so do not spam
            // the log with error messages.
            Timber.d("Permission denied when reading setting $name: $e")
            KMError.SettingPermissionDenied(name)
        } catch (e: Exception) {
            Timber.e("Failed to read setting $name: $e")
            KMError.Exception(e)
        }
    }

    /**
     * Android regularly restricts which settings apps can write, so catch everything rather than
     * crashing.
     */
    @PublishedApi
    internal inline fun putSetting(name: String, put: () -> Boolean): KMResult<Unit> {
        return try {
            if (put()) {
                Success(Unit)
            } else {
                KMError.FailedToModifySystemSetting(name)
            }
        } catch (e: SecurityException) {
            // This is expected for some settings such as adb_wifi_enabled so do not spam
            // the log with error messages.
            Timber.d("Permission denied when writing setting $name: $e")
            KMError.SettingPermissionDenied(name)
        } catch (e: Exception) {
            Timber.e("Failed to write setting $name: $e")
            KMError.Exception(e)
        }
    }

    fun launchSettingsScreen(ctx: Context, action: String, fragmentArg: String? = null) {
        val intent = Intent(action).apply {
            if (fragmentArg != null) {
                val fragmentArgKey = ":settings:fragment_args_key"
                val showFragmentArgsKey = ":settings:show_fragment_args"

                putExtra(fragmentArgKey, fragmentArg)

                val bundle = bundleOf(fragmentArgKey to fragmentArg)
                putExtra(showFragmentArgsKey, bundle)
            }

            flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_NO_HISTORY or
                Intent.FLAG_ACTIVITY_CLEAR_TASK or
                Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS
        }

        try {
            ctx.startActivity(intent)
        } catch (e: ActivityNotFoundException) {
            Timber.e("Failed to start Settings activity: $e")
        }
    }

    fun settingsCallbackFlow(ctx: Context, uri: Uri): Flow<Unit> = callbackFlow {
        val observer =
            object : ContentObserver(Handler(Looper.getMainLooper())) {
                override fun onChange(selfChange: Boolean, uri: Uri?) {
                    super.onChange(selfChange, uri)

                    trySend(Unit)
                }
            }

        ctx.contentResolver.registerContentObserver(uri, false, observer)

        this.awaitClose { ctx.contentResolver.unregisterContentObserver(observer) }
    }
}
