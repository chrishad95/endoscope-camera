package io.github.chrishad95.endoscopeviewer.settings

import android.content.Intent
import android.os.Bundle
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.preference.Preference
import androidx.preference.PreferenceFragmentCompat
import androidx.preference.SwitchPreferenceCompat
import io.github.chrishad95.endoscopeviewer.R
import io.github.chrishad95.endoscopeviewer.debug.DebugActivity
import com.google.android.material.appbar.MaterialToolbar

/**
 * Settings. For now it holds the shutter sound switch, the LED note (FR-3: say clearly that the
 * LED is hardware-only) and the USB debug tools; resolution, rotation and the other FR-6 settings arrive in Milestone 4.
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
    }
}
