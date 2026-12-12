package io.github.sds100.keymapper.base.system.accessibility

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.FingerprintGestureController
import android.accessibilityservice.GestureDescription
import android.accessibilityservice.GestureDescription.StrokeDescription
import android.accessibilityservice.InputMethod
import android.app.ActivityManager
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Path
import android.graphics.Point
import android.os.Build
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.inputmethod.EditorInfo
import androidx.annotation.RequiresApi
import androidx.core.content.getSystemService
import androidx.core.os.bundleOf
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.lifecycleScope
import androidx.savedstate.SavedStateRegistry
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import dagger.Lazy
import dagger.hilt.android.AndroidEntryPoint
import io.github.sds100.keymapper.base.R
import io.github.sds100.keymapper.base.actions.talkback.TalkBackGestureType
import io.github.sds100.keymapper.base.actions.talkback.TalkbackGesturePerformer
import io.github.sds100.keymapper.base.input.InputEventDetectionSource
import io.github.sds100.keymapper.common.utils.InputEventAction
import io.github.sds100.keymapper.common.utils.KMError
import io.github.sds100.keymapper.common.utils.KMResult
import io.github.sds100.keymapper.common.utils.MathUtils
import io.github.sds100.keymapper.common.utils.PinchScreenType
import io.github.sds100.keymapper.common.utils.Success
import io.github.sds100.keymapper.system.inputevents.KMKeyEvent
import io.github.sds100.keymapper.system.inputmethod.InputMethodAdapter
import javax.inject.Inject
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import timber.log.Timber

@AndroidEntryPoint
abstract class BaseAccessibilityService :
    AccessibilityService(),
    LifecycleOwner,
    IAccessibilityService,
    SavedStateRegistryOwner {

    @Inject
    lateinit var accessibilityServiceAdapterLazy: Lazy<AccessibilityServiceAdapterImpl>

    val accessibilityServiceAdapter: AccessibilityServiceAdapterImpl
        get() = accessibilityServiceAdapterLazy.get()

    @Inject
    lateinit var inputMethodAdapterLazy: Lazy<InputMethodAdapter>

    val inputMethodAdapter: InputMethodAdapter
        get() = inputMethodAdapterLazy.get()

    private var lifecycleRegistry: LifecycleRegistry = LifecycleRegistry(this)
    private var savedStateRegistryController: SavedStateRegistryController? =
        SavedStateRegistryController.create(this)
    override val savedStateRegistry: SavedStateRegistry
        get() = savedStateRegistryController!!.savedStateRegistry

    private var fingerprintGestureCallback:
        FingerprintGestureController.FingerprintGestureCallback? = null

    override val rootNode: AccessibilityNodeModel?
        get() {
            return try {
                rootInActiveWindow?.toModel()
            } catch (e: Exception) {
                null
            }
        }

    override val activeWindowPackageNames: List<String>
        get() = windows
            ?.filter { it.isActive }
            ?.mapNotNull { it.root?.packageName?.toString() }
            ?.toList() ?: emptyList()

    private val windowStateTracker: AccessibilityWindowStateTracker by lazy {
        AccessibilityWindowStateTracker(this, lifecycleScope)
    }

    override val activeWindowPackage: Flow<String?>
        get() = windowStateTracker.activeWindowPackage

    override val isFingerprintGestureDetectionAvailable: Boolean
        get() =
            fingerprintGestureController.isGestureDetectionAvailable

    private val accessibilityInputMethod: InputMethod? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            object : InputMethod(this) {
                override fun onStartInput(attribute: EditorInfo, restarting: Boolean) {
                    super.onStartInput(attribute, restarting)

                    getController()?.onStartInput(attribute, restarting = restarting)
                }

                override fun onFinishInput() {
                    super.onFinishInput()

                    getController()?.onFinishInput()
                }
            }
        } else {
            null
        }

    private val _isKeyboardHidden by lazy {
        MutableStateFlow(softKeyboardController.showMode == SHOW_MODE_HIDDEN)
    }

    override val isKeyboardHidden: Flow<Boolean>
        get() = _isKeyboardHidden

    override val isInputMethodVisible: Flow<Boolean>
        get() = windowStateTracker.isInputMethodVisible

    override val isNotificationShadeExpanded: Flow<Boolean>
        get() = windowStateTracker.isNotificationShadeExpanded

    override var serviceFlags: Int?
        get() = serviceInfo?.flags
        set(value) {
            if (serviceInfo != null && value != null) {
                serviceInfo = serviceInfo.apply {
                    flags = value
                }
            }
        }

    override var serviceFeedbackType: Int?
        get() = serviceInfo?.feedbackType
        set(value) {
            if (serviceInfo != null && value != null) {
                serviceInfo = serviceInfo.apply {
                    feedbackType = value
                }
            }
        }

    override var serviceEventTypes: Int?
        get() = serviceInfo?.eventTypes
        set(value) {
            if (serviceInfo != null && value != null) {
                serviceInfo = serviceInfo.apply {
                    eventTypes = value
                }
            }
        }

    override var notificationTimeout: Long?
        get() = serviceInfo?.notificationTimeout
        set(value) {
            if (serviceInfo != null && value != null) {
                serviceInfo = serviceInfo.apply {
                    notificationTimeout = value
                }
            }
        }

    override val lifecycle: Lifecycle
        get() = lifecycleRegistry

    abstract fun getController(): BaseAccessibilityServiceController?

    override fun onCreate() {
        super.onCreate()
        Timber.i("Accessibility service: onCreate")

        savedStateRegistryController?.performAttach()
        savedStateRegistryController?.performRestore(null)

        lifecycleRegistry.currentState = Lifecycle.State.CREATED

        softKeyboardController.addOnShowModeChangedListener { _, showMode ->
            when (showMode) {
                SHOW_MODE_AUTO -> _isKeyboardHidden.value = false
                SHOW_MODE_HIDDEN -> _isKeyboardHidden.value = true
            }
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()

        Timber.i("Accessibility service: onServiceConnected")
        lifecycleRegistry.currentState = Lifecycle.State.STARTED

        setTheme(R.style.AppTheme)

        windowStateTracker.refreshAsync()

        fingerprintGestureCallback =
            object : FingerprintGestureController.FingerprintGestureCallback() {
                override fun onGestureDetected(gesture: Int) {
                    super.onGestureDetected(gesture)

                    val id: FingerprintGestureType = when (gesture) {
                        FingerprintGestureController.FINGERPRINT_GESTURE_SWIPE_DOWN ->
                            FingerprintGestureType.SWIPE_DOWN

                        FingerprintGestureController.FINGERPRINT_GESTURE_SWIPE_UP ->
                            FingerprintGestureType.SWIPE_UP

                        FingerprintGestureController.FINGERPRINT_GESTURE_SWIPE_LEFT ->
                            FingerprintGestureType.SWIPE_LEFT

                        FingerprintGestureController.FINGERPRINT_GESTURE_SWIPE_RIGHT ->
                            FingerprintGestureType.SWIPE_RIGHT

                        else -> return
                    }
                    getController()?.onFingerprintGesture(id)
                }
            }

        fingerprintGestureCallback?.let {
            fingerprintGestureController.registerFingerprintGestureCallback(it, null)
        }
    }

    override fun onUnbind(intent: Intent?): Boolean {
        Timber.i("Accessibility service: onUnbind")
        return super.onUnbind(intent)
    }

    override fun onInterrupt() {}

    override fun onDestroy() {
        lifecycleRegistry.currentState = Lifecycle.State.DESTROYED

        fingerprintGestureController
            .unregisterFingerprintGestureCallback(fingerprintGestureCallback)

        Timber.i("Accessibility service: onDestroy")

        super.onDestroy()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)

        getController()?.onConfigurationChanged(newConfig)
    }

    override fun onTrimMemory(level: Int) {
        val memoryInfo = ActivityManager.MemoryInfo()
        getSystemService<ActivityManager>()?.getMemoryInfo(memoryInfo)

        Timber.i(
            "Accessibility service: onLowMemory, total: ${memoryInfo.totalMem}, available: ${memoryInfo.availMem}, is low memory: ${memoryInfo.lowMemory}, threshold: ${memoryInfo.threshold}",
        )

        super.onTrimMemory(level)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        event ?: return

        windowStateTracker.onAccessibilityEvent(event)

        getController()?.onAccessibilityEvent(event)
    }

    override fun onKeyEvent(event: KeyEvent?): Boolean {
        event ?: return super.onKeyEvent(event)

        val kmKeyEvent = KMKeyEvent.fromAndroidKeyEvent(event) ?: return false

        return getController()?.onKeyEvent(
            kmKeyEvent,
            InputEventDetectionSource.ACCESSIBILITY_SERVICE,
        ) ?: false
    }

    override fun findFocussedNode(focus: Int): AccessibilityNodeModel? {
        return findFocus(focus)?.toModel()
    }

    override fun onCreateInputMethod(): InputMethod {
        return accessibilityInputMethod ?: super.onCreateInputMethod()
    }

    override fun hideKeyboard() {
        softKeyboardController.showMode = SHOW_MODE_HIDDEN
    }

    override fun showKeyboard() {
        softKeyboardController.showMode = SHOW_MODE_AUTO
    }

    @RequiresApi(Build.VERSION_CODES.R)
    override fun switchIme(imeId: String): KMResult<Unit> {
        if (softKeyboardController.switchToInputMethod(imeId)) {
            return Success(Unit)
        } else {
            return KMError.SwitchImeFailed
        }
    }

    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    override fun enableIme(imeId: String): KMResult<Unit> {
        val statusCode = softKeyboardController.setInputMethodEnabled(imeId, true)

        if (statusCode == SoftKeyboardController.ENABLE_IME_SUCCESS) {
            return Success(Unit)
        } else {
            return KMError.EnableImeFailed
        }
    }

    override fun doGlobalAction(action: Int): KMResult<Unit> {
        val success = performGlobalAction(action)

        if (success) {
            return Success(Unit)
        } else {
            return KMError.FailedToPerformAccessibilityGlobalAction(action)
        }
    }

    override fun tapScreen(x: Int, y: Int, inputEventAction: InputEventAction): KMResult<*> {
        val duration = 1L // ms

        val path = Path().apply {
            moveTo(x.toFloat(), y.toFloat())
        }

        val strokeDescription = when (inputEventAction) {
            InputEventAction.DOWN -> StrokeDescription(
                path,
                0,
                duration,
                true,
            )

            InputEventAction.UP -> StrokeDescription(
                path,
                59999,
                duration,
                false,
            )

            else -> StrokeDescription(path, 0, duration)
        }

        strokeDescription.let {
            val gestureDescription = GestureDescription.Builder().apply {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    setDisplayId(getActiveDisplayId())
                }
                addStroke(it)
            }.build()

            val success = dispatchGesture(gestureDescription, null, null)

            return if (success) {
                Success(Unit)
            } else {
                KMError.FailedToDispatchGesture
            }
        }
    }

    override fun swipeScreen(
        xStart: Int,
        yStart: Int,
        xEnd: Int,
        yEnd: Int,
        fingerCount: Int,
        duration: Int,
        inputEventAction: InputEventAction,
    ): KMResult<*> {
        // virtual distance between fingers on multitouch gestures
        val fingerGestureDistance = 10L

        if (fingerCount >= GestureDescription.getMaxStrokeCount()) {
            return KMError.GestureStrokeCountTooHigh
        }
        if (duration >= GestureDescription.getMaxGestureDuration()) {
            return KMError.GestureDurationTooHigh
        }

        val pStart = Point(xStart, yStart)
        val pEnd = Point(xEnd, yEnd)

        val gestureBuilder = GestureDescription.Builder()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            gestureBuilder.setDisplayId(getActiveDisplayId())
        }

        if (fingerCount == 1) {
            val p = Path()
            p.moveTo(pStart.x.toFloat(), pStart.y.toFloat())
            p.lineTo(pEnd.x.toFloat(), pEnd.y.toFloat())
            gestureBuilder.addStroke(StrokeDescription(p, 0, duration.toLong()))
        } else {
            // segments between fingers
            val segmentCount = fingerCount - 1
            // the line of the perpendicular line which will be created to place the virtual fingers on it
            val perpendicularLineLength = (fingerGestureDistance * fingerCount).toInt()

            // the length of each segment between fingers
            val segmentLength = perpendicularLineLength / segmentCount
            // perpendicular line of the start swipe point
            val perpendicularLineStart = MathUtils.getPerpendicularOfLine(
                pStart,
                pEnd,
                perpendicularLineLength,
            )
            // perpendicular line of the end swipe point
            val perpendicularLineEnd = MathUtils.getPerpendicularOfLine(
                pEnd,
                pStart,
                perpendicularLineLength,
                true,
            )

            // this is the angle between start and end point to rotate all virtual fingers on the perpendicular lines in the same direction
            val angle =
                MathUtils.angleBetweenPoints(Point(xStart, yStart), Point(xEnd, yEnd)) - 90

            // create the virtual fingers
            for (index in 0..segmentCount) {
                // offset of each finger
                val fingerOffsetLength = index * segmentLength * 2
                // move the coordinates of the current virtual finger on the perpendicular line for the start coordinates
                val startFingerCoordinateWithOffset =
                    MathUtils.movePointByDistanceAndAngle(
                        perpendicularLineStart.start,
                        fingerOffsetLength,
                        angle,
                    )
                // move the coordinates of the current virtual finger on the perpendicular line for the end coordinates
                val endFingerCoordinateWithOffset =
                    MathUtils.movePointByDistanceAndAngle(
                        perpendicularLineEnd.start,
                        fingerOffsetLength,
                        angle,
                    )

                // create a path for each finger, move the coordinates on the perpendicular line and draw it to the end coordinates of the perpendicular line of the end swipe point
                val p = Path()
                p.moveTo(
                    startFingerCoordinateWithOffset.x.toFloat(),
                    startFingerCoordinateWithOffset.y.toFloat(),
                )
                p.lineTo(
                    endFingerCoordinateWithOffset.x.toFloat(),
                    endFingerCoordinateWithOffset.y.toFloat(),
                )

                gestureBuilder.addStroke(StrokeDescription(p, 0, duration.toLong()))
            }
        }

        val success = dispatchGesture(gestureBuilder.build(), null, null)

        return if (success) {
            Success(Unit)
        } else {
            KMError.FailedToDispatchGesture
        }
    }

    override fun pinchScreen(
        x: Int,
        y: Int,
        distance: Int,
        pinchType: PinchScreenType,
        fingerCount: Int,
        duration: Int,
        inputEventAction: InputEventAction,
    ): KMResult<*> {
        if (fingerCount >= GestureDescription.getMaxStrokeCount()) {
            return KMError.GestureStrokeCountTooHigh
        }
        if (duration >= GestureDescription.getMaxGestureDuration()) {
            return KMError.GestureDurationTooHigh
        }

        val gestureBuilder = GestureDescription.Builder()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            gestureBuilder.setDisplayId(getActiveDisplayId())
        }

        val distributedPoints: List<Point> =
            MathUtils.distributePointsOnCircle(Point(x, y), distance.toFloat() / 2, fingerCount)

        for (index in distributedPoints.indices) {
            val p = Path()
            if (pinchType == PinchScreenType.PINCH_IN) {
                p.moveTo(x.toFloat(), y.toFloat())
                p.lineTo(
                    distributedPoints[index].x.toFloat(),
                    distributedPoints[index].y.toFloat(),
                )
            } else {
                p.moveTo(
                    distributedPoints[index].x.toFloat(),
                    distributedPoints[index].y.toFloat(),
                )
                p.lineTo(x.toFloat(), y.toFloat())
            }

            gestureBuilder.addStroke(StrokeDescription(p, 0, duration.toLong()))
        }

        val success = dispatchGesture(gestureBuilder.build(), null, null)

        return if (success) {
            Success(Unit)
        } else {
            KMError.FailedToDispatchGesture
        }
    }

    override fun performActionOnNode(
        findNode: (node: AccessibilityNodeModel) -> Boolean,
        performAction: (node: AccessibilityNodeModel) -> AccessibilityNodeAction?,
    ): KMResult<*> {
        val node = rootInActiveWindow?.findNodeRecursively {
            findNode(it.toModel())
        }

        if (node == null) {
            return KMError.FailedToFindAccessibilityNode
        }

        val (action, extras) = performAction(node.toModel()) ?: return Success(Unit)

        // The node that matches is often not the node that handles the click, so find
        // the node that can actually perform it. Only do this for clicks because
        // performing an action like setting text on a different node would be wrong.
        val targetNode = if (action == AccessibilityNodeInfo.ACTION_CLICK ||
            action == AccessibilityNodeInfo.ACTION_LONG_CLICK
        ) {
            node.findActionTarget(action) ?: node
        } else {
            node
        }

        targetNode.performAction(action, bundleOf(*extras.toList().toTypedArray()))
        node.recycle()

        return Success(Unit)
    }

    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    override fun injectText(text: String) {
        inputMethod?.currentInputConnection?.commitText(
            text,
            // 1 puts the cursor after the inserted text.
            1,
            null,
        )
    }

    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    override fun performImeAction() {
        inputMethod?.currentInputConnection?.performEditorAction(EditorInfo.IME_ACTION_UNSPECIFIED)
    }

    override fun performTalkBackGesture(gesture: TalkBackGestureType): KMResult<*> {
        return TalkbackGesturePerformer.performTalkBackGesture(this, gesture, null)
    }

    override fun getActiveDisplayId(): Int {
        return getActiveDisplayIdExt()
    }
}
