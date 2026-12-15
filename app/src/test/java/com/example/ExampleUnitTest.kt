package com.example

import com.example.data.model.LanguageCatalog
import com.example.ocr.OcrScript
import com.example.ocr.OcrTextRecognizer
import com.example.updater.AppUpdateManager
import com.example.updater.AppVersionComparator
import org.junit.Assert.*
import org.junit.Test

/**
 * Local JVM unit tests for SuaraLingo.
 */
class ExampleUnitTest {
  @Test
  fun addition_isCorrect() {
    assertEquals(4, 2 + 2)
  }

  @Test
  fun languageCatalog_containsIndonesianAndEnglish() {
    val id = LanguageCatalog.findByCode("id")
    val en = LanguageCatalog.findByCode("en")
    assertEquals("id-ID", id.localeTag)
    assertEquals("en-US", en.localeTag)
    assertTrue(LanguageCatalog.allLanguages.size >= 15)
  }

  @Test
  fun ocrRecognizer_mapsLanguagesToExpectedScripts() {
    assertEquals(OcrScript.LATIN, OcrTextRecognizer.scriptForLanguage("id"))
    assertEquals(OcrScript.LATIN, OcrTextRecognizer.scriptForLanguage("en"))
    assertEquals(OcrScript.JAPANESE, OcrTextRecognizer.scriptForLanguage("ja"))
    assertEquals(OcrScript.KOREAN, OcrTextRecognizer.scriptForLanguage("ko"))
    assertEquals(OcrScript.CHINESE, OcrTextRecognizer.scriptForLanguage("zh"))
    assertEquals(OcrScript.DEVANAGARI, OcrTextRecognizer.scriptForLanguage("hi"))
    assertTrue(OcrTextRecognizer.isOcrOptimizedForLanguage("ja"))
    assertFalse(OcrTextRecognizer.isOcrOptimizedForLanguage("ar"))
  }

  @Test
  fun versionComparator_handlesPreReleaseBuildsCorrectly() {
    assertTrue(AppVersionComparator.isRemoteVersionNewer("0.1-build9", "v0.1-build10"))
    assertFalse(AppVersionComparator.isRemoteVersionNewer("0.1-build10", "v0.1-build10"))
    assertTrue(AppVersionComparator.isRemoteVersionNewer("0.1-build10", "v0.1.0"))
  }

  @Test
  fun appUpdateManager_detectsSigningCertificateConflictAccurately() {
    val certA = AppUpdateManager.sha256Hex("debug-keystore-a".toByteArray())
    val certB = AppUpdateManager.sha256Hex("debug-keystore-b".toByteArray())
    assertEquals(64, certA.length)
    assertFalse(AppUpdateManager.hasCertificateConflict(setOf(certA), setOf(certA)))
    assertTrue(AppUpdateManager.hasCertificateConflict(setOf(certA), setOf(certB)))
    assertFalse(AppUpdateManager.hasCertificateConflict(emptySet(), setOf(certB)))
    assertFalse(AppUpdateManager.hasCertificateConflict(setOf(certA), emptySet()))
  }
}
