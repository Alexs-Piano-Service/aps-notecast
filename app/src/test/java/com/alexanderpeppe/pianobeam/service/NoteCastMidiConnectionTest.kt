package com.alexanderpeppe.pianobeam.service

import android.content.Context
import android.media.midi.MidiDevice
import android.media.midi.MidiDeviceInfo
import android.media.midi.MidiInputPort
import android.media.midi.MidiManager
import android.media.midi.MidiOutputPort
import android.os.Bundle
import android.os.Looper
import com.alexanderpeppe.pianobeam.R
import com.alexanderpeppe.pianobeam.data.AppUiState
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ServiceController
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadow.api.Shadow
import java.util.concurrent.atomic.AtomicLong

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [35],
    shadows = [NoteCastRecordingTest.TestMidiManager::class, NoteCastMidiConnectionTest.TestMidiDevice::class]
)
class NoteCastMidiConnectionTest {
    @Implements(MidiDevice::class)
    class TestMidiDevice {
        var deviceInfo: MidiDeviceInfo? = null
        var infoReads = 0
        var closeCalls = 0
        var onClose: (() -> Unit)? = null
        val inputPortsOpened = mutableListOf<Int>()
        val outputPortsOpened = mutableListOf<Int>()

        @Implementation
        fun getInfo(): MidiDeviceInfo? {
            infoReads++
            return deviceInfo
        }

        @Implementation
        fun openInputPort(portNumber: Int): MidiInputPort? {
            inputPortsOpened.add(portNumber)
            return null
        }

        @Implementation
        fun openOutputPort(portNumber: Int): MidiOutputPort? {
            outputPortsOpened.add(portNumber)
            return null
        }

        @Implementation
        fun close() {
            closeCalls++
            deviceInfo = null
            onClose?.invoke()
        }
    }

    private lateinit var controller: ServiceController<NoteCastService>
    private lateinit var service: NoteCastService
    private lateinit var device: MidiDevice
    private lateinit var deviceShadow: TestMidiDevice
    private val deviceName = "Test MIDI keyboard"
    private val connectionId = "midi:42"
    private val generation = 7L

    @Before
    fun setUp() {
        shadowOf(RuntimeEnvironment.getApplication()).setSystemService(
            Context.MIDI_SERVICE, Shadow.newInstanceOf(MidiManager::class.java)
        )
        controller = Robolectric.buildService(NoteCastService::class.java).create()
        service = controller.get()
        val deadline = System.nanoTime() + 10_000_000_000L
        while (service.state.value.recording.isRecovering && System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse("Recording recovery must finish before seeding connection state", service.state.value.recording.isRecovering)
        device = Shadow.newInstanceOf(MidiDevice::class.java)
        deviceShadow = Shadow.extract(device)
        connectionGeneration().set(generation)
        setState(service.state.value.copy(
            connection = service.state.value.connection.copy(
                connecting = true,
                connected = false,
                deviceName = deviceName,
                address = connectionId,
                message = "Connecting"
            ),
            lastMessage = "Connecting"
        ))
    }

    @After
    fun tearDown() {
        if (::controller.isInitialized) controller.destroy()
    }

    @Test
    fun missingDeviceInfoClosesDeviceAndReportsConnectionFailure() {
        finishConnection()

        assertEquals(1, deviceShadow.closeCalls)
        assertTrue(deviceShadow.inputPortsOpened.isEmpty())
        assertTrue(deviceShadow.outputPortsOpened.isEmpty())
        assertFalse(service.state.value.connection.connecting)
        assertFalse(service.state.value.connection.connected)
        assertEquals(service.getString(R.string.service_could_not_open_midi, deviceName), service.state.value.connection.message)
        assertEquals(service.getString(R.string.service_connection_failed), service.state.value.lastMessage)
    }

    @Test
    fun missingBluetoothDeviceInfoClosesDeviceAndReportsConnectionFailure() {
        val bluetoothAddress = "00:11:22:33:44:55"
        setState(service.state.value.copy(
            connection = service.state.value.connection.copy(address = bluetoothAddress)
        ))

        finishConnection(bluetoothAddress)

        assertEquals(1, deviceShadow.closeCalls)
        assertTrue(deviceShadow.inputPortsOpened.isEmpty())
        assertTrue(deviceShadow.outputPortsOpened.isEmpty())
        assertFalse(service.state.value.connection.connecting)
        assertFalse(service.state.value.connection.connected)
        assertEquals(service.getString(R.string.service_could_not_open_midi, deviceName), service.state.value.connection.message)
        assertEquals(service.getString(R.string.service_connection_failed), service.state.value.lastMessage)
    }

    @Test
    fun staleCallbackClosesDeviceWithoutChangingCurrentAttempt() {
        connectionGeneration().incrementAndGet()
        val currentState = service.state.value

        finishConnection()

        assertEquals(1, deviceShadow.closeCalls)
        assertEquals(0, deviceShadow.infoReads)
        assertTrue(deviceShadow.inputPortsOpened.isEmpty())
        assertEquals(currentState, service.state.value)
    }

    @Test
    fun missingDeviceInfoDoesNotOverwriteAttemptStartedDuringCleanup() {
        val replacement = service.state.value.copy(
            connection = service.state.value.connection.copy(address = "midi:43", deviceName = "New keyboard"),
            lastMessage = "Connecting to new keyboard"
        )
        deviceShadow.onClose = {
            connectionGeneration().incrementAndGet()
            setState(replacement)
        }

        finishConnection()

        assertEquals(1, deviceShadow.closeCalls)
        assertTrue(deviceShadow.inputPortsOpened.isEmpty())
        assertEquals(replacement, service.state.value)
    }

    @Test
    fun validDeviceInfoWithUnavailableInputPortKeepsExistingFailureMessage() {
        deviceShadow.deviceInfo = midiDeviceInfo()

        finishConnection()

        assertEquals(listOf(0), deviceShadow.inputPortsOpened)
        assertTrue(deviceShadow.outputPortsOpened.isEmpty())
        assertEquals(1, deviceShadow.closeCalls)
        // Failure handling must use the validated metadata even after the device is closed.
        assertEquals(1, deviceShadow.infoReads)
        assertFalse(service.state.value.connection.connecting)
        assertFalse(service.state.value.connection.connected)
        assertEquals(service.getString(R.string.service_opened_no_input_port, deviceName), service.state.value.connection.message)
        assertEquals(service.getString(R.string.service_no_input_port), service.state.value.lastMessage)
    }

    private fun midiDeviceInfo(): MidiDeviceInfo = MidiDeviceInfo::class.java.getDeclaredConstructor(
        Integer.TYPE, Integer.TYPE, Integer.TYPE, Integer.TYPE,
        Array<String>::class.java, Array<String>::class.java, Bundle::class.java,
        java.lang.Boolean.TYPE, Integer.TYPE
    ).newInstance(
        MidiDeviceInfo.TYPE_USB, 42, 1, 0, arrayOf("Input"), emptyArray<String>(),
        Bundle().apply { putString(MidiDeviceInfo.PROPERTY_NAME, deviceName) }, false,
        MidiDeviceInfo.PROTOCOL_UNKNOWN
    )

    private fun finishConnection(connectionId: String = this.connectionId) {
        NoteCastService::class.java.getDeclaredMethod(
            "finishMidiConnection", MidiDevice::class.java, String::class.java, String::class.java, java.lang.Long.TYPE
        ).apply { isAccessible = true }.invoke(service, device, deviceName, connectionId, generation)
    }

    private fun connectionGeneration(): AtomicLong = NoteCastService::class.java
        .getDeclaredField("connectionGeneration").apply { isAccessible = true }.get(service) as AtomicLong

    private fun setState(state: AppUiState) {
        @Suppress("UNCHECKED_CAST")
        val flow = NoteCastService::class.java.getDeclaredField("_state").apply { isAccessible = true }
            .get(service) as MutableStateFlow<AppUiState>
        flow.value = state
    }
}
