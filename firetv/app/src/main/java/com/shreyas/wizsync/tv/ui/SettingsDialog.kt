package com.shreyas.wizsync.tv.ui

import android.app.Activity
import android.widget.ArrayAdapter
import android.widget.ListView
import androidx.appcompat.app.AlertDialog
import com.shreyas.wizsync.tv.R
import com.shreyas.wizsync.tv.store.Settings
import com.shreyas.wizsync.tv.sync.BlackAction
import com.shreyas.wizsync.tv.sync.Presets
import com.shreyas.wizsync.tv.sync.StopAction
import com.shreyas.wizsync.tv.sync.Tuning

/**
 * Advanced settings as a D-pad friendly list: Select on a row moves it to its next value, in place, so nothing needs
 * typing. Tuning rows offer "Preset (value)" first, which follows whatever preset and intensity are chosen.
 */
class SettingsDialog(
    private val activity: Activity,
    private val settings: Settings,
    private val onChanged: () -> Unit,
) {
    private enum class Row { SMOOTHING, SATURATION, LEAD, RATE, STOP, BLACK, WAKE, VIDEO, RESET }

    fun show() {
        val rows = Row.entries
        val adapter = ArrayAdapter(activity, android.R.layout.simple_list_item_1, labels())
        val dialog = AlertDialog.Builder(activity)
            .setTitle(R.string.settings_title)
            .setAdapter(adapter, null)
            .setPositiveButton(R.string.action_save, null)
            .create()
        dialog.setOnShowListener {
            val list: ListView = dialog.listView
            list.setOnItemClickListener { _, _, position, _ ->
                advance(rows[position])
                adapter.clear()
                adapter.addAll(labels())
                adapter.notifyDataSetChanged()
                list.setSelection(position)
                onChanged()
            }
        }
        dialog.show()
    }

    private fun advance(row: Row) {
        val t = settings.tuning
        when (row) {
            Row.SMOOTHING -> settings.setTuning(t.copy(smoothing = Tuning.next(Tuning.SMOOTHING, t.smoothing)))
            Row.SATURATION -> settings.setTuning(t.copy(saturation = Tuning.next(Tuning.SATURATION, t.saturation)))
            Row.LEAD -> settings.setTuning(t.copy(leadMs = Tuning.next(Tuning.LEAD_MS, t.leadMs)))
            Row.RATE -> settings.setTuning(t.copy(rate = Tuning.next(Tuning.RATE, t.rate)))
            Row.STOP -> settings.setStopAction(StopAction.entries.let { it[(settings.stopAction.ordinal + 1) % it.size] })
            Row.BLACK -> settings.setBlackAction(BlackAction.entries.let { it[(settings.blackAction.ordinal + 1) % it.size] })
            Row.WAKE -> settings.setStartOnWake(!settings.startOnWake)
            Row.VIDEO -> settings.setVideoFix(settings.videoFix.next())
            Row.RESET -> settings.resetAdvanced()
        }
    }

    private fun labels(): List<String> {
        val t = settings.tuning
        // what the preset gives after intensity, before overrides: shown next to "Preset"
        val base = settings.intensity.apply(Presets.byId(settings.presetId))
        fun preset(v: String) = activity.getString(R.string.from_preset, v)
        fun f2(x: Float) = "%.2f".format(x).trimEnd('0').trimEnd('.')
        return listOf(
            activity.getString(R.string.set_smoothing, t.smoothing?.let(::f2) ?: preset(f2(base.smoothing))),
            activity.getString(R.string.set_saturation, t.saturation?.let { "${f2(it)}×" } ?: preset("${f2(base.saturation)}×")),
            activity.getString(R.string.set_lead, t.leadMs?.let { "$it ms" } ?: preset("${base.leadMs} ms")),
            activity.getString(R.string.set_rate, t.rate?.let { it.toInt().toString() } ?: preset(base.rate.toInt().toString())),
            activity.getString(R.string.set_stop, settings.stopAction.label),
            activity.getString(R.string.set_black, settings.blackAction.label),
            activity.getString(R.string.set_wake, activity.getString(if (settings.startOnWake) R.string.on else R.string.off)),
            activity.getString(R.string.set_video, settings.videoFix.label),
            activity.getString(R.string.set_reset),
        )
    }
}
