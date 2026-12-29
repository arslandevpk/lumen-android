package com.lumen.viz.ui

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.File
import java.util.zip.ZipFile
import java.util.zip.CRC32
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

    // Only read matching entries. Archive names are never used as disk paths.
    fun archive(input: InputStream, cache: File, remaining: Int,
                consume: (String, () -> ByteArray) -> Unit) {
        val tmp = File.createTempFile("presets-", ".zip", cache)
        try {
            tmp.outputStream().use { out ->
                val buffer = ByteArray(32768)
                var total = 0
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    total += n
                    require(n > 0 && total <= 64 * LIMIT) { "ZIP exceeds 64 MiB" }
                    out.write(buffer, 0, n)
                }
            }
            ZipFile(tmp).use { zip ->
                require(zip.size() <= 20000) { "Too many ZIP entries" }
                val matches = zip.entries().asSequence().filter {
                    !it.isDirectory && it.name.endsWith(".milk", true) &&
                        !it.name.startsWith("__MACOSX/") && !it.name.substringAfterLast('/').startsWith("._")
                }.toList()
                require(matches.isNotEmpty()) { "No presets found in ZIP" }
                require(matches.size <= remaining) { "Limit of 1,000 presets per import" }
                for (entry in matches) {
                    val title = entry.name.replace('\\','/').substringAfterLast('/')
                    consume(title) {
                        require(entry.size in 1L..LIMIT.toLong()) { "Empty or over 1 MiB" }
                        val data = zip.getInputStream(entry).use { read(it) }
                        require(data.size.toLong() == entry.size &&
                            CRC32().apply { update(data) }.value == entry.crc) { "Damaged ZIP entry" }
                        data
                    }
                }
            }
        } finally { tmp.delete() }
    }

    fun id(bytes: ByteArray) = MessageDigest.getInstance("SHA-256")
        .digest(bytes).joinToString("") { "%02x".format(it) }
}
