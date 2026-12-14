package com.imperialreader.ui.sharing

import android.app.Activity
import android.content.ComponentName
import android.content.pm.ActivityInfo
import com.google.zxing.integration.android.IntentIntegrator
import com.imperialreader.App
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = App::class)
class QrCaptureActivityTest {
    @Test
    fun scannerUsesCurrentOrientationAndHandlesRotationWithoutActivityRestart() {
        val context = RuntimeEnvironment.getApplication()
        val info = context.packageManager.getActivityInfo(
            ComponentName(context, QrCaptureActivity::class.java),
            0
        )

        assertEquals(ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED, info.screenOrientation)
        assertTrue(info.configChanges and ActivityInfo.CONFIG_ORIENTATION != 0)
        assertTrue(info.configChanges and ActivityInfo.CONFIG_SCREEN_SIZE != 0)
        assertTrue(info.configChanges and ActivityInfo.CONFIG_KEYBOARD_HIDDEN != 0)
    }

    @Test
    fun scanIntentTargetsCustomCaptureActivityWithoutLockingOrientation() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val intent = IntentIntegrator(activity)
            .setCaptureActivity(QrCaptureActivity::class.java)
            .setOrientationLocked(false)
            .createScanIntent()

        assertEquals(QrCaptureActivity::class.java.name, intent.component?.className)
        assertFalse(intent.getBooleanExtra("SCAN_ORIENTATION_LOCKED", true))
    }
}
