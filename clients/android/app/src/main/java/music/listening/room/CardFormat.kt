package music.listening.room

import android.app.Activity
import android.app.AlertDialog
import android.content.Context

internal enum class CardFormat(val source: MobileAudio, val label: String) {
    Mp3(MobileAudio.Original, "MP3"),
    Original(MobileAudio.Original, "Original"),
    Opus(MobileAudio.Opus, MobileAudio.Opus.label),
    Aac(MobileAudio.Aac, MobileAudio.Aac.label);

    companion object {
        fun load(context: Context): CardFormat {
            val saved = context.getSharedPreferences("card", Context.MODE_PRIVATE).getString("save_format", null)
            return entries.firstOrNull { it.name == saved } ?: Mp3
        }

        fun choose(activity: Activity, selected: (CardFormat) -> Unit) {
            AlertDialog.Builder(activity).setTitle("Save format")
                .setSingleChoiceItems(entries.map { it.label }.toTypedArray(), load(activity).ordinal) { dialog, index ->
                    val format = entries[index]
                    activity.getSharedPreferences("card", Context.MODE_PRIVATE).edit()
                        .putString("save_format", format.name).apply()
                    dialog.dismiss()
                    selected(format)
                }.setNegativeButton("Cancel", null).show()
        }
    }
}
