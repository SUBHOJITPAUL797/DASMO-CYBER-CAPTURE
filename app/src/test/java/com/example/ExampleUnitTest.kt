package com.example

import org.junit.Assert.*
import org.junit.Test

/**
 * Example local unit test, which will execute on the development machine (host).
 *
 * See [testing documentation](http://d.android.com/tools/testing).
 */
class ExampleUnitTest {
  @Test
  fun addition_isCorrect() {
    assertEquals(4, 2 + 2)
  }

  @Test
  fun `test default CyberConfig settings`() {
    val config = com.example.model.CyberConfig()
    assertEquals(com.example.model.StreamMode.CAMERA_MIC, config.streamMode)
    assertEquals(com.example.model.StreamResolution.HD_720P, config.resolution)
    assertEquals(60, config.targetFps)
    assertEquals(com.example.model.CameraFacing.BACK, config.cameraFacing)
    assertFalse(config.isTorchOn)
    assertEquals(1.0f, config.zoomFactor, 0.001f)
    assertFalse(config.isVideoPaused)
    assertFalse(config.isMicMuted)
    assertTrue(config.isSpeakerEnabled)
    assertEquals(com.example.model.AudioRouting.AUTO, config.audioRouting)
    assertEquals(8080, config.serverPort)
    assertFalse(config.autoStartCapture)
    assertFalse(config.noiseSuppression)
    assertFalse(config.echoCancellation)
  }

  @Test
  fun `test StreamMode hardware flags for simultaneous and solo modes`() {
    val dual = com.example.model.StreamMode.CAMERA_MIC
    assertTrue(dual.cameraEnabled)
    assertTrue(dual.micEnabled)

    val camOnly = com.example.model.StreamMode.CAMERA_ONLY
    assertTrue(camOnly.cameraEnabled)
    assertFalse(camOnly.micEnabled)

    val micOnly = com.example.model.StreamMode.MIC_ONLY
    assertFalse(micOnly.cameraEnabled)
    assertTrue(micOnly.micEnabled)
    assertFalse(micOnly.screenEnabled)
    assertFalse(micOnly.videoEnabled)

    val screenShare = com.example.model.StreamMode.SCREEN_SHARE
    assertFalse(screenShare.cameraEnabled)
    assertFalse(screenShare.micEnabled)
    assertTrue(screenShare.screenEnabled)
    assertTrue(screenShare.videoEnabled)
  }

  @Test
  fun `test CyberScreenCaptureManager scales portrait and landscape evenly without upscaling`() {
    val portrait = com.example.screen.CyberScreenCaptureManager.computeScaledScreenSize(1080, 2340, 1280)
    assertEquals(0, portrait.first % 2)
    assertEquals(0, portrait.second % 2)
    assertTrue(portrait.second <= 1280)
    assertTrue(portrait.first in 588..592)

    val landscape = com.example.screen.CyberScreenCaptureManager.computeScaledScreenSize(2340, 1080, 1280)
    assertEquals(0, landscape.first % 2)
    assertEquals(0, landscape.second % 2)
    assertTrue(landscape.first <= 1280)
    assertTrue(landscape.second in 588..592)

    val small = com.example.screen.CyberScreenCaptureManager.computeScaledScreenSize(640, 360, 1280)
    assertEquals(640 to 360, small)
  }

  @Test
  fun `test CyberStreamServer ignores frames when stopped`() {
    val server = com.example.network.CyberStreamServer(
      port = 0,
      onRemoteControlAction = { _, _ -> },
      onSpeakerPcmReceived = { _, _, _ -> }
    )
    server.updateFrame(byteArrayOf(1, 2, 3))
    server.notifyStreamStoppedAndStop()
    assertEquals(0, server.connectedClientsFlow.value)
    assertEquals(0, server.bitrateKbpsFlow.value)
  }

  @Test
  fun `test stream resolutions dimensions`() {
    val sd = com.example.model.StreamResolution.SD_480P
    assertEquals(640, sd.width)
    assertEquals(480, sd.height)

    val hd = com.example.model.StreamResolution.HD_720P
    assertEquals(1280, hd.width)
    assertEquals(720, hd.height)

    val fhd = com.example.model.StreamResolution.FHD_1080P
    assertEquals(1920, fhd.width)
    assertEquals(1080, fhd.height)

    val uhd = com.example.model.StreamResolution.UHD_4K
    assertEquals(3840, uhd.width)
    assertEquals(2160, uhd.height)
  }

  @Test
  fun `test CyberFilter enum integrity`() {
    val filters = com.example.model.CyberFilter.values()
    assertTrue(filters.contains(com.example.model.CyberFilter.NONE))
    assertTrue(filters.contains(com.example.model.CyberFilter.CYBER_HUD))
    assertTrue(filters.contains(com.example.model.CyberFilter.MATRIX_RAIN))
    assertTrue(filters.contains(com.example.model.CyberFilter.CHROMA_GREEN))
    assertTrue(filters.contains(com.example.model.CyberFilter.NIGHT_VISION))
    assertTrue(filters.contains(com.example.model.CyberFilter.MONOKAI_CYBER))
  }

  @Test
  fun `test PairedDevice entity creation`() {
    val device = com.example.model.PairedDevice(
      id = "test-uuid",
      name = "Subhojit-PC",
      ipAddress = "192.168.1.50",
      port = 8080
    )
    assertEquals("test-uuid", device.id)
    assertEquals("Subhojit-PC", device.name)
    assertEquals("192.168.1.50", device.ipAddress)
    assertEquals(8080, device.port)
  }
}
