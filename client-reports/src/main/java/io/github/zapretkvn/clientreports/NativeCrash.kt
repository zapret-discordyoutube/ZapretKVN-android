package io.github.zapretkvn.clientreports

/** One frame of a native crash: the library, the address inside it and the function when the library names it. */
data class NativeFrame(val module: String, val relPc: Long, val function: String, val buildId: String)

/**
 * Where a native crash of an earlier run happened, out of the tombstone Android keeps for the app (`ApplicationExitInfo.getTraceInputStream`,
 * a `Tombstone` protobuf since Android 12). Only the signal and the top frames of the crashed thread are taken: the rest of a tombstone
 * is memory, registers and journal lines, and none of it may leave the device.
 */
data class NativeCrash(val signal: String, val thread: String, val frames: List<NativeFrame>) {
    /** What the signature is made of: the signal and nothing that a new build moves. */
    val text: String get() = listOf("crash:native_crash", signal).filter(String::isNotEmpty).joinToString(" ")

    /** `library.function:0` or `library:0`, the crashed place first; repeats of one library without names are one frame. */
    val where: List<String>
        get() = frames.mapNotNull { frame ->
            AppErrors.frame(if (frame.function.isEmpty()) frame.module else frame.module + "." + frame.function.substringBefore('('), 0)
        }.fold(emptyList<String>()) { kept, next -> if (kept.lastOrNull() == next) kept else kept + next }.take(AppErrors.MAX_FRAMES)

    /** One line for the sample: with the addresses and the build ids, so that the symbols of that build name the functions. */
    val sample: String
        get() = text + (if (thread.isEmpty()) "" else " thread $thread") + ": " + frames.joinToString(" < ") { frame ->
            frame.module + "+0x" + frame.relPc.toString(16) + (if (frame.function.isEmpty()) "" else " (" + frame.function.take(60) + ")") +
                (if (frame.buildId.isEmpty()) "" else " [" + frame.buildId.take(12) + "]")
        }

    companion object {
        const val MAX_BYTES = 8 * 1024 * 1024
        private const val MAX_FRAMES = 12

        /** null = not a tombstone, or one without a crashed thread. */
        fun parse(tombstone: ByteArray): NativeCrash? = runCatching {
            var tid = -1L
            var signal = ""
            val threads = ArrayList<Pair<Long, Slice>>()
            Slice(tombstone, 0, tombstone.size).fields { number, value, bytes ->
                when {
                    number == 6 && bytes == null -> tid = value
                    number == 10 && bytes != null -> signal = signal(bytes)
                    number == 16 && bytes != null -> {
                        var id = -1L
                        var body: Slice? = null
                        bytes.fields { key, entry, inner -> if (key == 1 && inner == null) id = entry else if (key == 2) body = inner }
                        body?.let { threads += id to it }
                    }
                }
            }
            val crashed = threads.firstOrNull { it.first == tid }?.second ?: return null
            var name = ""
            val frames = ArrayList<NativeFrame>()
            crashed.fields { number, _, bytes ->
                if (bytes != null && number == 2) name = bytes.text()
                if (bytes != null && number == 4 && frames.size < MAX_FRAMES) frames += frame(bytes)
            }
            NativeCrash(signal, name.filter { it.isLetterOrDigit() || it in "-_.:/ " }.take(24), frames).takeIf { frames.isNotEmpty() }
        }.getOrNull()

        private fun signal(bytes: Slice): String {
            var name = ""
            var code = ""
            bytes.fields { number, _, text -> if (text != null && number == 2) name = text.text() else if (text != null && number == 4) code = text.text() }
            return listOf(name, code).map { part -> part.filter { it.isLetterOrDigit() || it == '_' }.take(24) }.filter(String::isNotEmpty).joinToString(" ")
        }

        private fun frame(bytes: Slice): NativeFrame {
            var relPc = 0L
            var function = ""
            var file = ""
            var buildId = ""
            bytes.fields { number, value, text ->
                when {
                    number == 1 && text == null -> relPc = value
                    number == 4 && text != null -> function = text.text()
                    number == 6 && text != null -> file = text.text()
                    number == 8 && text != null -> buildId = text.text()
                }
            }
            // «/data/app/…/base.apk!libbox.so»: only the library, the path names the install
            val module = file.substringAfterLast('/').substringAfterLast('!').ifEmpty { "unknown" }
            return NativeFrame(module, relPc, function, buildId.filter { it.isLetterOrDigit() })
        }
    }
}

/** A part of a protobuf message; [fields] walks its fields without copying: number, the value of a varint, the bytes of a nested one. */
private class Slice(private val source: ByteArray, private val from: Int, private val to: Int) {
    fun text(): String = String(source, from, to - from, Charsets.UTF_8)

    fun fields(visit: (number: Int, value: Long, bytes: Slice?) -> Unit) {
        var at = from
        fun varint(): Long {
            var result = 0L
            var shift = 0
            while (true) {
                require(at < to && shift < 64)
                val byte = source[at++].toInt()
                result = result or ((byte and 0x7F).toLong() shl shift)
                if (byte and 0x80 == 0) return result
                shift += 7
            }
        }
        while (at < to) {
            val key = varint()
            val number = (key ushr 3).toInt()
            when ((key and 7).toInt()) {
                0 -> visit(number, varint(), null)
                1 -> at += 8
                2 -> {
                    val size = varint()
                    require(size in 0..(to - at).toLong())
                    visit(number, 0, Slice(source, at, at + size.toInt()))
                    at += size.toInt()
                }
                5 -> at += 4
                else -> throw IllegalArgumentException("wire type")
            }
        }
    }
}
