package baby.freedom.mobile.browser

import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream

/** Only a root name explicitly entered by the user. Never treat a bare word as HNS. */
internal object HnsDnsLink {
    fun allowed(privateTab: Boolean, tor: Boolean, externalIpfs: Boolean) =
        !privateTab && !tor && !externalIpfs

    private val label = Regex("[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?")

    // Special-use, local-network and Freedom names. The desktop browser refuses the same ones.
    private val reserved = setOf(
        "alt", "arpa", "example", "invalid", "localhost", "local", "onion", "test",
        "corp", "home", "mail", "internal", "intranet", "lan", "localdomain", "private", "i2p",
        "eth", "box", "wei", "gwei", "tez", "ens", "wns", "gns",
        "freedom", "hns", "bzz", "ipfs", "ipns", "rad", "web3",
    )

    // `hns: what is it` stays a search.
    private val address = Regex("""\s*hns:(?!\s+[^\s/\\]).*""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))

    fun claims(text: String) = address.matches(text)

    fun root(text: String): String? {
        val value = text.trim()
        if (value.any { it.code !in 33..126 } || !value.startsWith("hns://", ignoreCase = true)) return null
        return value.substring(6).removeSuffix("/").lowercase().takeIf { label.matches(it) && it !in reserved }
    }

    // Lowercase base32 CIDv1, raw or dag-pb, sha2-256 with exactly 32 digest bytes.
    // The first two bits after the prefix and the final two padding bits must be zero.
    private val cid = Regex("baf(?:krei|ybei)[a-h][a-z2-7]{50}[aeimquy4]")

    data class Reply(val links: List<String>, val expiresMs: Long)
    data class Answer(val content: String, val expiresMs: Long)
    enum class Problem { UNAVAILABLE, REFUSED, INVALID, UNCONFIRMED, MISSING, UNSUPPORTED, CONFLICT, EXPIRED }
    class Failure(val problem: Problem) : Exception()

    /** Both owners must give conclusive replies. A failed query is never an empty RRset. */
    suspend fun resolve(
        name: String,
        clock: () -> Long,
        lookup: suspend (String) -> Reply,
    ): Answer {
        require(label.matches(name))
        val prefix = lookup("_dnslink.$name")
        val apex = lookup(name)
        val links = (prefix.links + apex.links).filter { it.startsWith("dnslink=") }
        if (links.isEmpty()) throw Failure(Problem.MISSING)
        // A name can link to other networks too. The DNSLink spec has clients ignore those.
        val targets = links.filter { it.startsWith("dnslink=/ipfs/") }.distinct()
        if (targets.size > 1) throw Failure(Problem.CONFLICT)
        val id = targets.singleOrNull().orEmpty().removePrefix("dnslink=/ipfs/")
        if (!cid.matches(id) || VirtualOrigin.normalizeCid(id) != id) throw Failure(Problem.UNSUPPORTED)
        val expiry = minOf(prefix.expiresMs, apex.expiresMs)
        if (clock() >= expiry) throw Failure(Problem.EXPIRED)
        return Answer(id, expiry)
    }

    /** RFC 8484 GET with a zero ID. Request AD, without requesting DNSSEC records. */
    fun query(owner: String): ByteArray {
        require(label.matches(owner.removePrefix("_dnslink.")))
        val bytes = ByteArrayOutputStream()
        with(DataOutputStream(bytes)) {
            writeShort(0)
            writeShort(0x0120)
            writeShort(1)
            repeat(3) { writeShort(0) }
            owner.split('.').forEach {
                writeByte(it.length)
                writeBytes(it)
            }
            writeByte(0)
            writeShort(16) // TXT
            writeShort(1) // IN
        }
        return bytes.toByteArray()
    }

    /** AD reflects the chosen resolver's assertion. This client does not verify the name. */
    fun parse(owner: String, wire: ByteArray, startMs: Long, ageSeconds: Long): Reply {
        if (wire.size !in 12..MAX_BYTES || ageSeconds !in 0..Int.MAX_VALUE.toLong()) throw Failure(Problem.INVALID)
        val input = DataInputStream(wire.inputStream())
        fun word() = input.readUnsignedShort()
        fun checkWire(ok: Boolean) {
            if (!ok) throw Failure(Problem.INVALID)
        }
        fun bytes(n: Int): ByteArray {
            checkWire(n <= input.available())
            return ByteArray(n).also { input.readFully(it) }
        }
        try {
            checkWire(word() == 0)
            val flags = word()
            checkWire(flags and 0xfa50 == 0x8000 && word() == 1)
            val count = word()
            val authority = word()
            val additional = word()
            val question = query(owner).drop(12).toByteArray()
            checkWire(bytes(question.size).contentEquals(question))
            val status = flags and 15
            if (status == 5) throw Failure(Problem.REFUSED)
            if (status != 0 && status != 3) throw Failure(Problem.UNAVAILABLE)
            if (flags and 0x20 == 0) throw Failure(Problem.UNCONFIRMED)
            checkWire(status == 0 || count == 0)
            val result = mutableListOf<String>()
            var lifetime = 300L
            fun limit(ttl: Int) {
                checkWire(ttl >= 0)
                val remaining = ttl.toLong() - ageSeconds
                if (remaining <= 0) throw Failure(Problem.EXPIRED)
                lifetime = minOf(lifetime, remaining)
            }
            // Map each known wire boundary to its matching suffix in the question.
            // A pointer may follow literal labels. Never follow a pointer or accept an alias.
            val suffixes = mutableMapOf<Int, Int>()
            var index = 0
            while (true) {
                suffixes[12 + index] = index
                val length = question[index].toInt()
                if (length == 0) break
                index += 1 + length
            }
            repeat(count) {
                var expected = 0
                while (true) {
                    val offset = wire.size - input.available()
                    val length = input.readUnsignedByte()
                    if (length >= 192) {
                        val target = ((length and 63) shl 8) or input.readUnsignedByte()
                        checkWire(suffixes[target] == expected)
                        suffixes[offset] = expected
                        break
                    }
                    checkWire(length == question[expected].toInt())
                    suffixes[offset] = expected
                    if (length == 0) break
                    expected++
                    repeat(length) { checkWire(input.readByte() == question[expected++]) }
                }
                val type = word()
                // DNSLink can be delegated with an alias. Freedom does not follow one yet.
                if (type == 5) throw Failure(Problem.UNSUPPORTED)
                checkWire(type == 16 && word() == 1)
                // The shortest lifetime applies to the entire TXT set, including non-links.
                limit(input.readInt())
                val data = DataInputStream(bytes(word()).inputStream())
                checkWire(data.available() > 0)
                val text = buildString {
                    while (data.available() != 0) {
                        val part = ByteArray(data.readUnsignedByte())
                        data.readFully(part)
                        append(part.toString(Charsets.US_ASCII))
                    }
                }
                if (text.startsWith("dnslink=")) result += text
            }
            // Only skip encoded names. Never dereference authority or additional data.
            fun DataInputStream.skipName() {
                while (true) {
                    val length = readUnsignedByte()
                    if (length == 0) return
                    if (length >= 192) {
                        readUnsignedByte()
                        return
                    }
                    checkWire(length <= 63 && skipBytes(length) == length)
                }
            }
            var denial = false
            repeat(authority + additional) { index ->
                input.skipName()
                val type = word()
                val klass = word()
                val ttl = input.readInt()
                if (type == 41) checkWire(ttl ushr 24 == 0)
                val data = bytes(word())
                if (count == 0 && index < authority && type == 6) {
                    // RFC 2308. The absence of a competing link can expire before the link.
                    checkWire(!denial && klass == 1)
                    denial = true
                    val soa = DataInputStream(data.inputStream())
                    soa.skipName()
                    soa.skipName()
                    checkWire(soa.available() == 20)
                    repeat(4) { soa.readInt() }
                    limit(minOf(ttl, soa.readInt()))
                }
            }
            checkWire(input.available() == 0)
            if (count == 0 && !denial) throw Failure(Problem.UNCONFIRMED)
            return Reply(result, startMs + lifetime * 1000L)
        } catch (_: java.io.EOFException) {
            throw Failure(Problem.INVALID)
        }
    }

    const val MAX_BYTES = 8192
}
