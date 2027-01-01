package baby.freedom.mobile.browser

import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import baby.freedom.mobile.R
import java.net.InetAddress
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import okio.Buffer
import okio.ByteString.Companion.decodeBase64
import okio.ByteString.Companion.toByteString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class HnsDialogTest {
    @get:Rule val ui = createComposeRule()
    private val requests = mutableListOf<String>()
    private val opened = mutableListOf<String>()
    private val cid = "bafkreiafamzsp5bapvbpmqgich7rdidmw4k7qj2p7247e54re6egincuuy"
    private var allowed = true
    private val url = "https://resolver.example/dns-query"

    private fun text(id: Int) = ui.onNodeWithText(InstrumentationRegistry.getInstrumentation().targetContext.getString(id))

    private fun show(answer: suspend () -> HnsDnsLink.Answer) {
        ui.setContent {
            HnsPrompt("example", { allowed }, {}, { opened.add(it) }) { name, endpoint, _ ->
                requests.add("$name $endpoint")
                answer()
            }
        }
        text(R.string.hns_lookup).assertIsNotEnabled()
        ui.onNode(hasSetTextAction()).performTextInput(url)
        ui.runOnIdle { assertTrue(requests.isEmpty() && opened.isEmpty()) }
        text(R.string.hns_lookup).performClick()
        ui.runOnIdle { assertEquals(listOf("example $url"), requests) }
    }

    private fun confirm() {
        ui.waitUntil(timeoutMillis = 10_000L) {
            SemanticsProperties.Disabled !in text(R.string.hns_open).fetchSemanticsNode().config
        }
        text(R.string.hns_open).performClick()
    }

    @Test fun changingSavedResolverCannotRedirectAnOpenVisit() {
        val saved = mutableStateOf(url)
        ui.setContent {
            HnsPrompt("example", { true }, {}, { opened.add(it) }, saved.value) { _, endpoint, _ ->
                requests.add(endpoint.toString())
                HnsDnsLink.Answer(cid, Long.MAX_VALUE)
            }
        }
        ui.runOnIdle { saved.value = "https://other.example/dns-query" }
        ui.onNode(hasSetTextAction()).assert(hasText(url))
        ui.runOnIdle { assertTrue(requests.isEmpty()) }
        text(R.string.hns_lookup).performClick()
        ui.runOnIdle {
            assertEquals(listOf(url), requests)
            assertTrue(opened.isEmpty())
        }
    }

    @Test fun requiresSeparateConfirmation() {
        val pending = CompletableDeferred<HnsDnsLink.Answer>()
        show { pending.await() }
        // Pause before handing over the answer. Exercise the real replacement button
        // before its arming delay can elapse on the Compose clock.
        ui.mainClock.autoAdvance = false
        try {
            ui.runOnIdle { pending.complete(HnsDnsLink.Answer(cid, Long.MAX_VALUE)) }
            ui.mainClock.advanceTimeBy(64)
            repeat(3) {
                text(R.string.hns_open).assertIsNotEnabled().performTouchInput { click() }
                ui.mainClock.advanceTimeByFrame()
                ui.runOnIdle { assertTrue(opened.isEmpty()) }
            }
        } finally {
            ui.mainClock.autoAdvance = true
        }
        ui.onNodeWithText("ipfs://$cid").performScrollTo()
        ui.runOnIdle { assertTrue(opened.isEmpty()) }
        confirm()
        ui.runOnIdle { assertEquals(listOf("ipfs://$cid"), opened) }
    }

    @Test fun changedPolicyPreventsHandoff() {
        show { HnsDnsLink.Answer(cid, Long.MAX_VALUE) }
        ui.runOnIdle { allowed = false }
        confirm()
        ui.runOnIdle { assertTrue(opened.isEmpty()) }
    }

    @Test fun expiredAtConfirmation() {
        show { HnsDnsLink.Answer(cid, 0) }
        confirm()
        text(R.string.hns_expired).assertExists()
        ui.runOnIdle { assertTrue(opened.isEmpty()) }
    }

    @Test fun unavailableIsNotAnInvitationToSearch() {
        show { throw HnsDnsLink.Failure(HnsDnsLink.Problem.UNAVAILABLE) }
        text(R.string.hns_outage).assertExists()
        text(R.string.hns_open).assertDoesNotExist()
        ui.runOnIdle { assertTrue(opened.isEmpty()) }
    }

    @Test fun stopDismissesAndCancelsPendingLookup() {
        val owner = ui.runOnIdle {
            object : LifecycleOwner {
                override val lifecycle = LifecycleRegistry(this)
            }.apply { lifecycle.currentState = Lifecycle.State.RESUMED }
        }
        var dismissed = false
        var cancelled = false
        val pending = CompletableDeferred<HnsDnsLink.Answer>()
        ui.setContent {
            CompositionLocalProvider(LocalLifecycleOwner provides owner) {
                HnsPrompt("example", { true }, { dismissed = true }, { opened.add(it) }) { _, _, _ ->
                    try {
                        pending.await()
                    } finally {
                        cancelled = true
                    }
                }
            }
        }
        ui.onNode(hasSetTextAction()).performTextInput(url)
        text(R.string.hns_lookup).performClick()
        text(R.string.hns_looking_up).assertIsNotEnabled()
        ui.runOnIdle { owner.lifecycle.currentState = Lifecycle.State.CREATED }
        ui.runOnIdle { assertTrue(dismissed && cancelled && opened.isEmpty()) }
    }

    @Test fun pendingRequestCannotBeRepeated() {
        val pending = CompletableDeferred<HnsDnsLink.Answer>()
        show { pending.await() }
        text(R.string.hns_looking_up).assertIsNotEnabled()
        ui.runOnIdle { assertTrue(opened.isEmpty()) }
        pending.cancel()
    }

    @Test fun repeatedPressesNeedAQuietPeriod() {
        var now = 0L
        val guard = PromptTapGuard { now }
        val tap = ArmedTapGuard(guard)
        var opens = 0
        ui.setContent {
            TextButton(onClick = { opens++ }, modifier = Modifier.hnsConfirmationPress(tap)) {
                Text("ipfs://$cid")
            }
        }
        ui.runOnIdle { guard.onShown() }
        repeat(5) {
            ui.runOnIdle { now += PromptTapGuard.PROTECTION_MS / 2 }
            ui.onNodeWithText("ipfs://$cid").performTouchInput { click() }
            ui.runOnIdle { assertEquals(0, opens) }
        }
        ui.runOnIdle { now += PromptTapGuard.PROTECTION_MS }
        ui.onNodeWithText("ipfs://$cid").performTouchInput { click() }
        ui.runOnIdle { assertEquals(1, opens) }
    }

    /** Private hnsd regtest replies replayed over loopback TLS. Only this test client trusts the ephemeral issuer. */
    @Test fun wireRepliesReachTheContentPromptOnlyAfterLookup() {
        val host = "127.0.0.1"
        val cert = HeldCertificate.Builder().addSubjectAlternativeName(host).build()
        val serverTls = HandshakeCertificates.Builder().heldCertificate(cert).build()
        val clientTls = HandshakeCertificates.Builder().addTrustedCertificate(cert.certificate).build()
        val calls = OkHttpClient.Builder()
            .sslSocketFactory(clientTls.sslSocketFactory(), clientTls.trustManager)
            .callTimeout(8, TimeUnit.SECONDS)
            .build()
        val owners = listOf("_dnslink.hnsdemo", "hnsdemo")
        MockWebServer().use { server ->
            server.useHttps(serverTls.sslSocketFactory(), false)
            server.start(InetAddress.getByName(host), 0)
            // The DNSSEC child published the link at _dnslink.hnsdemo and an unrelated TXT
            // at hnsdemo. These are complete recursive replies to the two GET payloads.
            val replies = listOf(
                "AACBoAABAAEAAAAACF9kbnNsaW5rB2huc2RlbW8AABAAAcAMABAAAQAAAFoASklkbnNsaW5rPS9pcGZz" +
                    "L2JhZmtyZWlhZmFtenNwNWJhcHZicG1xZ2ljaDdyZGlkbXc0azdxajJwNzI0N2U1NHJlNmVnaW5jdXV5",
                "AACBoAABAAEAAAAAB2huc2RlbW8AABAAAcAMABAAAQAAAFoAEhFmaXh0dXJlPWRlbGVnYXRlZA==",
            )
            for (reply in replies) {
                val body = Buffer().write(requireNotNull(reply.decodeBase64()))
                server.enqueue(MockResponse().setHeader("Content-Type", "application/dns-message").setBody(body))
            }
            ui.setContent {
                HnsPrompt("hnsdemo", { true }, {}, { opened.add(it) }) { name, endpoint, clock ->
                    HnsResolver.resolveWith(name, endpoint, clock, calls)
                }
            }
            ui.onNode(hasSetTextAction()).performTextInput("https://$host:" + server.port + "/dns-query")
            ui.waitForIdle()
            assertEquals(0, server.requestCount)
            text(R.string.hns_lookup).performClick()
            ui.waitUntil(timeoutMillis = 15_000L) {
                ui.onAllNodesWithText("ipfs://$cid").fetchSemanticsNodes().size == 1
            }
            assertEquals(2, server.requestCount)
            for (owner in owners) {
                val req = requireNotNull(server.takeRequest(1, TimeUnit.SECONDS))
                val wire = HnsDnsLink.query(owner).toByteString().base64Url().trimEnd('=')
                assertEquals("GET", req.method)
                assertEquals("/dns-query?dns=$wire", req.path)
                assertEquals("application/dns-message", req.getHeader("Accept"))
                assertEquals("identity", req.getHeader("Accept-Encoding"))
                assertEquals(null, req.getHeader("Cookie"))
            }
            ui.runOnIdle { assertTrue(opened.isEmpty()) }
            confirm()
            ui.runOnIdle { assertEquals(listOf("ipfs://$cid"), opened) }
        }
    }
}
