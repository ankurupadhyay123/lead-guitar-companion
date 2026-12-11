package org.guitarcompanion

import java.io.DataInputStream
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

object WaveAudio {
    fun readExcerpt(source: InputStream): ShortArray {
        val input = DataInputStream(source)
        val header = ByteArray(44)
        input.readFully(header)
        val pcm = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
        require(String(header, 0, 4) == "RIFF" && String(header, 8, 8) == "WAVEfmt " &&
            pcm.getInt(16) == 16 && pcm.getShort(20).toInt() == 1 && pcm.getShort(22).toInt() == 1 &&
            pcm.getInt(24) == MelodyAnalysis.SAMPLE_RATE && pcm.getShort(34).toInt() == 16 &&
            String(header, 36, 4) == "data")
        val size = pcm.getInt(40)
        require(size in 0..2 * MelodyAnalysis.MAX_SECONDS * MelodyAnalysis.SAMPLE_RATE && size % 2 == 0)
        val data = ByteArray(size)
        input.readFully(data)
        val samples = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        return ShortArray(samples.remaining()).also { samples.get(it) }
    }

    fun write(destination: OutputStream, samples: ShortArray, count: Int, sampleRate: Int) {
        writeHeader(destination, count, sampleRate)
        val block = ByteBuffer.allocate(4096).order(ByteOrder.LITTLE_ENDIAN)
        for (index in 0 until count) {
            if (!block.hasRemaining()) {
                destination.write(block.array())
                block.clear()
            }
            block.putShort(samples[index])
        }
        destination.write(block.array(), 0, block.position())
    }

    internal fun writeHeader(destination: OutputStream, count: Int, sampleRate: Int) {
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        header.put("RIFF".toByteArray()).putInt(36 + count * 2)
        header.put("WAVEfmt ".toByteArray()).putInt(16)
        header.putShort(1).putShort(1).putInt(sampleRate).putInt(sampleRate * 2)
        header.putShort(2).putShort(16).put("data".toByteArray()).putInt(count * 2)
        destination.write(header.array())
    }
}
