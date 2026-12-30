package com.lumen.viz

internal object PickerTypes {
    // Android providers commonly report .milk as generic binary or plain text.
    val presets get() = arrayOf("application/x-milkdrop", "application/octet-stream",
        "text/plain", "application/zip", "application/x-zip-compressed", "application/x-zip")
    private val tracks = setOf("mp3", "mp2", "wav", "wave", "flac", "m4a", "m4b",
        "aac", "adts", "ogg", "oga", "opus", "amr", "awb", "mka", "aif", "aiff",
        "alac", "wma", "ac3", "eac3", "mid", "midi", "xmf", "mxmf", "rtttl",
        "rtx", "ota", "imy", "caf", "weba")

    private fun ext(name: String) = if (name.substringBeforeLast('.').isBlank()) ""
        else name.substringAfterLast('.', "").lowercase()

    fun preset(name: String) = ext(name) in setOf("milk", "zip")
    fun track(name: String) = ext(name) in tracks
}
