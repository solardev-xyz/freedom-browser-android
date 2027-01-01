package baby.freedom.mobile.browser

import baby.freedom.mobile.browser.HnsDnsLink.Answer
import baby.freedom.mobile.browser.HnsDnsLink.Failure
import baby.freedom.mobile.browser.HnsDnsLink.Problem
import baby.freedom.mobile.browser.HnsDnsLink.Reply
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.util.Base64
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HnsDnsLinkTest {
    private val raw = "bafkreiafamzsp5bapvbpmqgich7rdidmw4k7qj2p7247e54re6egincuuy"
    private val dag = "bafybeifld3uybj6azujisdnxu6cm7mombldpbt3au4g33nwnqx7dsgjrta"
    private val announcement = "dnslink=/ipfs/$raw"
    private val root = "sample"
    private val owner = "_dnslink.$root"
    private val first = Answer(announcement, 5000L)

    @Test fun localPolicy() {
        assertTrue(HnsDnsLink.allowed(false, false, false))
        assertFalse(HnsDnsLink.allowed(true, false, false))
        assertFalse(HnsDnsLink.allowed(false, true, false))
        assertFalse(HnsDnsLink.allowed(false, false, true))
    }

    @Test fun explicitRootOnly() {
        assertEquals(root, HnsDnsLink.root(" HNS://Sample/ "))
        assertEquals("a", HnsDnsLink.root("hns://a"))
        assertFalse(HnsDnsLink.claims("sample"))
        assertFalse(HnsDnsLink.claims("https://example.org/hns://sample"))
        assertFalse(HnsDnsLink.claims("hns: what is handshake"))
        for (typed in listOf("hns:", " HNS:sample", "hns: ", "hns: //sample")) assertTrue(HnsDnsLink.claims(typed))
        for (bad in listOf("", "a.b", "a:b", "a/path", "a?b", "a%2eb", "a@b", "a#b", "a\\b",
            "a\nb", "a b", "a\u0000b", "é", "-a", "a-", "a".repeat(64),
            "localhost", "Onion", "example", "eth/", "ipfs")) {
            assertTrue(HnsDnsLink.claims("hns://$bad"))
            assertNull(HnsDnsLink.root("hns://$bad"))
        }
    }

    @Test fun resolverIsExplicitHttpsOnly() {
        assertNotNull(HnsResolver.endpoint("https://resolver.example/dns-query"))
        for (bad in listOf("", "http://resolver.example/dns-query", "https://a@resolver.example/dns-query",
            "https://resolver.example", "https://service.onion./q", "https://example.org/q?a",
            "https://example.org/q#b", "https://a\\b.example/q", "https://example.org/\nq",
            "https://192.168.1.2/q", "https://10.0.0.1.nip.io/q", "https://router.local/q",
            "https://router/q", "https://[fd00::1]/q")) {
            assertNull(HnsResolver.endpoint(bad))
        }
    }

    private fun failAs(expected: Problem, block: () -> Unit) {
        try {
            block()
            error("Expected $expected")
        } catch (failure: Failure) {
            assertEquals(expected, failure.problem)
        }
    }

    private fun resolve(sub: List<Answer>, apex: List<Answer> = emptyList(), now: Long = 1) = runBlocking {
        HnsDnsLink.resolve(root, { now }) {
            val records = if (it == owner) sub else apex
            Reply(records.map { entry -> entry.content }, records.minOfOrNull { entry -> entry.expiresMs } ?: Long.MAX_VALUE)
        }
    }

    @Test fun eitherLocationCanPublish() {
        val records = listOf(first, Answer("unrelated", 10))
        assertEquals(raw, resolve(records).content)
        assertEquals(raw, resolve(emptyList(), records).content)
        assertEquals(dag, resolve(listOf(Answer("dnslink=/ipfs/$dag", 10))).content)
        assertEquals("ipfs://$raw", VirtualOrigin.displayUrlFor(VirtualOrigin.toVirtualUrl("ipfs://$raw")!!)?.trimEnd('/'))
    }

    @Test fun shortestLifetimeWinsAndFreshnessIsRequired() {
        assertEquals(21L, resolve(listOf(first), listOf(first.copy(expiresMs = 21))).expiresMs)
        failAs(Problem.EXPIRED) { resolve(listOf(first), now = 5000) }
    }

    @Test fun recordsMustAgree() {
        val other = Answer("dnslink=/ipfs/$dag", 5000)
        failAs(Problem.CONFLICT) { resolve(listOf(first, other)) }
        failAs(Problem.CONFLICT) { resolve(listOf(first), listOf(other)) }
        failAs(Problem.MISSING) { resolve(emptyList(), listOf(Answer("other", 1))) }
    }

    @Test fun linksToOtherNetworksAreIgnored() {
        val swarm = Answer("dnslink=/bzz/" + "a".repeat(64), 5000)
        assertEquals(raw, resolve(listOf(swarm, first)).content)
        assertEquals(raw, resolve(listOf(swarm), listOf(first)).content)
        failAs(Problem.UNSUPPORTED) { resolve(listOf(swarm)) }
    }

    @Test fun noDowngradeFromAnOutage() {
        val seen = mutableListOf<String>()
        failAs(Problem.UNAVAILABLE) {
            runBlocking {
                HnsDnsLink.resolve(root, { 10 }) {
                    seen += it
                    if (it == root) throw Failure(Problem.UNAVAILABLE)
                    Reply(listOf(first.content), first.expiresMs)
                }
            }
        }
        assertEquals(listOf(owner, root), seen)
    }

    // Preserve both recursive replies. Parsing the positive apex independently shows
    // that its contents cannot override a failed or unauthenticated first question.
    private fun stopsAtPrefix(label: String, reason: Problem, prefix: String, apex: String) {
        val seen = mutableListOf<String>()
        val positive = HnsDnsLink.parse(label, Base64.getDecoder().decode(apex), 0, 0).links.single()
        assertEquals(announcement, positive)
        failAs(reason) {
            runBlocking {
                HnsDnsLink.resolve(label, { 1L }) { name ->
                    seen += name
                    val reply = if (name == label) apex else prefix
                    HnsDnsLink.parse(name, Base64.getDecoder().decode(reply), 0, 0)
                }
            }
        }
        assertEquals(listOf("_dnslink.$label"), seen)
    }

    // Handshake mainnet at height 361945. The first question returned SERVFAIL.
    @Test fun prefixFailureStopsBeforeAPositiveApex() {
        stopsAtPrefix(
            "prosite", Problem.UNAVAILABLE,
            prefix = "AACBggABAAAAAAAACF9kbnNsaW5rB3Byb3NpdGUAABAAAQ==",
            apex = "AACBoAABAAEAAAAAB3Byb3NpdGUAABAAAcAMABAAAQAAVGAASklkbnNsaW5rPS9pcGZzL2JhZmtyZWlh" +
                "ZmFtenNwNWJhcHZicG1xZ2ljaDdyZGlkbXc0azdxajJwNzI0N2U1NHJlNmVnaW5jdXV5",
        )
    }

    // Private hnsd regtest. A TXT-only name returned an empty NOERROR without AD.
    @Test fun unconfirmedEmptyPrefixStopsBeforeAPositiveApex() {
        stopsAtPrefix(
            "hstxtonly", Problem.UNCONFIRMED,
            prefix = "AACBgAABAAAAAQAACF9kbnNsaW5rCWhzdHh0b25seQAAEAABAAAGAAEAAA4QABYAAHjELdsAAAcIAAAD" +
                "hAAJOoAAAVGA",
            apex = "AACBoAABAAEAAAAACWhzdHh0b25seQAAEAABwAwAEAABAABUYABKSWRuc2xpbms9L2lwZnMvYmFma3Jl" +
                "aWFmYW16c3A1YmFwdmJwbXFnaWNoN3JkaWRtdzRrN3FqMnA3MjQ3ZTU0cmU2ZWdpbmN1dXk=",
        )
    }

    @Test fun strictContentId() {
        for (bad in listOf("dnslink=/ipns/$raw", "dnslink=/ipfs/$raw/path", "$announcement.",
            announcement.dropLast(1) + "z", "dnslink=/ipfs/bafkreiz" + raw.drop(8), "dnslink=$raw",
            "dnslink=//site", "dnslink=/ipfs/" + raw.uppercase(), "dnslink=/ipfs/", "dnslink=/ipfs/é",
            "dnslink=/ipfs/ $raw")) {
            failAs(Problem.UNSUPPORTED) { resolve(listOf(Answer(bad, 10))) }
        }
    }

    private fun reply(flags: Int = 0x81a0, present: Boolean = true, type: Int = 16, ptr: Int = 0xc00c): ByteArray {
        val out = ByteArrayOutputStream()
        with(DataOutputStream(out)) {
            writeShort(0)
            writeShort(flags)
            writeShort(1)
            writeShort(if (present) 1 else 0)
            writeInt(0)
            write(HnsDnsLink.query(owner).drop(12).toByteArray())
            if (present) {
                writeShort(ptr)
                writeShort(type)
                writeShort(1)
                writeInt(90)
                writeShort(announcement.length + 2)
                writeByte(8)
                writeBytes(announcement.take(8))
                writeByte(announcement.length - 8)
                writeBytes(announcement.drop(8))
            }
        }
        return out.toByteArray()
    }

    @Test fun exactQuestionAndSplitTxt() {
        val answer = HnsDnsLink.parse(owner, reply(), 1000, 1)
        assertEquals(announcement, answer.links.single())
        assertEquals(90000L, answer.expiresMs)
        failAs(Problem.UNCONFIRMED) { HnsDnsLink.parse(owner, reply(flags = 0x81a3, present = false), 0, 0) }
        failAs(Problem.EXPIRED) { HnsDnsLink.parse(owner, reply(), 0, 90) }
    }

    @Test fun bareDenialBoundsThePendingLink() {
        // Unmodified recursive NODATA at hnsdemo. Both SOA lifetime fields are 60.
        val wire = Base64.getDecoder().decode(
            "AACBoAABAAAAAQAAB2huc2RlbW8AABAAAcAMAAYAAQAAADwAIAJuc8AMBG1haWzADAAAAAEAAAB4AAAAPAAADhAAAAA8",
        )
        fun parse(bytes: ByteArray, age: Long = 0) = HnsDnsLink.parse("hnsdemo", bytes, 1000, age)
        val negative = parse(wire, 10)
        assertTrue(negative.links.isEmpty())
        assertEquals(51_000L, negative.expiresMs)
        val link = Reply(listOf(announcement), 91_000L)
        fun visit(now: Long) = runBlocking {
            HnsDnsLink.resolve("hnsdemo", { now }) { if (it == "hnsdemo") negative else link }
        }
        assertEquals(51_000L, visit(50_999).expiresMs)
        failAs(Problem.EXPIRED) { visit(51_000) }
        failAs(Problem.EXPIRED) { parse(wire, 60) }
        val ttlLastByte = HnsDnsLink.query("hnsdemo").size + 9
        for (offset in listOf(ttlLastByte, wire.lastIndex)) {
            assertEquals(8_000L, parse(wire.copyOf().apply { this[offset] = 7 }).expiresMs)
        }
        val additionalOnly = wire.copyOf().apply {
            this[9] = 0
            this[11] = 1
        }
        failAs(Problem.UNCONFIRMED) { parse(additionalOnly) }
        failAs(Problem.INVALID) { parse(wire.copyOf(wire.size - 1)) }
    }

    @Test fun partialCompressionMustIdentifyTheSameSuffix() {
        val start = HnsDnsLink.query(owner).size
        val wire = reply()
        val label = byteArrayOf(8) + "_dnslink".toByteArray()
        val suffix = 12 + label.size
        fun packet(target: Int) = wire.copyOf(start) + label +
            byteArrayOf(0xc0.toByte(), target.toByte()) + wire.copyOfRange(start + 2, wire.size)
        val partial = packet(suffix)
        assertEquals(announcement, HnsDnsLink.parse(owner, partial, 0, 0).links.single())
        val second = packet(start + label.size)
        val two = partial + second.copyOfRange(start, second.size)
        two[7] = 2
        assertEquals(2, HnsDnsLink.parse(owner, two, 0, 0).links.size)
        for (target in listOf(12, suffix + 1, start, start + label.size, start + label.size + 2)) {
            failAs(Problem.INVALID) { HnsDnsLink.parse(owner, packet(target), 0, 0) }
        }
        partial[start + 1] = 'x'.code.toByte()
        failAs(Problem.INVALID) { HnsDnsLink.parse(owner, partial, 0, 0) }
    }

    @Test fun rejectsMalformedOrInconclusiveReplies() {
        val wire = reply()
        for (bad in listOf(reply(type = 1), reply(ptr = 0xc010), reply(flags = 0x83a0), wire + 0.toByte(),
            reply(flags = 0x81a3), wire.copyOf().apply { this[0] = 1 }, ByteArray(8193))) {
            failAs(Problem.INVALID) { HnsDnsLink.parse(owner, bad, 0, 0) }
        }
        for (n in wire.indices) failAs(Problem.INVALID) { HnsDnsLink.parse(owner, wire.copyOf(n), 0, 0) }
        failAs(Problem.INVALID) { HnsDnsLink.parse(root, wire, 0, 0) }
        failAs(Problem.UNCONFIRMED) { HnsDnsLink.parse(owner, reply(flags = 0x8180), 0, 0) }
        failAs(Problem.UNAVAILABLE) { HnsDnsLink.parse(owner, reply(flags = 0x8182), 0, 0) }
        failAs(Problem.REFUSED) { HnsDnsLink.parse(owner, reply(flags = 0x8185), 0, 0) }
        // An alias is a valid way to publish a link. It is not supported yet.
        failAs(Problem.UNSUPPORTED) { HnsDnsLink.parse(owner, reply(type = 5), 0, 0) }
    }

    @Test fun checkedPointersAndLifetimeCap() {
        val ownerOffset = HnsDnsLink.query(owner).size
        val second = reply(ptr = 0xc000 or ownerOffset).drop(ownerOffset).toByteArray()
        val both = (reply() + second).apply { this[7] = 2 }
        assertEquals(2, HnsDnsLink.parse(owner, both, 0, 0).links.size)
        val large = reply().apply { this[ownerOffset + 6] = 1 }
        assertEquals(300000L, HnsDnsLink.parse(owner, large, 0, 0).expiresMs)
        failAs(Problem.INVALID) { HnsDnsLink.parse(owner, reply().apply { this[ownerOffset + 6] = -1 }, 0, 0) }
    }

    @Test fun httpResponsePolicy() {
        MockWebServer().use { server ->
            server.start()
            val client = OkHttpClient.Builder().followRedirects(false).build()
            fun ask(response: MockResponse): Reply {
                server.enqueue(response)
                val call = client.newCall(Request.Builder().url(server.url("/dns-query")).build())
                return runBlocking { HnsResolver.request(owner, call, 0) }
            }
            fun ok() = MockResponse().setHeader("Content-Type", "application/dns-message")
                .setBody(Buffer().write(reply()))
            assertEquals(announcement, ask(ok()).links.single())
            failAs(Problem.REFUSED) { ask(ok().setResponseCode(403)) }
            failAs(Problem.UNAVAILABLE) { ask(ok().setResponseCode(502)) }
            failAs(Problem.UNAVAILABLE) { ask(ok().setResponseCode(302).setHeader("Location", server.url("/other"))) }
            failAs(Problem.INVALID) { ask(ok().setHeader("Content-Type", "text/html")) }
            failAs(Problem.INVALID) { ask(ok().setHeader("Age", "-1")) }
            failAs(Problem.INVALID) { ask(ok().setBody("x".repeat(8193))) }
            assertEquals(7, server.requestCount)
        }
    }
}
