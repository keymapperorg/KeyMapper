package io.github.sds100.keymapper.base.system.accessibility

import android.accessibilityservice.AccessibilityService
import android.app.KeyguardManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import androidx.core.content.getSystemService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import timber.log.Timber

/**
 * Tracks state about the windows on screen. Querying accessibility nodes blocks until the app
 * that owns the window responds, which can take up to 5 seconds if it is busy or frozen
 * (e.g when the screen turns off). This must never happen on the main thread or the app ANRs.
 */
class AccessibilityWindowStateTracker(
    private val service: AccessibilityService,
    coroutineScope: CoroutineScope,
) {
    private val keyguardManager: KeyguardManager = service.getSystemService()!!

    /**
     * Conflated so bursts of window changes merge into one pending request. There is a
     * single consumer so only one request is in flight at a time.
     */
    private val refreshRequests = Channel<Unit>(Channel.CONFLATED)

    private val _activeWindowPackage = MutableStateFlow<String?>(null)
    val activeWindowPackage: StateFlow<String?> = _activeWindowPackage.asStateFlow()

    private val _isInputMethodVisible = MutableStateFlow(false)
    val isInputMethodVisible: StateFlow<Boolean> = _isInputMethodVisible.asStateFlow()

    private val _isNotificationShadeExpanded = MutableStateFlow(false)
    val isNotificationShadeExpanded: StateFlow<Boolean> =
        _isNotificationShadeExpanded.asStateFlow()

    init {
        coroutineScope.launch(Dispatchers.IO) {
            for (request in refreshRequests) {
                try {
                    refresh()
                } catch (e: Exception) {
                    // The accessibility service can throw internally when querying windows.
                    Timber.e(e, "Failed to refresh accessibility window state")
                }
            }
        }
    }

    fun refreshAsync() {
        refreshRequests.trySend(Unit)
    }

    fun onAccessibilityEvent(event: AccessibilityEvent) {
        when (event.eventType) {
            AccessibilityEvent.TYPE_WINDOWS_CHANGED -> refreshAsync()

            // TYPE_WINDOWS_CHANGED is not fired when dragging down the status bar on the
            // lockscreen so TYPE_WINDOW_CONTENT_CHANGED is needed.
            // These events can be fired rapidly, e.g when a media
            // notification with playing music is showing on the lockscreen, so ignore content
            // changes that can not be the notification shade.
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED -> {
                if (keyguardManager.isKeyguardLocked &&
                    event.contentChangeTypes != AccessibilityEvent.CONTENT_CHANGE_TYPE_UNDEFINED &&
                    event.contentChangeTypes !=
                    AccessibilityEvent.CONTENT_CHANGE_TYPE_STATE_DESCRIPTION
                ) {
                    refreshAsync()
                }
            }
        }
    }

    private fun refresh() {
        val root: AccessibilityNodeInfo? = service.rootInActiveWindow

        _activeWindowPackage.value = root?.packageName?.toString()
        _isInputMethodVisible.value = isImeWindowVisible()
        _isNotificationShadeExpanded.value = isNotificationShadeVisible(root)
    }

    private fun isImeWindowVisible(): Boolean {
        val imeWindow: AccessibilityWindowInfo? =
            service.windows.find { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }

        return imeWindow != null && imeWindow.root?.isVisibleToUser == true
    }

    private fun isNotificationShadeVisible(root: AccessibilityNodeInfo?): Boolean {
        if (root?.packageName != "com.android.systemui") {
            return false
        }

        // Use a simple method of determining whether the status bar is expanded. If the system
        // ui is showing and the the user is not on the lock screen the assume it is the status
        // bar. Other methods aren't reliable and are unique to every skin and version of
        // Android, which leads to false positives.
        if (keyguardManager.isKeyguardLocked) {
            // Assume the quick settings drawer is expanded if the brightness seekbar is showing.
            return root.findAccessibilityNodeInfosByViewId("com.android.systemui:id/slider")
                // isVisibleToUser is required on Samsung S5e tablet.
                .any { it.className == "android.widget.SeekBar" && it.isVisibleToUser }
        }

        return true
    }
}
