package baby.freedom.mobile.browser

import android.webkit.WebView
import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.core.view.allViews
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import baby.freedom.mobile.R
import baby.freedom.mobile.data.NodeSettings
import baby.freedom.mobile.ens.EnsRpcConfig
import baby.freedom.mobile.ui.FreedomTheme
import baby.freedom.swarm.IpfsInfo
import baby.freedom.swarm.IpfsStatus
import baby.freedom.swarm.NodeInfo
import java.net.InetAddress
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import okhttp3.Call
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import okio.Buffer
import okio.ByteString.Companion.decodeBase64
import okio.ByteString.Companion.encodeUtf8
import okio.ByteString.Companion.toByteString
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Exercise the actual address bar and renderer submission path with a fresh in-memory session. */
@RunWith(AndroidJUnit4::class)
class HnsBrowserTest {
    @get:Rule val ui = createAndroidComposeRule<ComponentActivity>()
    private lateinit var session: TabsSession
    private val address = "hns://sample"
    private val tor = mutableStateOf(false)
    private var starts = 0
    private fun label(id: Int) = InstrumentationRegistry.getInstrumentation().targetContext.getString(id)

    private val settings by lazy { NodeSettings.get(InstrumentationRegistry.getInstrumentation().targetContext) }
    private var previousBeta: Boolean? = null
    private var previousResolver: String? = null

    private fun setBeta(enabled: Boolean) = runBlocking {
        if (previousBeta == null) {
            previousBeta = settings.hnsEnabled.first()
            previousResolver = settings.hnsResolverUrl.first()
            assertTrue(settings.setHnsResolverUrl(""))
        }
        settings.setHnsEnabled(enabled)
    }

    @After fun restoreBeta() {
        runBlocking {
            previousBeta?.let { settings.setHnsEnabled(it) }
            previousResolver?.let { assertTrue(settings.setHnsResolverUrl(it)) }
        }
    }

    private fun show(
        info: IpfsInfo = IpfsInfo(),
        calls: Call.Factory = HnsResolver.client,
        enabled: Boolean = true,
    ) {
        setBeta(enabled)
        ui.setContent {
            val memory = viewModel { TabsSession(HOME_URL, SavedStateHandle()) }
            SideEffect { session = memory }
            CompositionLocalProvider(LocalHnsCalls provides calls) {
                FreedomTheme {
                    BrowserScreen(
                        nodeInfo = NodeInfo(),
                        swarmPeers = remember { mutableStateOf(0L) },
                        ipfsInfo = info,
                        runNodeEnabled = false,
                        onToggleRunNode = {},
                        onEnsureIpfsStarted = { starts++ },
                        onIpfsToggle = {},
                        tor = TorControls(enabled = tor.value),
                    )
                }
            }
        }
        ui.waitForIdle()
        ui.waitUntil(10_000L) { session.ready.isCompleted && session.tabs.requestSubmit != null }
    }

    private fun enter(privateTab: Boolean = false, value: String = address) {
        val bar = addressBarDescription(privateTab, empty = true)
        ui.waitUntil(10_000L) { ui.onAllNodesWithContentDescription(bar).fetchSemanticsNodes().size == 1 }
        ui.onNodeWithContentDescription(bar).performTouchInput { click() }
        ui.waitUntil(10_000L) { ui.onAllNodes(hasSetTextAction()).fetchSemanticsNodes().size == 1 }
        ui.onNode(hasSetTextAction()).performTextInput(value)
        ui.onNode(hasSetTextAction()).performImeAction()
    }

    private fun expect(id: Int) {
        val message = label(id)
        ui.waitUntil(10_000L) { ui.onAllNodesWithText(message).fetchSemanticsNodes().isNotEmpty() }
        if (id != R.string.hns_lookup) ui.onNodeWithText(label(R.string.hns_lookup)).assertDoesNotExist()
        ui.runOnIdle { assertEquals(0, starts) }
    }

    @Test fun disabledAddressStaysLocal() {
        val calls = object : Call.Factory {
            override fun newCall(request: okhttp3.Request): Call = error("Unexpected Handshake lookup")
        }
        show(calls = calls, enabled = false)
        val saved = "https://resolver.example/dns-query"
        runBlocking { assertTrue(settings.setHnsResolverUrl(saved)) }
        val tab = ui.runOnIdle { session.tabs.active }
        val generation = ui.runOnIdle { tab.loadGeneration }
        enter()
        expect(R.string.hns_beta_off)
        ui.onNodeWithText(saved).assertDoesNotExist()
        ui.onNodeWithText(label(R.string.hns_resolver)).assertDoesNotExist()
        ui.runOnIdle {
            assertTrue(tab === session.tabs.active)
            assertEquals(generation, tab.loadGeneration)
        }
    }

    @Test fun disablingBetaRemovesTheResolverPrompt() {
        show()
        enter()
        expect(R.string.hns_lookup)
        setBeta(false)
        expect(R.string.hns_beta_off)
        ui.onNodeWithText(label(R.string.hns_resolver)).assertDoesNotExist()
    }

    @Test fun nameResolutionSwitchUpdatesThePreference() {
        setBeta(false)
        ui.setContent {
            val enabled by settings.hnsEnabled.collectAsState(initial = false)
            FreedomTheme {
                NameResolutionSection(setOf("hns"), EnsRpcConfig(), settings, hnsEnabled = enabled)
            }
        }
        val row = ui.onNodeWithText(label(R.string.hns_beta_title))
        fun waitForSwitch(expected: ToggleableState) {
            ui.waitUntil(10_000L) {
                row.fetchSemanticsNode().config[SemanticsProperties.ToggleableState] == expected
            }
            assertEquals(expected == ToggleableState.On, runBlocking { settings.hnsEnabled.first() })
        }
        waitForSwitch(ToggleableState.Off)
        row.performClick()
        waitForSwitch(ToggleableState.On)
        row.performClick()
        waitForSwitch(ToggleableState.Off)
    }

    @Test fun resolverSettingsRequireExplicitSaveAndAllowRemovalWhileOff() {
        setBeta(false)
        ui.setContent {
            FreedomTheme { NameResolutionSection(setOf("hns"), EnsRpcConfig(), settings) }
        }
        fun edit() {
            ui.onNodeWithText(label(R.string.hns_resolver_setting)).performClick()
            ui.waitUntil(10_000L) { ui.onAllNodes(hasSetTextAction()).fetchSemanticsNodes().size == 1 }
        }
        fun close(action: Int, expected: String) {
            ui.onNodeWithText(label(action)).performClick()
            ui.waitUntil(10_000L) { ui.onAllNodes(hasSetTextAction()).fetchSemanticsNodes().isEmpty() }
            assertEquals(expected, runBlocking { settings.hnsResolverUrl.first() })
            assertFalse(runBlocking { settings.hnsEnabled.first() })
        }
        val saved = "https://resolver.example/dns-query"
        edit()
        val field = ui.onNode(hasSetTextAction())
        field.performTextReplacement("http://resolver.example/dns-query")
        ui.onNodeWithText(label(R.string.common_save)).assertIsNotEnabled()
        field.performTextReplacement(" $saved ")
        close(R.string.common_save, saved)
        edit()
        field.assert(hasText(saved)).performTextReplacement("https://other.example/q")
        close(R.string.common_cancel, saved)
        edit()
        field.assert(hasText(saved))
        ui.onNodeWithText(label(R.string.hns_resolver_forget)).performScrollTo()
        close(R.string.hns_resolver_forget, "")
    }

    @Test fun privateTabRefusesBeforeLookup() {
        show()
        ui.runOnIdle { session.tabs.newTab(private = true) }
        enter(privateTab = true)
        expect(R.string.hns_unavailable)
    }

    @Test fun torSwitchClosesAnExistingPrompt() {
        show()
        enter()
        expect(R.string.hns_lookup)
        ui.runOnIdle { tor.value = true }
        expect(R.string.hns_unavailable)
    }

    @Test fun externalGatewayRefusesBeforeLookup() {
        val old = Gateways.externalIpfsBase
        try {
            ui.runOnIdle { Gateways.setExternalEndpoints(Gateways.externalSwarmBase, "https://gateway.example") }
            show()
            enter()
            expect(R.string.hns_unavailable)
        } finally {
            ui.runOnIdle { Gateways.setExternalEndpoints(Gateways.externalSwarmBase, old) }
        }
    }

    @Test fun rendererCannotStartALookupAndNewLoadsDismissIt() {
        show()
        val tab = ui.runOnIdle { session.tabs.active }
        val initial = ui.runOnIdle { tab.loadGeneration }
        ui.runOnIdle { requireNotNull(session.tabs.requestSubmit)(tab, address) }
        ui.waitForIdle()
        ui.onNodeWithText(label(R.string.hns_lookup)).assertDoesNotExist()
        ui.runOnIdle { assertEquals(initial, tab.loadGeneration) }
        enter()
        expect(R.string.hns_lookup)
        ui.runOnIdle { tab.beginLoad(inWebView = true, redirect = true, byPage = true) }
        expect(R.string.hns_interrupted)
    }

    // Signed private Handshake zone, replayed over a test-scoped TLS connection.
    // The local HTTP fixture stands in for the embedded gateway only.
    @Test fun signedDnsLinkReachesAVisibleIpfsPage() = visit(disableAtConfirmation = false)

    @Test fun disablingBetaDiscardsAPendingConfirmation() = visit(disableAtConfirmation = true)

    @Test fun savedResolverCanBeOverriddenForOneVisit() =
        visit(disableAtConfirmation = false, overrideSaved = true)

    private fun visit(disableAtConfirmation: Boolean, overrideSaved: Boolean = false) {
        val loopback = InetAddress.getByName("127.0.0.1")
        val cert = HeldCertificate.Builder().addSubjectAlternativeName("127.0.0.1").build()
        val tls = HandshakeCertificates.Builder().heldCertificate(cert).build()
        val trust = HandshakeCertificates.Builder().addTrustedCertificate(cert.certificate).build()
        val calls = HnsResolver.client.newBuilder()
            .sslSocketFactory(trust.sslSocketFactory(), trust.trustManager)
            .proxy(java.net.Proxy.NO_PROXY)
            .build()
        val cid = "bafkreifhanafjxreb27yihhuexfntbbst2xdkva3yc6ai37pmfqaypreb4"
        val uri = "ipfs://$cid"
        val html = """<!doctype html><html><head><meta charset="utf-8"><title>Freedom offline HNS visit</title></head><body><main><h1>Handshake page loaded</h1><p>Private DNSLink fixture 7321</p></main></body></html>""" + "\n"
        assertEquals("a7034054de240ebf841cf425cad984329eae35541bc0bc046fef61600c3e240f", html.encodeUtf8().sha256().hex())
        val replies = listOf(
            "AACBoAABAAEAAAAACF9kbnNsaW5rB2huc2RlbW8AABAAAcAMABAAAQAAAFoASklkbnNsaW5rPS9pcGZz" +
                "L2JhZmtyZWlmaGFuYWZqeHJlYjI3eWloaHVleGZudGJic3QyeGRrdmEzeWM2YWkzN3BtZnFheXByZWI0",
            "AACBoAABAAAAAQAAB2huc2RlbW8AABAAAcAMAAYAAQAAADwAIAJuc8AMBG1haWzADAAAAAEAAAB4AAAA" +
                "PAAADhAAAAA8",
        )
        val methods = java.util.concurrent.ConcurrentLinkedQueue<String>()
        val unexpected = AtomicBoolean(false)
        MockWebServer().use { doh ->
            doh.useHttps(tls.sslSocketFactory(), false)
            doh.start(loopback, 0)
            for (reply in replies) {
                val body = Buffer().write(requireNotNull(reply.decodeBase64()))
                doh.enqueue(MockResponse().setHeader("Content-Type", "application/dns-message").setBody(body))
            }
            MockWebServer().use { gateway ->
                gateway.dispatcher = object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse {
                        val method = request.method.orEmpty()
                        if (request.path?.trimEnd('/') != "/ipfs/$cid" || method !in setOf("HEAD", "GET")) {
                            if (request.path?.endsWith("/favicon.ico") != true) unexpected.set(true)
                            return MockResponse().setResponseCode(404)
                        }
                        methods.add(method)
                        return MockResponse().setHeader("Content-Type", "text/html; charset=utf-8")
                            .setHeader("Cache-Control", "no-store")
                            .apply {
                                if (method == "GET") setBody(html)
                                else setHeader("Content-Length", html.toByteArray().size)
                            }
                    }
                }
                gateway.start(loopback, 0)
                assertEquals("", Gateways.externalIpfsBase)
                val old = Gateways.ipfsBase
                val base = "http://127.0.0.1:" + gateway.port
                try {
                    Gateways.setIpfsBase(base)
                    show(IpfsInfo(status = IpfsStatus.Running, gatewayUrl = base), calls)
                    val endpoint = "https://127.0.0.1:" + doh.port + "/dns-query"
                    val saved = when {
                        overrideSaved -> "https://127.0.0.1:" + doh.port + "/saved"
                        disableAtConfirmation -> endpoint
                        else -> ""
                    }
                    runBlocking { assertTrue(settings.setHnsResolverUrl(saved)) }
                    enter(value = "hns://hnsdemo")
                    expect(R.string.hns_lookup)
                    val field = ui.onNode(hasSetTextAction() and hasAnyAncestor(isDialog()))
                    if (saved.isNotEmpty()) field.assert(hasText(saved))
                    if (saved != endpoint) field.performTextReplacement(endpoint)
                    ui.waitForIdle()
                    assertEquals(0, doh.requestCount)
                    ui.onNodeWithText(label(R.string.hns_lookup)).performClick()
                    // A previous visit can show the same URI in Recent pages behind the dialog.
                    val confirmation = hasText(uri) and hasAnyAncestor(isDialog())
                    ui.waitUntil(15_000L) { ui.onAllNodes(confirmation).fetchSemanticsNodes().size == 1 }
                    for (name in listOf("_dnslink.hnsdemo", "hnsdemo")) {
                        val request = requireNotNull(doh.takeRequest(1, TimeUnit.SECONDS))
                        val parameter = HnsDnsLink.query(name).toByteString().base64Url().trimEnd('=')
                        assertEquals("GET", request.method)
                        assertEquals("/dns-query?dns=$parameter", request.path)
                        assertEquals("application/dns-message", request.getHeader("Accept"))
                    }
                    val open = ui.onNodeWithText(label(R.string.hns_open))
                    ui.waitUntil(10_000L) { SemanticsProperties.Disabled !in open.fetchSemanticsNode().config }
                    ui.runOnIdle { assertEquals(0, starts) }
                    assertEquals(0, gateway.requestCount)
                    assertEquals(saved, runBlocking { settings.hnsResolverUrl.first() })
                    if (disableAtConfirmation) {
                        setBeta(false)
                        expect(R.string.hns_beta_off)
                        open.assertDoesNotExist()
                        ui.onNode(confirmation).assertDoesNotExist()
                        assertEquals(2, doh.requestCount)
                        assertEquals(0, gateway.requestCount)
                        return
                    }
                    open.performTouchInput { click() }
                    ui.waitUntil(20_000L) { methods.contains("GET") }
                    assertEquals("HEAD", methods.peek())
                    val origin = requireNotNull(VirtualOrigin.originFor(ContentRoot.Ipfs(cid)))
                    val painted = AtomicBoolean()
                    ui.waitUntil(20_000L) {
                        ui.runOnUiThread {
                            val tab = session.tabs.active
                            tab.url.trimEnd('/') == uri && tab.title == "Freedom offline HNS visit"
                        }
                    }
                    ui.runOnIdle {
                        assertTrue(starts >= 1)
                        val web = ui.activity.window.decorView.allViews.filterIsInstance<WebView>().single {
                            it.isShown && it.url?.trimEnd('/') == origin
                        }
                        assertTrue(web.getGlobalVisibleRect(android.graphics.Rect()))
                        web.postVisualStateCallback(1L, object : WebView.VisualStateCallback() {
                            override fun onComplete(requestId: Long) { painted.set(true) }
                        })
                    }
                    ui.waitUntil(10_000L) { painted.get() }
                    ui.runOnIdle {
                        val tab = session.tabs.active
                        assertEquals(uri, tab.url.trimEnd('/'))
                        assertEquals(uri, tab.addressBarText.trimEnd('/'))
                        tab.find.show()
                        requireNotNull(session.tabs.find)(tab, FindAction.Search("Private DNSLink fixture 7321"))
                    }
                    ui.waitUntil(10_000L) {
                        ui.runOnUiThread { session.tabs.active.find.result?.final == true }
                    }
                    ui.runOnIdle {
                        val tab = session.tabs.active
                        assertEquals(1, tab.find.result?.matches)
                        requireNotNull(session.tabs.find)(tab, FindAction.Clear)
                    }
                    assertEquals(2, doh.requestCount)
                    assertEquals(saved, runBlocking { settings.hnsResolverUrl.first() })
                    assertFalse(unexpected.get())
                } finally {
                    Gateways.setIpfsBase(old)
                }
            }
        }
    }
}
