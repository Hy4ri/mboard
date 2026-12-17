package com.m57.mboard

import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.io.File
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.nio.file.StandardOpenOption
import java.util.Locale

/**
 * Experimental tied-embedding feed-forward language scorer. It cannot create candidates.
 *
 * Two on-disk formats are supported:
 * - `MRK1` (0x4d524b31): the original 2-word tied-embedding model, kept for compatibility.
 * - `MRK2` (0x4d524b32): the Task 7 sentence-stream models (4-word Residual FFN or 8-token Causal
 *   GRU with a hashed subword encoder). All tensors are int8/float blocks at 64-byte alignment so
 *   [readMapped] can score straight out of a read-only [java.nio.MappedByteBuffer] without copying
 *   multi-megabyte matrices onto the heap.
 */
internal class NeuralReranker private constructor(
    private val impl: Impl,
) {
    /** One immutable projection per lookup. Softmax cancels when comparing the same candidate pool. */
    fun scorer(context: List<String>): (String) -> Double? = impl.scorer(context)

    /** First [limit] vocabulary words, for latency probes. */
    fun sampleCandidates(limit: Int): List<String> = impl.sampleCandidates(limit)

    private interface Impl {
        fun scorer(context: List<String>): (String) -> Double?

        fun sampleCandidates(limit: Int): List<String>
    }

    private class V1(
        private val vocabulary: Map<String, Int>,
        private val dim: Int,
        private val hidden: Int,
        private val embedding: ByteArray,
        private val inputWeights: ByteArray,
        private val outputWeights: ByteArray,
        private val embeddingScale: Float,
        private val inputScale: Float,
        private val outputScale: Float,
        private val hiddenBias: FloatArray,
        private val outputBias: FloatArray,
        private val wordBias: ByteArray,
        private val biasScale: Float,
    ) : Impl {
        override fun scorer(context: List<String>): (String) -> Double? {
            val last = context.lastOrNull()?.let { vocabulary[key(it)] ?: 0 } ?: 1
            val previous = if (context.isEmpty()) 2 else context.dropLast(1).lastOrNull()?.let { vocabulary[key(it)] ?: 0 } ?: 1
            val x = FloatArray(dim * 2)
            for (j in 0 until dim) {
                x[j] = embedding[previous * dim + j] * embeddingScale
                x[dim + j] = embedding[last * dim + j] * embeddingScale
            }
            val h = FloatArray(hidden)
            for (i in 0 until hidden) {
                var sum = hiddenBias[i]
                for (j in x.indices) sum += inputWeights[i * x.size + j] * inputScale * x[j]
                h[i] = maxOf(0f, sum)
            }
            val output = FloatArray(dim)
            for (i in 0 until dim) {
                var sum = outputBias[i]
                for (j in h.indices) sum += outputWeights[i * hidden + j] * outputScale * h[j]
                output[i] = sum
            }
            return { word ->
                val index = vocabulary[key(word)]
                // Unknown candidates retain their original score. Never prefer the shared UNK logit.
                if (index == null) {
                    null
                } else {
                    var score = wordBias[index] * biasScale
                    for (j in 0 until dim) score += embedding[index * dim + j] * embeddingScale * output[j]
                    score.toDouble()
                }
            }
        }

        override fun sampleCandidates(limit: Int): List<String> {
            val out = ArrayList<String>(minOf(limit, vocabulary.size))
            for ((word, index) in vocabulary.entries.sortedBy { it.value }) {
                if (out.size >= limit) break
                if (index >= FIRST) out.add(word)
            }
            return out
        }
    }

    /** Compact vocabulary index built straight from mmap bytes with zero String allocation. */
    private class VocabIndex(
        private val buffer: ByteBuffer,
        private val offsets: IntArray,
        private val lengths: IntArray,
        private val bucketHeads: IntArray,
        private val bucketMask: Int,
        private val next: IntArray,
    ) {
        val size: Int get() = offsets.size

        fun indexOf(normalized: String): Int? {
            if (normalized.isEmpty()) return null
            val bytes = normalized.toByteArray(Charsets.UTF_8)
            val len = bytes.size
            var h = -0x7ee3623b
            for (b in bytes) h = (h xor (b.toInt() and 0xff)) * 0x01000193
            var i = bucketHeads[h and bucketMask]
            while (i >= 0) {
                if (lengths[i] == len) {
                    val off = offsets[i]
                    var k = 0
                    while (k < len && buffer.get(off + k) == bytes[k]) k++
                    if (k == len) return i + FIRST
                }
                i = next[i]
            }
            return null
        }

        fun wordAt(index: Int): String {
            val off = offsets[index]
            val len = lengths[index]
            val bytes = ByteArray(len)
            for (k in 0 until len) bytes[k] = buffer.get(off + k)
            return String(bytes, Charsets.UTF_8)
        }
    }

    private abstract class V2Base(
        protected val buffer: ByteBuffer,
        protected val vocabSize: Int,
        protected val subwordBuckets: Int,
        protected val dim: Int,
        protected val hidden: Int,
        protected val vocabulary: VocabIndex,
        private val scalesOffset: Int,
        private val embeddingOffset: Int,
        private val biasOffset: Int,
    ) : Impl {
        protected fun lookup(
            id: Int,
            subs: IntArray?,
            dst: FloatArray,
            offset: Int,
        ) {
            if (id != UNK || subs == null || subs.isEmpty()) {
                val scale = buffer.getFloat(scalesOffset + id * 4)
                val base = embeddingOffset + id * dim
                for (j in 0 until dim) dst[offset + j] = buffer.get(base + j) * scale
                return
            }
            java.util.Arrays.fill(dst, offset, offset + dim, 0f)
            val inv = 1f / subs.size
            for (bucket in subs) {
                val row = vocabSize + bucket
                val scale = buffer.getFloat(scalesOffset + row * 4) * inv
                val base = embeddingOffset + row * dim
                for (j in 0 until dim) dst[offset + j] += buffer.get(base + j) * scale
            }
        }

        protected fun logit(
            index: Int,
            output: FloatArray,
        ): Double {
            val scale = buffer.getFloat(scalesOffset + index * 4)
            val base = embeddingOffset + index * dim
            var acc = 0f
            for (j in 0 until dim) acc += buffer.get(base + j) * output[j]
            return (buffer.getFloat(biasOffset + index * 4) + acc * scale).toDouble()
        }

        protected fun candidate(
            word: String,
            output: FloatArray,
        ): Double? {
            val index = vocabulary.indexOf(key(word)) ?: return null
            return logit(index, output)
        }

        protected fun resolve(word: String): Pair<Int, IntArray?> {
            val normalized = key(word)
            val id = vocabulary.indexOf(normalized)
            return if (id != null) id to null else UNK to subwordHashes(normalized, subwordBuckets)
        }

        override fun sampleCandidates(limit: Int): List<String> {
            val count = minOf(limit, vocabulary.size)
            val out = ArrayList<String>(count)
            for (i in 0 until count) out.add(vocabulary.wordAt(i))
            return out
        }
    }

    private class V2Ffn(
        buffer: ByteBuffer,
        vocabSize: Int,
        subwordBuckets: Int,
        dim: Int,
        hidden: Int,
        vocabulary: VocabIndex,
        scalesOffset: Int,
        embeddingOffset: Int,
        biasOffset: Int,
        private val contextLength: Int,
        private val w1Scale: Float,
        private val w1Offset: Int,
        private val b1Offset: Int,
        private val wResScale: Float,
        private val wResOffset: Int,
        private val bResOffset: Int,
        private val wOutScale: Float,
        private val wOutOffset: Int,
        private val bOutOffset: Int,
    ) : V2Base(buffer, vocabSize, subwordBuckets, dim, hidden, vocabulary, scalesOffset, embeddingOffset, biasOffset) {
        override fun scorer(context: List<String>): (String) -> Double? {
            val inDim = contextLength * dim
            val x = FloatArray(inDim)
            val count = minOf(context.size, contextLength)
            val base = context.size - count
            for (c in 0 until contextLength) {
                val slot = c - (contextLength - count)
                if (slot >= 0) {
                    val (id, subs) = resolve(context[base + slot])
                    lookup(id, subs, x, c * dim)
                } else {
                    lookup(if (c == contextLength - count - 1) BOS else PAD, null, x, c * dim)
                }
            }
            val h1 = FloatArray(hidden)
            for (i in 0 until hidden) {
                var acc = 0f
                val row = w1Offset + i * inDim
                for (j in 0 until inDim) acc += buffer.get(row + j) * x[j]
                val sum = buffer.getFloat(b1Offset + i * 4) + acc * w1Scale
                h1[i] = if (sum > 0f) sum else 0f
            }
            val h2 = FloatArray(hidden)
            for (i in 0 until hidden) {
                var acc = 0f
                val row = wResOffset + i * hidden
                for (j in 0 until hidden) acc += buffer.get(row + j) * h1[j]
                val sum = h1[i] + buffer.getFloat(bResOffset + i * 4) + acc * wResScale
                h2[i] = if (sum > 0f) sum else 0f
            }
            val output = FloatArray(dim)
            for (i in 0 until dim) {
                var acc = 0f
                val row = wOutOffset + i * hidden
                for (j in 0 until hidden) acc += buffer.get(row + j) * h2[j]
                output[i] = buffer.getFloat(bOutOffset + i * 4) + acc * wOutScale
            }
            return { word -> candidate(word, output) }
        }
    }

    private class V2Gru(
        buffer: ByteBuffer,
        vocabSize: Int,
        subwordBuckets: Int,
        dim: Int,
        hidden: Int,
        vocabulary: VocabIndex,
        scalesOffset: Int,
        embeddingOffset: Int,
        biasOffset: Int,
        private val contextLength: Int,
        private val wzxScale: Float,
        private val wzxOffset: Int,
        private val wzhScale: Float,
        private val wzhOffset: Int,
        private val bzOffset: Int,
        private val wrxScale: Float,
        private val wrxOffset: Int,
        private val wrhScale: Float,
        private val wrhOffset: Int,
        private val brOffset: Int,
        private val wnxScale: Float,
        private val wnxOffset: Int,
        private val wnhScale: Float,
        private val wnhOffset: Int,
        private val bnOffset: Int,
        private val wOutScale: Float,
        private val wOutOffset: Int,
        private val bOutOffset: Int,
    ) : V2Base(buffer, vocabSize, subwordBuckets, dim, hidden, vocabulary, scalesOffset, embeddingOffset, biasOffset) {
        override fun scorer(context: List<String>): (String) -> Double? {
            val h = FloatArray(hidden)
            val hNext = FloatArray(hidden)
            val z = FloatArray(hidden)
            val r = FloatArray(hidden)
            val x = FloatArray(dim)
            val count = minOf(context.size, contextLength)
            val base = context.size - count
            for (step in 0..count) {
                if (step == 0) {
                    lookup(BOS, null, x, 0)
                } else {
                    val (id, subs) = resolve(context[base + step - 1])
                    lookup(id, subs, x, 0)
                }
                for (i in 0 until hidden) {
                    var azx = 0f
                    var arx = 0f
                    var azh = 0f
                    var arh = 0f
                    val rx = i * dim
                    val rh = i * hidden
                    for (j in 0 until dim) {
                        val xj = x[j]
                        azx += buffer.get(wzxOffset + rx + j) * xj
                        arx += buffer.get(wrxOffset + rx + j) * xj
                    }
                    for (j in 0 until hidden) {
                        val hj = h[j]
                        azh += buffer.get(wzhOffset + rh + j) * hj
                        arh += buffer.get(wrhOffset + rh + j) * hj
                    }
                    z[i] = sigmoid(buffer.getFloat(bzOffset + i * 4) + azx * wzxScale + azh * wzhScale)
                    r[i] = sigmoid(buffer.getFloat(brOffset + i * 4) + arx * wrxScale + arh * wrhScale)
                }
                for (i in 0 until hidden) {
                    var anx = 0f
                    var anh = 0f
                    val rx = i * dim
                    val rh = i * hidden
                    for (j in 0 until dim) anx += buffer.get(wnxOffset + rx + j) * x[j]
                    for (j in 0 until hidden) anh += buffer.get(wnhOffset + rh + j) * (r[j] * h[j])
                    val nv = tanh(buffer.getFloat(bnOffset + i * 4) + anx * wnxScale + anh * wnhScale)
                    hNext[i] = (1f - z[i]) * nv + z[i] * h[i]
                }
                System.arraycopy(hNext, 0, h, 0, hidden)
            }
            val output = FloatArray(dim)
            for (i in 0 until dim) {
                var acc = 0f
                val row = wOutOffset + i * hidden
                for (j in 0 until hidden) acc += buffer.get(row + j) * h[j]
                output[i] = buffer.getFloat(bOutOffset + i * 4) + acc * wOutScale
            }
            return { word -> candidate(word, output) }
        }
    }

    companion object {
        private const val MAGIC_V1 = 0x4d524b31
        private const val MAGIC_V2 = 0x4d524b32
        private const val VERSION_V2 = 2
        private const val ARCH_FFN = 1
        private const val ARCH_GRU = 2
        private const val UNK = 0
        private const val BOS = 1
        private const val PAD = 2
        private const val FIRST = 3
        private const val ALIGN = 64
        private const val SUBWORD_HASHES = 24

        // Shared by the app and desktop bench. Properties are diagnostic kill switches and stage weights.
        val enabled: Boolean get() = (System.getProperty("mboard.neural") ?: "true").toBoolean()
        val weight: Double get() = (System.getProperty("mboard.neural.weight") ?: "0.18").toDouble().coerceIn(0.0, 1.0)
        val predictWeight: Double
            get() =
                (System.getProperty("mboard.neural.predictWeight") ?: System.getProperty("mboard.neural.weight") ?: "0.18")
                    .toDouble()
                    .coerceIn(0.0, 1.0)
        val completeWeight: Double
            get() =
                (System.getProperty("mboard.neural.completeWeight") ?: System.getProperty("mboard.neural.weight") ?: "0.25")
                    .toDouble()
                    .coerceIn(0.0, 1.0)
        val correctionWeight: Double
            get() =
                (System.getProperty("mboard.neural.correctionWeight") ?: System.getProperty("mboard.neural.weight") ?: "0.15")
                    .toDouble()
                    .coerceIn(0.0, 1.0)

        private fun key(word: String): String =
            word.lowercase(Locale.ROOT).filterNot {
                it in '\u064B'..'\u065F' || it == '\u0670' || it == '\u0640' || it == '\'' || it == '\u2019'
            }

        private fun alignUp(n: Int): Int {
            val rem = n % ALIGN
            return if (rem == 0) n else n + (ALIGN - rem)
        }

        private fun sigmoid(x: Float): Float =
            when {
                x > 12f -> 1f
                x < -12f -> 0f
                else -> (1.0 / (1.0 + Math.exp(-x.toDouble()))).toFloat()
            }

        private fun tanh(x: Float): Float =
            when {
                x > 8f -> 1f
                x < -8f -> -1f
                else -> Math.tanh(x.toDouble()).toFloat()
            }

        /** Deterministic FNV-1a subword buckets, byte-identical to `TrainLM.subwordHashes`. */
        private fun subwordHashes(
            word: String,
            buckets: Int,
        ): IntArray {
            if (buckets <= 0 || word.isEmpty()) return IntArray(0)
            val n = word.length
            val out = IntArray(SUBWORD_HASHES)
            var count = 0
            val len = n + 2
            var i = 0
            while (i + 3 <= len && count < SUBWORD_HASHES) {
                var h = -0x7ee3623b // 0x811c9dc5
                for (k in 0 until 3) {
                    val idx = i + k
                    val c =
                        when {
                            idx == 0 -> '^'.code
                            idx == len - 1 -> '$'.code
                            else -> word[idx - 1].code
                        }
                    h = h xor (c and 0xff)
                    h *= 0x01000193
                    if (c > 0xff) {
                        h = h xor ((c ushr 8) and 0xff)
                        h *= 0x01000193
                    }
                }
                out[count++] = (h and 0x7fffffff) % buckets
                i++
            }
            if (n >= 3 && count + 2 <= SUBWORD_HASHES) {
                var hp = -0x7ee3623b
                hp = (hp xor 'P'.code) * 0x01000193
                hp = (hp xor word[0].code) * 0x01000193
                hp = (hp xor word[1].code) * 0x01000193
                out[count++] = (hp and 0x7fffffff) % buckets

                var hs = -0x7ee3623b
                hs = (hs xor 'S'.code) * 0x01000193
                hs = (hs xor word[n - 2].code) * 0x01000193
                hs = (hs xor word[n - 1].code) * 0x01000193
                out[count++] = (hs and 0x7fffffff) % buckets
            }
            return out.copyOf(count)
        }

        /** Reads either format from a stream. MRK1 is copied; MRK2 is wrapped in a heap buffer. */
        fun read(stream: InputStream): NeuralReranker {
            val data = stream.readBytes()
            return read(ByteBuffer.wrap(data))
        }

        /** Reads either format from a buffer without copying tensor blocks. */
        fun read(buffer: ByteBuffer): NeuralReranker {
            val b = buffer.duplicate().order(ByteOrder.BIG_ENDIAN)
            require(b.capacity() >= 4) { "Truncated reranker" }
            return when (b.getInt(0)) {
                MAGIC_V1 -> readV1(DataInputStream(ByteArrayInputStream(copyBytes(b))))
                MAGIC_V2 -> readV2(b)
                else -> throw IllegalArgumentException("Unsupported reranker format")
            }
        }

        /** Zero-copy read-only mapping; the mapping stays valid after the channel closes. */
        fun readMapped(
            channel: FileChannel,
            offset: Long,
            length: Long,
        ): NeuralReranker = read(channel.map(FileChannel.MapMode.READ_ONLY, offset, length))

        /** Zero-copy read-only mapping of a standalone file. */
        fun readMapped(file: File): NeuralReranker =
            FileChannel.open(file.toPath(), StandardOpenOption.READ).use { channel ->
                readMapped(channel, 0L, channel.size())
            }

        private fun copyBytes(buffer: ByteBuffer): ByteArray {
            val copy = buffer.duplicate()
            copy.position(0)
            return ByteArray(copy.remaining()).also { copy.get(it) }
        }

        private fun readV1(input: DataInputStream): NeuralReranker =
            input.use { stream ->
                require(stream.readInt() == MAGIC_V1) { "Unsupported reranker format" }
                val size = stream.readInt()
                val dim = stream.readInt()
                val hidden = stream.readInt()
                require(size in 3..20000 && dim in 1..128 && hidden in 1..256)
                require(stream.readInt() == size - 3)
                val vocabulary = HashMap<String, Int>(size)
                repeat(size - 3) { vocabulary[stream.readUTF()] = it + 3 }
                val embeddingScale = stream.readFloat()
                val embedding = ByteArray(size * dim).also(stream::readFully)
                val inputScale = stream.readFloat()
                val inputWeights = ByteArray(hidden * 2 * dim).also(stream::readFully)
                val outputScale = stream.readFloat()
                val outputWeights = ByteArray(dim * hidden).also(stream::readFully)
                val hiddenBias = FloatArray(hidden) { stream.readFloat() }
                val outputBias = FloatArray(dim) { stream.readFloat() }
                val biasScale = stream.readFloat()
                val wordBias = ByteArray(size).also(stream::readFully)
                require(stream.read() == -1)
                NeuralReranker(
                    V1(
                        vocabulary,
                        dim,
                        hidden,
                        embedding,
                        inputWeights,
                        outputWeights,
                        embeddingScale,
                        inputScale,
                        outputScale,
                        hiddenBias,
                        outputBias,
                        wordBias,
                        biasScale,
                    ),
                )
            }

        private fun readV2(buffer: ByteBuffer): NeuralReranker {
            val b = buffer.duplicate().order(ByteOrder.BIG_ENDIAN)
            require(b.getInt(4) == VERSION_V2) { "Unsupported reranker version" }
            val arch = b.getInt(8)
            val contextLength = b.getInt(12)
            val vocabSize = b.getInt(16)
            val subwords = b.getInt(20)
            val dim = b.getInt(24)
            val hidden = b.getInt(28)
            val layers = b.getInt(32)
            val vocabOffset = b.getInt(36)
            val vocabLength = b.getInt(40)
            val weightsOffset = b.getInt(44)
            val weightsLength = b.getInt(48)
            require(arch == ARCH_FFN || arch == ARCH_GRU) { "Unsupported architecture" }
            require(contextLength in 1..16 && vocabSize in 4..200_000 && subwords in 0..65_536)
            require(dim in 1..512 && hidden in 1..1024)
            require(layers == 1)
            require(vocabOffset >= ALIGN && vocabLength >= 0)
            require(vocabOffset.toLong() + vocabLength <= b.capacity()) { "Truncated reranker vocabulary" }
            require(weightsOffset >= vocabOffset && weightsLength >= 0)
            require(weightsOffset.toLong() + weightsLength <= b.capacity()) { "Truncated reranker weights" }

            val wordCount = vocabSize - FIRST
            val offsets = IntArray(wordCount)
            val lengths = IntArray(wordCount)
            val next = IntArray(wordCount)
            var tableSize = 1
            while (tableSize < wordCount * 2) tableSize = tableSize shl 1
            val bucketHeads = IntArray(tableSize) { -1 }
            val bucketMask = tableSize - 1
            var cursor = vocabOffset
            val end = vocabOffset + vocabLength
            var index = FIRST
            while (cursor + 2 <= end && index < vocabSize) {
                val length = b.getShort(cursor).toInt() and 0xffff
                cursor += 2
                require(cursor + length <= end) { "Truncated reranker vocabulary" }
                val i = index - FIRST
                offsets[i] = cursor
                lengths[i] = length
                var h = -0x7ee3623b
                for (k in 0 until length) h = (h xor (b.get(cursor + k).toInt() and 0xff)) * 0x01000193
                val bucket = h and bucketMask
                next[i] = bucketHeads[bucket]
                bucketHeads[bucket] = i
                cursor += length
                index++
            }
            require(index == vocabSize) { "Truncated reranker vocabulary" }
            val vocabulary = VocabIndex(b, offsets, lengths, bucketHeads, bucketMask, next)

            val rows = vocabSize + subwords
            var position = weightsOffset
            val scalesOffset = position
            position += alignUp(rows * 4)
            val embeddingOffset = position
            position += alignUp(rows * dim)
            val biasOffset = position
            position += alignUp(vocabSize * 4)

            if (arch == ARCH_FFN) {
                val inDim = contextLength * dim
                val w1Scale = b.getFloat(position)
                position += alignUp(4)
                val w1Offset = position
                position += alignUp(hidden * inDim)
                val b1Offset = position
                position += alignUp(hidden * 4)
                val wResScale = b.getFloat(position)
                position += alignUp(4)
                val wResOffset = position
                position += alignUp(hidden * hidden)
                val bResOffset = position
                position += alignUp(hidden * 4)
                val wOutScale = b.getFloat(position)
                position += alignUp(4)
                val wOutOffset = position
                position += alignUp(dim * hidden)
                val bOutOffset = position
                position += alignUp(dim * 4)
                require(position <= weightsOffset + weightsLength) { "Truncated reranker tensors" }
                return NeuralReranker(
                    V2Ffn(
                        b,
                        vocabSize,
                        subwords,
                        dim,
                        hidden,
                        vocabulary,
                        scalesOffset,
                        embeddingOffset,
                        biasOffset,
                        contextLength,
                        w1Scale,
                        w1Offset,
                        b1Offset,
                        wResScale,
                        wResOffset,
                        bResOffset,
                        wOutScale,
                        wOutOffset,
                        bOutOffset,
                    ),
                )
            }

            val wzxScale = b.getFloat(position)
            position += alignUp(4)
            val wzxOffset = position
            position += alignUp(hidden * dim)
            val wzhScale = b.getFloat(position)
            position += alignUp(4)
            val wzhOffset = position
            position += alignUp(hidden * hidden)
            val bzOffset = position
            position += alignUp(hidden * 4)

            val wrxScale = b.getFloat(position)
            position += alignUp(4)
            val wrxOffset = position
            position += alignUp(hidden * dim)
            val wrhScale = b.getFloat(position)
            position += alignUp(4)
            val wrhOffset = position
            position += alignUp(hidden * hidden)
            val brOffset = position
            position += alignUp(hidden * 4)

            val wnxScale = b.getFloat(position)
            position += alignUp(4)
            val wnxOffset = position
            position += alignUp(hidden * dim)
            val wnhScale = b.getFloat(position)
            position += alignUp(4)
            val wnhOffset = position
            position += alignUp(hidden * hidden)
            val bnOffset = position
            position += alignUp(hidden * 4)

            val wOutScale = b.getFloat(position)
            position += alignUp(4)
            val wOutOffset = position
            position += alignUp(dim * hidden)
            val bOutOffset = position
            position += alignUp(dim * 4)
            require(position <= weightsOffset + weightsLength) { "Truncated reranker tensors" }
            return NeuralReranker(
                V2Gru(
                    b,
                    vocabSize,
                    subwords,
                    dim,
                    hidden,
                    vocabulary,
                    scalesOffset,
                    embeddingOffset,
                    biasOffset,
                    contextLength,
                    wzxScale,
                    wzxOffset,
                    wzhScale,
                    wzhOffset,
                    bzOffset,
                    wrxScale,
                    wrxOffset,
                    wrhScale,
                    wrhOffset,
                    brOffset,
                    wnxScale,
                    wnxOffset,
                    wnhScale,
                    wnhOffset,
                    bnOffset,
                    wOutScale,
                    wOutOffset,
                    bOutOffset,
                ),
            )
        }
    }
}
