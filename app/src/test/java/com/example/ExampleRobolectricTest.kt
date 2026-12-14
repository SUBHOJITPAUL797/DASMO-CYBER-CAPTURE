package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ExampleRobolectricTest {

  @Test
  fun `read string from context`() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val appName = context.getString(R.string.app_name)
    assertEquals("DASMO CYBER CAPTURE", appName)
  }

  @Test
  fun `cyberAudioEngine initializes and releases cleanly`() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val engine = com.example.audio.CyberAudioEngine(context)
    assertEquals("Phone Mic", engine.activeMicDeviceName.value)
    engine.release()
  }

  @Test
  fun `1920 byte 10ms stereo PCM is preserved without half-pitch mono doubling`() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val engine = com.example.audio.CyberAudioEngine(context)

    val stereo1920 = ByteArray(1920)
    for (f in 0 until 480) {
      val left = (f * 23).toShort()
      val right = (-f * 17).toShort()
      val base = f * 4
      stereo1920[base] = (left.toInt() and 0xFF).toByte()
      stereo1920[base + 1] = ((left.toInt() shr 8) and 0xFF).toByte()
      stereo1920[base + 2] = (right.toInt() and 0xFF).toByte()
      stereo1920[base + 3] = ((right.toInt() shr 8) and 0xFF).toByte()
    }

    val out = engine.prepareSpeakerStereoFrame(stereo1920, 0, stereo1920.size, channels = 2)
    assertNotNull(out)
    assertEquals(1920, out!!.size)
    assertArrayEquals(stereo1920, out)

    val p1 = engine.prepareSpeakerStereoFrame(stereo1920, 0, 1001, channels = 2)
    val p2 = engine.prepareSpeakerStereoFrame(stereo1920, 1001, 919, channels = 2)
    assertNotNull(p1)
    assertNotNull(p2)
    assertEquals(1000, p1!!.size)
    assertEquals(920, p2!!.size)
    assertArrayEquals(stereo1920, p1 + p2)

    val mono480Samples = ByteArray(960)
    for (i in 0 until 480) {
      mono480Samples[i * 2] = (i and 0xFF).toByte()
      mono480Samples[i * 2 + 1] = ((i shr 8) and 0xFF).toByte()
    }
    val expanded = engine.prepareSpeakerStereoFrame(mono480Samples, 0, mono480Samples.size, channels = 1)
    assertNotNull(expanded)
    assertEquals(1920, expanded!!.size)
    engine.release()
  }

  @Test
  fun `bluetooth headphones preserve Hi-Fi A2DP media mode instead of HFP call mode when speaker active`() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val engine = com.example.audio.CyberAudioEngine(context)

    // When PC -> Phone Speaker audio is enabled in AUTO routing with BT A2DP headphones connected,
    // Hi-Fi media must be preserved and BT SCO must NOT be chosen (which would force mono call audio).
    val preserveInAutoWithA2dp = engine.shouldPreserveHiFiMedia(
      preferHiFi = true,
      routing = com.example.model.AudioRouting.AUTO,
      outputDeviceTypes = intArrayOf(android.media.AudioDeviceInfo.TYPE_BLUETOOTH_A2DP)
    )
    assertEquals(true, preserveInAutoWithA2dp)

    val choiceWithSpeakerOn = engine.resolveInputDeviceChoice(
      hasWired = false,
      hasUsb = false,
      hasBtSco = true,
      preferHiFiMedia = preserveInAutoWithA2dp
    )
    assertEquals(com.example.audio.CyberAudioEngine.InputDeviceChoice.BUILTIN_MIC, choiceWithSpeakerOn)

    // Wired headset mics never degrade output to HFP call mode so they remain preferred even when Speaker is ON
    val choiceWired = engine.resolveInputDeviceChoice(
      hasWired = true,
      hasUsb = false,
      hasBtSco = true,
      preferHiFiMedia = preserveInAutoWithA2dp
    )
    assertEquals(com.example.audio.CyberAudioEngine.InputDeviceChoice.WIRED_HEADSET, choiceWired)

    // When user turns Speaker OFF (no PC -> Phone media playback), BT SCO mic can be used cleanly
    val preserveWhenSpeakerOff = engine.shouldPreserveHiFiMedia(
      preferHiFi = false,
      routing = com.example.model.AudioRouting.AUTO,
      outputDeviceTypes = intArrayOf(android.media.AudioDeviceInfo.TYPE_BLUETOOTH_A2DP)
    )
    assertEquals(false, preserveWhenSpeakerOff)

    val choiceWithSpeakerOff = engine.resolveInputDeviceChoice(
      hasWired = false,
      hasUsb = false,
      hasBtSco = true,
      preferHiFiMedia = preserveWhenSpeakerOff
    )
    assertEquals(com.example.audio.CyberAudioEngine.InputDeviceChoice.BLUETOOTH_SCO, choiceWithSpeakerOff)

    engine.release()
  }
}
