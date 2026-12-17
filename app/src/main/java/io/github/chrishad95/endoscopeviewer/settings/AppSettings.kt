package io.github.chrishad95.endoscopeviewer.settings

import android.content.Context
import android.content.SharedPreferences
import android.media.MediaActionSound
import android.os.Build
import androidx.core.content.edit
import androidx.preference.PreferenceManager
import io.github.chrishad95.endoscopeviewer.camera.VideoFormat
import io.github.chrishad95.endoscopeviewer.ui.ImageOrientation

/** Typed access to the values the Settings screen stores (keys match res/xml/preferences.xml). */
object AppSettings {
    const val KEY_RESOLUTION = "resolution"
    const val KEY_ROTATION = "rotation"
    const val KEY_MIRROR = "mirror"
    const val KEY_FLIP = "flip"
    const val KEY_JPEG_QUALITY = "jpeg_quality"
    const val KEY_SHUTTER_SOUND = "shutter_sound"
    const val KEY_KEEP_SCREEN_ON = "keep_screen_on"
    const val KEY_AUTO_HIDE = "auto_hide_controls"

    /** Value of [KEY_RESOLUTION] meaning "pick the highest resolution". */
    const val RESOLUTION_AUTO = "auto"

    /** Formats the last connected camera reported, so Settings can list them without a camera. */
    private const val KEY_KNOWN_FORMATS = "known_formats"

    private const val DEFAULT_JPEG_QUALITY = 95

    private fun prefs(context: Context): SharedPreferences = PreferenceManager.getDefaultSharedPreferences(context)

    fun preferredFormat(context: Context): VideoFormat? = VideoFormat.fromKey(prefs(context).getString(KEY_RESOLUTION, RESOLUTION_AUTO))

    fun knownFormats(context: Context): List<VideoFormat> =
        prefs(context).getString(KEY_KNOWN_FORMATS, "").orEmpty().split(';').mapNotNull(VideoFormat::fromKey)

    fun saveKnownFormats(context: Context, formats: List<VideoFormat>) {
        val value = formats.joinToString(";") { it.key }
        val p = prefs(context)
        if (p.getString(KEY_KNOWN_FORMATS, null) != value) p.edit { putString(KEY_KNOWN_FORMATS, value) }
    }

    fun orientation(context: Context): ImageOrientation {
        val p = prefs(context)
        return ImageOrientation(
            rotation = p.getString(KEY_ROTATION, "0")?.toIntOrNull()?.takeIf { it in listOf(0, 90, 180, 270) } ?: 0,
            mirror = p.getBoolean(KEY_MIRROR, false),
            flip = p.getBoolean(KEY_FLIP, false),
        )
    }

    fun saveOrientation(context: Context, o: ImageOrientation) = prefs(context).edit {
        putString(KEY_ROTATION, o.rotation.toString())
        putBoolean(KEY_MIRROR, o.mirror)
        putBoolean(KEY_FLIP, o.flip)
    }

    fun jpegQuality(context: Context): Int =
        prefs(context).getString(KEY_JPEG_QUALITY, null)?.toIntOrNull()?.coerceIn(1, 100) ?: DEFAULT_JPEG_QUALITY

    fun keepScreenOn(context: Context): Boolean = prefs(context).getBoolean(KEY_KEEP_SCREEN_ON, true)

    fun autoHideControls(context: Context): Boolean = prefs(context).getBoolean(KEY_AUTO_HIDE, true)

    /**
     * Some countries (e.g. Japan, Korea) require camera apps to play a shutter sound. Android 13+
     * tells us when that applies; then the sound always plays and the setting is locked on.
     */
    fun shutterSoundRequired(): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && MediaActionSound.mustPlayShutterSound()

    fun shutterSoundEnabled(context: Context): Boolean =
        shutterSoundRequired() || prefs(context).getBoolean(KEY_SHUTTER_SOUND, true)
}
