package com.alexanderpeppe.pianobeam.testing

import android.content.pm.ProviderInfo
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class HardwareTestProviderPermissionTest {
    @Test fun unprivilegedCallerIsRejectedBeforeCommandParsingOrServiceBinding() {
        val provider = HardwareTestProvider()
        provider.attachInfo(RuntimeEnvironment.getApplication(), ProviderInfo().apply {
            authority = "com.alexanderpeppe.notecast.hardwaretest"
            exported = true
            readPermission = "android.permission.DUMP"
            writePermission = "android.permission.DUMP"
        })
        try {
            // Malformed input must not reach parsing: permission is enforced inside call itself.
            assertThrows(SecurityException::class.java) { provider.call("command", "not base64", null) }
        } finally {
            provider.shutdown()
        }
    }
}
