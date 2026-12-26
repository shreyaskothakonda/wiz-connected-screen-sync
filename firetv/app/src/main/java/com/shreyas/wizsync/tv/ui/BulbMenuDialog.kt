package com.shreyas.wizsync.tv.ui

import android.app.Activity
import android.text.InputFilter
import android.view.WindowManager
import android.widget.EditText
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import com.shreyas.wizsync.tv.App
import com.shreyas.wizsync.tv.R
import com.shreyas.wizsync.tv.store.Bulb
import com.shreyas.wizsync.tv.store.BulbType
import com.shreyas.wizsync.tv.store.Settings
import com.shreyas.wizsync.tv.sync.SyncEngine
import com.shreyas.wizsync.tv.sync.WARM_WHITE
import com.shreyas.wizsync.tv.sync.Zone

/**
 * Rename / Identify / Screen zone / Group / Local key / Remove for one bulb.
 * [engine] is the live engine while syncing, else null.
 */
class BulbMenuDialog(
    private val activity: Activity,
    private val settings: Settings,
    private val engine: () -> SyncEngine?,
    private val onChanged: () -> Unit,
) {
    private enum class Action { RENAME, IDENTIFY, ZONE, GROUP, KEY, REMOVE }

    fun show(bulb: Bulb) {
        val actions = buildList {
            add(Action.RENAME)
            if (bulb.type == BulbType.WIZ) add(Action.IDENTIFY)
            if (bulb.type == BulbType.TUYA) add(Action.KEY)
            add(Action.ZONE)
            add(Action.GROUP)
            add(Action.REMOVE)
        }
        val labels = actions.map {
            when (it) {
                Action.RENAME -> activity.getString(R.string.menu_rename)
                Action.IDENTIFY -> activity.getString(R.string.menu_identify)
                Action.ZONE -> activity.getString(R.string.menu_zone, bulb.zone.label)
                Action.GROUP -> activity.getString(R.string.menu_group, bulb.group.ifEmpty { activity.getString(R.string.menu_no_group) })
                Action.KEY -> activity.getString(R.string.menu_tuya_key)
                Action.REMOVE -> activity.getString(R.string.menu_remove)
            }
        }.toTypedArray()
        AlertDialog.Builder(activity)
            .setTitle(bulb.name)
            .setItems(labels) { _, which ->
                when (actions[which]) {
                    Action.RENAME -> rename(bulb)
                    Action.IDENTIFY -> identify(bulb)
                    Action.ZONE -> chooseZone(bulb)
                    Action.GROUP -> chooseGroup(bulb)
                    Action.KEY -> enterKey(bulb)
                    Action.REMOVE -> {
                        settings.remove(bulb.mac)
                        onChanged()
                    }
                }
            }
            .show()
    }

    private fun textDialog(title: String, initial: String, hint: String? = null, onSave: (String) -> Unit) {
        val input = EditText(activity).apply {
            setText(initial)
            setSelectAllOnFocus(true)
            setSingleLine()
            if (hint != null) this.hint = hint
        }
        val dialog = AlertDialog.Builder(activity)
            .setTitle(title)
            .setView(input)
            .setPositiveButton(R.string.action_save) { _, _ -> onSave(input.text.toString().trim()) }
            .setNegativeButton(R.string.action_cancel, null)
            .create()
        dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE)
        dialog.show()
    }

    private fun rename(bulb: Bulb) = textDialog(activity.getString(R.string.rename_title), bulb.name) { name ->
        if (name.isNotEmpty()) {
            settings.rename(bulb.mac, name)
            onChanged()
        }
    }

    /** The screen map: move the box with the D-pad, Size cycles small / quarter / whole. Live while syncing. */
    private fun chooseZone(bulb: Bulb) {
        val metrics = android.util.DisplayMetrics().also {
            @Suppress("DEPRECATION") activity.windowManager.defaultDisplay.getRealMetrics(it)
        }
        val others = settings.bulbs.filter { it.mac != bulb.mac && it.enabled && !it.zone.isFull }.map { it.name to it.zone }
        val original = bulb.zone
        val aspect = maxOf(metrics.widthPixels, metrics.heightPixels).toFloat() / minOf(metrics.widthPixels, metrics.heightPixels)
        val preview = PlacementPreview(bulb.ip, engine(), aspect)
        lateinit var dialog: AlertDialog
        val map = ScreenMapView(
            activity, maxOf(metrics.widthPixels, metrics.heightPixels), minOf(metrics.widthPixels, metrics.heightPixels),
            bulb.name, others, original,
            onMove = { settings.setZone(bulb.mac, it); preview.show(it) }, // the bulb shows the gradient colour under its box
            onSelect = { dialog.dismiss(); onChanged() },
        )
        val pad = (24 * activity.resources.displayMetrics.density).toInt()
        val frame = android.widget.FrameLayout(activity).apply { setPadding(pad, pad / 2, pad, 0); addView(map) }
        dialog = AlertDialog.Builder(activity)
            .setTitle(activity.getString(R.string.zone_map_title, bulb.name))
            .setMessage(R.string.zone_map_hint)
            .setView(frame)
            .setPositiveButton(R.string.zone_map_done) { _, _ -> onChanged() }
            .setNeutralButton(R.string.zone_map_size, null)
            .setNegativeButton(android.R.string.cancel) { _, _ ->
                settings.setZone(bulb.mac, original)
                onChanged()
            }
            .setOnCancelListener {
                settings.setZone(bulb.mac, original)
                onChanged()
            }
            .create()
        dialog.setOnDismissListener { preview.stop() }
        dialog.setOnShowListener {
            preview.start(map.zone)
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
                val z = map.zone
                val w = z.x1 - z.x0
                map.zone = when {
                    z.isFull -> z.resized(1f / 3, 1f / 3)
                    w < 0.4f -> z.resized(0.5f, 0.5f)
                    else -> Zone.FULL
                }
            }
            map.requestFocus()
        }
        dialog.show()
        dialog.window?.setLayout((metrics.widthPixels * 0.62f).toInt(), android.view.ViewGroup.LayoutParams.WRAP_CONTENT)
    }

    private fun chooseGroup(bulb: Bulb) {
        val groups = settings.groups()
        val labels = listOf(activity.getString(R.string.group_none)) + groups + activity.getString(R.string.group_new)
        AlertDialog.Builder(activity)
            .setTitle(R.string.group_title)
            .setSingleChoiceItems(labels.toTypedArray(), if (bulb.group.isEmpty()) 0 else groups.indexOf(bulb.group) + 1) { d, which ->
                d.dismiss()
                when (which) {
                    0 -> { settings.setGroup(bulb.mac, ""); onChanged() }
                    labels.size - 1 -> textDialog(activity.getString(R.string.group_new_title), "") { name ->
                        if (name.isNotEmpty()) {
                            settings.setGroup(bulb.mac, name.take(MAX_GROUP_NAME))
                            onChanged()
                        }
                    }
                    else -> { settings.setGroup(bulb.mac, groups[which - 1]); onChanged() }
                }
            }
            .show()
    }

    private fun enterKey(bulb: Bulb) {
        val input = EditText(activity).apply {
            setSingleLine()
            hint = activity.getString(R.string.tuya_key_hint)
            filters = arrayOf(InputFilter.LengthFilter(16))
        }
        val dialog = AlertDialog.Builder(activity)
            .setTitle(activity.getString(R.string.tuya_key_title, bulb.name))
            .setView(input)
            .setPositiveButton(R.string.action_save) { _, _ ->
                val key = input.text.toString().trim()
                if (key.length == 16) {
                    settings.setTuyaKey(bulb.mac, key)
                    onChanged()
                } else {
                    Toast.makeText(activity, R.string.tuya_key_bad, Toast.LENGTH_LONG).show()
                }
            }
            .setNegativeButton(R.string.action_cancel, null)
            .create()
        dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE)
        dialog.show()
    }

    /** Blinks the bulb white off the main thread, then hands it back to sync (or warm white when idle). */
    private fun identify(bulb: Bulb) {
        val eng = engine()
        Thread({
            try {
                eng?.muted?.add(bulb.ip)
                App.wiz.identify(bulb.ip)
                // The engine decides: off, warm white, or the sync colour on its next tick.
                if (eng != null) eng.restore(bulb.ip) else App.wiz.send(bulb.ip, WARM_WHITE)
            } catch (_: Exception) {
                // A bulb that does not answer simply does not blink.
            } finally {
                eng?.muted?.remove(bulb.ip)
            }
        }, "wizsync-identify").start()
    }

    private companion object {
        const val MAX_GROUP_NAME = 16
    }
}
