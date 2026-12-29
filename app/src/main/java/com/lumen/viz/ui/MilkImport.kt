package com.lumen.viz.ui

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.security.MessageDigest

internal object MilkImport {
    const val LIMIT = 1024 * 1024
    private val header = Regex("""(?im)^[ \t]*\[preset\d+][ \t]*$""")
    private val setting = Regex("""(?im)^[ \t]*[a-z_]\w*[ \t]*=[ \t]*\S""")
    private val sampler = Regex("""(?i)\bsampler_([a-z0-9_]+)""")
    private val image = Regex("""(?im)^[ \t]*(?:shapecode_\d+_)?(?:image|texture|img)[ \t]*=[ \t]*([^\r\n;]+)""")
    private val prefix = Regex("^[fp][cw]_")
    private val builtIn = Regex("""(?:main|blur[123]|noise(?:vol)?_(?:lq|mq|hq|lq_lite))""")

    fun read(input: InputStream): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            require(n > 0 && out.size() + n <= LIMIT) { "Unreadable or over 1 MiB" }
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    fun inspect(bytes: ByteArray): String {
        val text = bytes.toString(Charsets.UTF_8).removePrefix("\uFEFF")
        val section = header.find(text)
        require(section != null && setting.containsMatchIn(text.substring(section.range.last + 1)) &&
            '\u0000' !in text && text.lineSequence().none { it.length > 16384 }) {
            "Invalid MilkDrop preset"
        }
        val names = sampler.findAll(text).map { it.groupValues[1].lowercase().replace(prefix, "") } +
            image.findAll(text).map { it.groupValues[1].trim() }
        return names.map { it.take(60) }
            .filterNot { builtIn.matches(it) }.distinct().take(3).joinToString()
    }

    fun id(bytes: ByteArray) = MessageDigest.getInstance("SHA-256")
        .digest(bytes).joinToString("") { "%02x".format(it) }
}
