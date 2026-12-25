@file:Suppress("MagicNumber") // File structure constants.

package dev.nucleusframework.document.internal

import dev.nucleusframework.document.DocumentOutput
import dev.nucleusframework.document.PdfSignature
import dev.nucleusframework.document.PdfSigner
import dev.nucleusframework.document.internal.crypto.StandardSecurity

/**
 * The file being written: object numbers, offsets, and the output they go to as soon as they are
 * complete. Plain objects are gathered in compressed object streams, streams go out on their own;
 * nothing but the offsets stays in memory.
 */
internal class PdfFile(
    private val output: DocumentOutput,
    private val security: StandardSecurity? = null,
    private val signer: PdfSigner? = null,
) {
    // After the header, which goes out with the first object
    private var position = HEADER.size.toLong()
    private var isStarted = false

    // Per object number: the file offset, or -(the object stream's number) and the index within it
    private var places = LongArray(64)
    private var indices = IntArray(64)
    private var objectCount = 1

    private val packed = Bytes(1 shl 14)
    private val packedHeads = ArrayList<Pair<Int, Int>>()

    // Two FNV-1a hashes of all that was written: the file's identifier, the same for the same file
    private var hashA = -0x340d631b7bdddcdbL
    private var hashB = 0x6c62272e07bb0142L

    fun newId(): Int {
        if (objectCount == places.size) {
            places = places.copyOf(objectCount * 2)
            indices = indices.copyOf(objectCount * 2)
        }
        return objectCount++
    }

    /** Writes object [id], anything but a stream. */
    fun put(
        id: Int,
        body: Bytes,
    ) {
        check(places[id] == 0L) { "Object $id is written twice" }
        packedHeads += id to packed.size
        places[id] = -1 // Taken; its object stream has no number yet
        packed.bytes(body).byte('\n'.code)
        if (packedHeads.size == PACK_COUNT || packed.size > PACK_BYTES) flushPacked()
    }

    inline fun put(
        id: Int = newId(),
        build: Bytes.() -> Unit,
    ): Int {
        put(id, Bytes().apply(build))
        return id
    }

    /**
     * Writes stream [id]; [dictionary] adds entries to its dictionary, [data] is deflated unless
     * [filter] names it. No text string in [dictionary]: it would have to be encrypted on its own,
     * as those of plain objects are not, being in encrypted object streams.
     */
    fun stream(
        id: Int,
        data: ByteArray,
        size: Int = data.size,
        filter: String? = null,
        dictionary: Bytes.() -> Unit = {},
    ) {
        check(places[id] == 0L) { "Object $id is written twice" }
        places[id] = position
        writeStream(id, data, size, filter, security, dictionary)
    }

    private fun writeStream(
        id: Int,
        data: ByteArray,
        size: Int,
        filter: String?,
        security: StandardSecurity?,
        dictionary: Bytes.() -> Unit,
    ) {
        val deflated = if (filter == null) Zlib.compress(data, size) else null
        val sealed = security?.encrypt(deflated ?: data, deflated?.size ?: size)
        val content = sealed ?: deflated ?: data
        val length = sealed?.size ?: deflated?.size ?: size
        val head = Bytes().int(id).ascii(" 0 obj\n<<").apply(dictionary)
        if (filter != "") head.ascii("/Filter/").ascii(filter ?: "FlateDecode")
        head.ascii("/Length ").int(length).ascii(">>\nstream\n")
        write(head)
        write(content, length)
        write(Bytes().ascii("\nendstream\nendobj\n"))
    }

    /**
     * Writes the catalog. In an encrypted file it stands on its own, in the clear: Apple's readers
     * look at it before they can decrypt an object stream, and refuse the file otherwise. Its
     * strings then go through [secret].
     */
    fun putCatalog(
        id: Int,
        body: Bytes,
    ) {
        if (security == null) put(id, body) else putPlain(id, body)
    }

    private fun putPlain(
        id: Int,
        body: Bytes,
    ) {
        places[id] = position
        write(
            Bytes()
                .int(id)
                .ascii(" 0 obj\n")
                .bytes(body)
                .ascii("\nendobj\n"),
        )
    }

    /** Writes [text] as a string of an object that is in no object stream: encrypted by itself. */
    fun secret(
        out: Bytes,
        text: String,
    ) {
        if (security == null) {
            out.text(text)
            return
        }
        val plain = Bytes.textBytes(text)
        out.ascii("<")
        for (b in security.encrypt(plain, plain.size)) out.hex(b.toInt() and 0xFF)
        out.ascii(">")
    }

    val isEncrypted: Boolean get() = security != null

    private fun flushPacked() {
        if (packedHeads.isEmpty()) return
        val container = newId()
        val index = Bytes()
        packedHeads.forEachIndexed { i, (id, offset) ->
            places[id] = -container.toLong()
            indices[id] = i
            index
                .int(id)
                .space()
                .int(offset)
                .space()
        }
        val count = packedHeads.size
        val first = index.size
        index.bytes(packed)
        packedHeads.clear()
        packed.clear()
        stream(container, index.data, index.size) { ascii("/Type/ObjStm/N ").int(count).ascii("/First ").int(first) }
    }

    private var encryptionId = 0

    /** What follows the signature, held until it is known. */
    private var tail: Bytes? = null

    /** The cross-reference stream and the end of the file, signed when [signature] comes with its object number. */
    fun finish(
        root: Int,
        info: Int,
        signature: Pair<PdfSignature, Int>? = null,
    ) {
        flushPacked()
        // An object of its own, though the format does not ask for it: some readers do
        if (security != null) putPlain(newId().also { encryptionId = it }, security.dictionary)
        if (signature == null) return writeIndex(root, info)
        val (request, id) = signature
        val held = Bytes().also { tail = it }
        val start = position
        val places = writeSignature(request, id)
        writeIndex(root, info)
        tail = null
        sign(request, held, start, places)
    }

    /** Writes the signature's object, with room for what is not known yet; where that room is, in the file. */
    private fun writeSignature(
        request: PdfSignature,
        id: Int,
    ): Pair<Long, Long> {
        places[id] = position
        val out = Bytes().int(id).ascii(" 0 obj\n<</Type/Sig/Filter/Adobe.PPKLite/SubFilter/adbe.pkcs7.detached")
        for ((key, value) in listOf(
            "/Name" to request.name,
            "/Reason" to request.reason,
            "/Location" to request.location,
        )) {
            if (value != null) secret(out.ascii(key), value.wellFormed())
        }
        request.date?.let { secret(out.ascii("/M"), it.pdf) }
        val range = position + out.ascii("/ByteRange").size
        repeat(RANGE_SIZE) { out.space() }
        val contents = position + out.ascii("/Contents").size
        out.byte('<'.code)
        repeat(request.maxSize * 2) { out.byte('0'.code) }
        write(out.ascii(">>>\nendobj\n"))
        return range to contents
    }

    /** Everything is signed but the signature itself, between its brackets. */
    private fun sign(
        request: PdfSignature,
        held: Bytes,
        start: Long,
        places: Pair<Long, Long>,
    ) {
        val (range, contents) = places
        val after = contents + request.maxSize * 2 + 2
        val ranges =
            Bytes()
                .ascii("[0 ")
                .int(contents)
                .space()
                .int(after)
                .space()
                .int(position - after)
                .ascii("]")
        ranges.data.copyInto(held.data, (range - start).toInt(), 0, ranges.size)
        val gap = (contents - start).toInt()
        val rest = (after - start).toInt()
        request.signer.update(held.data, 0, gap)
        request.signer.update(held.data, rest, held.size - rest)
        val answer = request.signer.sign()
        check(answer.size <= request.maxSize) {
            "The signature takes ${answer.size} bytes, over the ${request.maxSize} of maxSize"
        }
        val hex = Bytes().also { for (b in answer) it.hex(b.toInt() and 0xFF) }
        hex.data.copyInto(held.data, gap + 1, 0, hex.size)
        output.write(held.data, 0, held.size)
    }

    private fun writeIndex(
        root: Int,
        info: Int,
    ) {
        val id = newId()
        places[id] = position
        val start = position
        val table = Bytes(objectCount * ROW)
        table.byte(0).zeros(OFFSET_BYTES).u16(65535)
        for (n in 1 until objectCount) {
            val place = places[n]
            when {
                place > 0 -> table.byte(1).offset(place).u16(0)
                place < 0 -> table.byte(2).offset(-place).u16(indices[n])
                // Reserved and never written: a reader sees null
                else -> table.byte(0).zeros(OFFSET_BYTES).u16(0)
            }
        }
        val identifier = Bytes()
        for (hash in longArrayOf(hashA, hashB)) {
            for (i in 7 downTo 0) {
                identifier.hex(
                    (hash ushr (8 * i)).toInt() and 0xFF,
                )
            }
        }
        val hex = identifier.toByteArray()
        // Readers need the index before they can decrypt
        writeStream(id, table.data, table.size, null, security = null) {
            ascii("/Type/XRef/Size ")
                .int(objectCount)
                .ascii("/W[1 ")
                .int(OFFSET_BYTES)
                .ascii(" 2]/Root ")
                .ref(root)
            ascii("/Info ").ref(info)
            if (security != null) ascii("/Encrypt ").ref(encryptionId)
            ascii("/ID[<")
                .bytes(hex)
                .ascii("><")
                .bytes(hex)
                .ascii(">]")
        }
        write(Bytes().ascii("startxref\n").int(start).ascii("\n%%EOF\n"))
    }

    private fun Bytes.offset(value: Long): Bytes {
        for (i in OFFSET_BYTES - 1 downTo 0) byte((value ushr (8 * i)).toInt())
        return this
    }

    private fun Bytes.zeros(count: Int): Bytes {
        repeat(count) { byte(0) }
        return this
    }

    private fun write(bytes: Bytes) = write(bytes.data, bytes.size)

    private fun write(
        data: ByteArray,
        size: Int,
    ) {
        if (!isStarted) {
            isStarted = true
            send(HEADER.toByteArray(), HEADER.size)
        }
        for (i in 0 until size) {
            val b = data[i].toLong() and 0xFF
            hashA = (hashA xor b) * FNV_PRIME
            hashB = (hashB xor b) * FNV_PRIME + 1
        }
        send(data, size)
        position += size
    }

    private fun send(
        data: ByteArray,
        size: Int,
    ) {
        tail?.let {
            it.bytes(data, 0, size)
            return
        }
        signer?.update(data, 0, size)
        output.write(data, 0, size)
    }

    private companion object {
        /** The comment's high bytes tell transfer programs the file is binary. */
        val HEADER =
            Bytes()
                .ascii("%PDF-1.7\n%")
                .byte(0xE2)
                .byte(0xE3)
                .byte(0xCF)
                .byte(0xD3)
                .byte('\n'.code)

        const val PACK_COUNT = 200

        /** Room for `[0 a b c]`, numbers of up to 14 digits. */
        const val RANGE_SIZE = 50
        const val PACK_BYTES = 1 shl 18
        const val OFFSET_BYTES = 6
        const val ROW = 1 + OFFSET_BYTES + 2
        const val FNV_PRIME = 0x100000001b3L
    }
}
