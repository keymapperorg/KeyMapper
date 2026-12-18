package io.github.sds100.keymapper.base.detection

import android.accessibilityservice.AccessibilityService
import android.view.KeyEvent
import io.github.sds100.keymapper.base.input.InputEventHub
import io.github.sds100.keymapper.base.system.accessibility.IAccessibilityService
import io.github.sds100.keymapper.common.utils.State
import io.github.sds100.keymapper.data.repositories.FloatingButtonRepository
import io.github.sds100.keymapper.data.repositories.GroupRepository
import io.github.sds100.keymapper.data.repositories.KeyMapRepository
import io.github.sds100.keymapper.data.repositories.PreferenceRepository
import io.github.sds100.keymapper.system.volume.VolumeAdapter
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.mockito.MockedStatic
import org.mockito.Mockito.mockStatic
import org.mockito.kotlin.any
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify

@OptIn(ExperimentalCoroutinesApi::class)
class DetectKeyMapsUseCaseImplTest {

    private val testScope = TestScope(UnconfinedTestDispatcher())
    private lateinit var mockedKeyEvent: MockedStatic<KeyEvent>
    private lateinit var accessibilityService: IAccessibilityService
    private lateinit var volumeAdapter: VolumeAdapter
    private lateinit var inputEventHub: InputEventHub
    private lateinit var useCase: DetectKeyMapsUseCaseImpl

    @Before
    fun init() {
        mockedKeyEvent = mockStatic(KeyEvent::class.java)

        accessibilityService = mock()
        volumeAdapter = mock()
        inputEventHub = mock {
            on { isSystemBridgeConnected() } doReturn false
        }

        useCase = DetectKeyMapsUseCaseImpl(
            accessibilityService = accessibilityService,
            coroutineScope = testScope,
            keyMapRepository = mock<KeyMapRepository> {
                on { keyMapList } doReturn flowOf(State.Data(emptyList()))
            },
            floatingButtonRepository = mock<FloatingButtonRepository> {
                on { buttonsList } doReturn flowOf(State.Data(emptyList()))
            },
            groupRepository = mock<GroupRepository> {
                on { groups } doReturn flowOf(emptyList())
            },
            preferenceRepository = mock<PreferenceRepository> {
                on { get<Any>(any()) } doReturn flowOf(null)
            },
            volumeAdapter = volumeAdapter,
            toastAdapter = mock(),
            resourceProvider = mock(),
            vibrator = mock(),
            inputEventHub = inputEventHub,
        )
    }

    @After
    fun tearDown() {
        mockedKeyEvent.close()
    }

    private fun imitatePress(keyCode: Int) {
        useCase.imitateKeyEvent(keyCode = keyCode, action = KeyEvent.ACTION_DOWN)
        useCase.imitateKeyEvent(keyCode = keyCode, action = KeyEvent.ACTION_UP)
    }

    /**
     * #2164
     */
    @Test
    fun `Imitating a volume up press without Expert Mode raises the volume once`() {
        imitatePress(KeyEvent.KEYCODE_VOLUME_UP)

        verify(volumeAdapter, times(1)).raiseVolume(showVolumeUi = true)
    }

    /**
     * #2164
     */
    @Test
    fun `Imitating a volume down press without Expert Mode lowers the volume once`() {
        imitatePress(KeyEvent.KEYCODE_VOLUME_DOWN)

        verify(volumeAdapter, times(1)).lowerVolume(showVolumeUi = true)
    }

    /**
     * #2164
     */
    @Test
    fun `Imitating a back press without Expert Mode goes back once`() {
        imitatePress(KeyEvent.KEYCODE_BACK)

        verify(accessibilityService, times(1))
            .doGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
    }

    /**
     * #2164
     */
    @Test
    fun `Imitating a held volume up key without Expert Mode raises the volume for every repeat`() {
        repeat(3) {
            useCase.imitateKeyEvent(
                keyCode = KeyEvent.KEYCODE_VOLUME_UP,
                action = KeyEvent.ACTION_DOWN,
            )
        }
        useCase.imitateKeyEvent(keyCode = KeyEvent.KEYCODE_VOLUME_UP, action = KeyEvent.ACTION_UP)

        verify(volumeAdapter, times(3)).raiseVolume(showVolumeUi = true)
    }

    /**
     * #2164
     */
    @Test
    fun `Imitating a press of a key that is not emulated without Expert Mode injects down and up`() {
        imitatePress(KeyEvent.KEYCODE_A)

        verify(inputEventHub, times(2)).injectKeyEventAsync(any())
        verify(volumeAdapter, never()).raiseVolume(showVolumeUi = true)
    }
}
