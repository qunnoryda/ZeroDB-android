package app.zerodb.player

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.*
import org.junit.Test

class AppearancePrefsTest {
    @Test fun languageRestoreHandlesTagsNamesAndFallback() {
        assertEquals(AppLanguage.System, AppLanguage.restore(null))
        assertEquals(AppLanguage.System, AppLanguage.restore("unknown"))
        assertEquals(AppLanguage.Russian, AppLanguage.restore("ru"))
        assertEquals(AppLanguage.Russian, AppLanguage.restore("Russian"))
        assertEquals(AppLanguage.English, AppLanguage.restore("en"))
        assertEquals(AppLanguage.English, AppLanguage.restore("ENGLISH"))
    }

    @Test fun backdropSettingsClampAndAlphaMath() {
        val defaults = BackdropSettings()
        assertTrue(defaults.isDefault)
        assertEquals(0f, backdropToneOverlayAlpha(defaults), 0.001f)
        assertTrue(backdropImageAlpha(defaults) in 0.5f..0.7f)

        val disabled = BackdropSettings(enabled = false, opacity = 1f, tone = 0.5f)
        assertFalse(disabled.isDefault)
        assertEquals(0f, backdropImageAlpha(disabled), 0.001f)
        assertEquals(0f, backdropToneOverlayAlpha(disabled), 0.001f)

        val clamped = BackdropSettings.clamp(true, 5f, -5f)
        assertEquals(1f, clamped.opacity, 0.001f)
        assertEquals(-0.5f, clamped.tone, 0.001f)
        assertEquals(1f, backdropImageAlpha(clamped), 0.001f)
        assertTrue(backdropToneOverlayAlpha(clamped) > 0.25f)

        val nanSafe = BackdropSettings.clamp(true, Float.NaN, Float.POSITIVE_INFINITY)
        assertTrue(nanSafe.isDefault)
    }

    @Test fun snapshotParsesReduceMotionSetting() {
        fun setting(value: String) = SyncRow(
            owner = "u1",
            kind = "setting",
            uid = "ui.reduce_motion",
            payload = buildJsonObject { put("value", value) }.toString(),
            updated = 100L,
        )
        assertEquals(true, CollectionSnapshot(listOf(setting("1"))).reduceMotion)
        assertEquals(true, CollectionSnapshot(listOf(setting("true"))).reduceMotion)
        assertEquals(false, CollectionSnapshot(listOf(setting("0"))).reduceMotion)
        assertEquals(false, CollectionSnapshot(listOf(setting("false"))).reduceMotion)
        assertNull(CollectionSnapshot(emptyList()).reduceMotion)
    }
}
