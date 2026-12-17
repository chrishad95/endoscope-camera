package io.github.chrishad95.endoscopeviewer.settings

import android.content.Intent
import android.os.Bundle
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.preference.ListPreference
import androidx.preference.Preference
import androidx.preference.PreferenceFragmentCompat
import androidx.preference.SwitchPreferenceCompat
import io.github.chrishad95.endoscopeviewer.R
import io.github.chrishad95.endoscopeviewer.camera.VideoFormat
import io.github.chrishad95.endoscopeviewer.debug.DebugActivity
import com.google.android.material.appbar.MaterialToolbar

/**
 * Settings (FR-6): resolution / frame rate, rotation, mirror / flip, JPG quality, shutter sound,
 * keep screen on and auto-hide, plus the LED note (FR-3: the LED is hardware-only) and the USB
 * debug tools. The preview screen releases the camera while this screen is open and reads the
 * settings again when it comes back, so changes apply on return.
 */
class SettingsActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContentView(R.layout.activity_settings)

        val toolbar = findViewById<MaterialToolbar>(R.id.toolbar)
        toolbar.setNavigationOnClickListener { finish() }

        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.root)) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            view.updatePadding(left = bars.left, top = bars.top, right = bars.right, bottom = bars.bottom)
            insets
        }

        if (savedInstanceState == null) {
            supportFragmentManager.beginTransaction()
                .replace(R.id.settingsContainer, SettingsFragment())
                .commit()
        }
    }

    class SettingsFragment : PreferenceFragmentCompat() {
        override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
            setPreferencesFromResource(R.xml.preferences, rootKey)
            setUpResolution()
            if (AppSettings.shutterSoundRequired()) {
                findPreference<SwitchPreferenceCompat>(AppSettings.KEY_SHUTTER_SOUND)?.apply {
                    isChecked = true
                    isEnabled = false
                    summary = getString(R.string.pref_shutter_sound_required)
                }
            }
            findPreference<Preference>("usb_debug")?.setOnPreferenceClickListener {
                startActivity(Intent(requireContext(), DebugActivity::class.java))
                true
            }
        }

        /** Lists the formats the camera reported last time it was connected (Settings can't open the camera). */
        private fun setUpResolution() {
            val pref = findPreference<ListPreference>(AppSettings.KEY_RESOLUTION) ?: return
            val formats = AppSettings.knownFormats(requireContext())
            val auto = getString(R.string.pref_resolution_auto)
            pref.entries = (listOf(auto) + formats.map(::describe)).toTypedArray()
            pref.entryValues = (listOf(AppSettings.RESOLUTION_AUTO) + formats.map { it.key }).toTypedArray()
            // A choice from a camera that is no longer known falls back to automatic.
            if (pref.findIndexOfValue(pref.value) < 0) pref.value = AppSettings.RESOLUTION_AUTO
            pref.setSummaryProvider {
                val chosen = VideoFormat.fromKey(pref.value)
                when {
                    chosen != null -> describe(chosen)
                    formats.isEmpty() -> getString(R.string.pref_resolution_no_camera)
                    else -> getString(R.string.pref_resolution_auto_current, describe(formats.filter { it.mjpeg }.ifEmpty { formats }.first()))
                }
            }
        }

        private fun describe(f: VideoFormat) =
            getString(R.string.pref_resolution_entry, f.width, f.height, f.fps, if (f.mjpeg) "MJPEG" else "YUV")
    }
}
