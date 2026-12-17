package io.github.chrishad95.endoscopeviewer.settings

import android.content.Context
import android.media.MediaActionSound
import android.os.Build
import androidx.preference.PreferenceManager

/** Typed access to the values the Settings screen stores (keys match res/xml/preferences.xml). */
object AppSettings {
    const val KEY_SHUTTER_SOUND = "shutter_sound"

    /**
     * Some countries (e.g. Japan, Korea) require camera apps to play a shutter sound. Android 13+
     * tells us when that applies; then the sound always plays and the setting is locked on.
     */
    fun shutterSoundRequired(): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && MediaActionSound.mustPlayShutterSound()

    fun shutterSoundEnabled(context: Context): Boolean =
        shutterSoundRequired() ||
            PreferenceManager.getDefaultSharedPreferences(context).getBoolean(KEY_SHUTTER_SOUND, true)
}
