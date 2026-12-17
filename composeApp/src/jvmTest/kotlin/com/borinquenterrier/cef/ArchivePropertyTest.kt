package com.borinquenterrier.cef

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.property.Arb
import io.kotest.property.arbitrary.arbitrary
import io.kotest.property.arbitrary.boolean
import io.kotest.property.arbitrary.byte
import io.kotest.property.arbitrary.byteArray
import io.kotest.property.arbitrary.int
import io.kotest.property.arbitrary.list
import io.kotest.property.arbitrary.of
import io.kotest.property.checkAll
import java.io.ByteArrayOutputStream
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Properties of the hand-written [Inflate]/[ZipReader] pair that iOS relies on to open a DOCX.
 * java.util.zip is the independent oracle for valid input; for corrupt input the contract is "throw the documented
 * exception", never an index error or a hang.
 */
class ArchivePropertyTest : FunSpec({

    val config = PropertyTestSupport.config

    /** Mixes literal noise and repeats so stored, fixed and dynamic blocks and back-references all occur. */
    val payload: Arb<ByteArray> = arbitrary {
        val noise = Arb.byteArray(Arb.int(0..400), Arb.byte()).bind()
        val phrase = Arb.of("", "Essay due Monday. ", "<w:p><w:t>", "aaaa").bind().encodeToByteArray()
        val repeats = Arb.int(0..200).bind()
        noise + ByteArray(phrase.size * repeats) { phrase[it % phrase.size] } + noise
    }

    val level = Arb.of(
        Deflater.NO_COMPRESSION, Deflater.BEST_SPEED, Deflater.DEFAULT_COMPRESSION, Deflater.BEST_COMPRESSION
    )
    val strategy = Arb.of(Deflater.DEFAULT_STRATEGY, Deflater.FILTERED, Deflater.HUFFMAN_ONLY)

    fun deflate(input: ByteArray, level: Int, strategy: Int): ByteArray {
        val deflater = Deflater(level, true).apply { setStrategy(strategy); setInput(input); finish() }
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(4096)
        while (!deflater.finished()) out.write(buffer, 0, deflater.deflate(buffer))
        deflater.end()
        return out.toByteArray()
    }

    fun zip(entries: Map<String, ByteArray>): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zos ->
            entries.forEach { (name, bytes) -> zos.putNextEntry(ZipEntry(name)); zos.write(bytes); zos.closeEntry() }
        }
        return out.toByteArray()
    }

    /** Overwrites a few bytes and sometimes truncates: the shape of a damaged download. */
    fun damaged(source: Arb<ByteArray>): Arb<ByteArray> = arbitrary {
        val bytes = source.bind().copyOf()
        repeat(Arb.int(1..4).bind()) {
            if (bytes.isNotEmpty()) bytes[Arb.int(bytes.indices).bind()] = Arb.byte().bind()
        }
        if (Arb.boolean().bind()) bytes.copyOf(Arb.int(0..bytes.size).bind()) else bytes
    }

    test("inflate reverses java.util.zip deflate for any payload, level and strategy") {
        checkAll(config, payload, level, strategy) { bytes, l, s ->
            Inflate.inflate(deflate(bytes, l, s)).contentEquals(bytes) shouldBe true
        }
    }

    test("inflate of arbitrary bytes either succeeds or throws InflateException") {
        checkAll(config, Arb.byteArray(Arb.int(0..300), Arb.byte())) { bytes ->
            try { Inflate.inflate(bytes) } catch (_: Inflate.InflateException) { /* documented failure */ }
        }
    }

    test("inflate of a damaged stream either succeeds or throws InflateException") {
        val streams = arbitrary { deflate(payload.bind(), level.bind(), strategy.bind()) }
        checkAll(config, damaged(streams)) { bytes ->
            try { Inflate.inflate(bytes) } catch (_: Inflate.InflateException) { /* documented failure */ }
        }
    }

    test("readEntry returns each entry's exact bytes, and null for a missing name") {
        checkAll(config, Arb.list(payload, 1..4)) { payloads ->
            val entries = payloads.withIndex().associate { (i, bytes) -> "word/part$i.xml" to bytes }
            val archive = zip(entries)
            entries.forEach { (name, bytes) -> ZipReader.readEntry(archive, name)!!.contentEquals(bytes) shouldBe true }
            ZipReader.readEntry(archive, "word/missing.xml") shouldBe null
        }
    }

    test("readEntry of a damaged archive fails only with its documented exceptions") {
        val archives = arbitrary { zip(mapOf("a.xml" to payload.bind(), "word/document.xml" to payload.bind())) }
        checkAll(config, damaged(archives)) { bytes ->
            try {
                ZipReader.readEntry(bytes, "word/document.xml")
            } catch (_: ZipReader.ZipException) { /* documented failure */
            } catch (_: Inflate.InflateException) { /* documented failure */
            }
        }
    }
})
