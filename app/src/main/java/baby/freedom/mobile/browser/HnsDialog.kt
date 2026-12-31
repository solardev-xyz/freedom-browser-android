package baby.freedom.mobile.browser

import android.os.SystemClock
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import baby.freedom.mobile.R
import baby.freedom.mobile.browser.HnsDnsLink.Problem
import baby.freedom.mobile.data.NodeSettings
import java.io.IOException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import okhttp3.Call
import okhttp3.HttpUrl

// A test can supply a loopback HTTPS transport for this composition only.
internal val LocalHnsCalls = staticCompositionLocalOf<Call.Factory> { HnsResolver.client }

/** A one-visit opt-in. This dialog never writes back to Settings. */
@Composable
internal fun HnsDialog(
    name: String,
    allowed: () -> Boolean,
    onDismiss: () -> Unit,
    onOpen: (String) -> Unit,
) {
    val context = LocalContext.current
    val settings = remember(context) { NodeSettings.get(context) }
    // Keep claiming explicit hns: input even while off, so it can never fall through to search.
    val enabled by settings.hnsEnabled.collectAsState(initial = null)
    val tor by settings.torEnabled.collectAsState(initial = null)
    val external by settings.externalIpfsGateway.collectAsState(initial = null)
    val saved = settings.hnsResolverUrl.collectAsState(initial = null).value
    if (enabled == null || tor == null || external == null || saved == null) {
        LifecycleEventEffect(Lifecycle.Event.ON_STOP) { onDismiss() }
        return
    }
    if (enabled != true || tor != false || external != "") {
        val message = if (enabled == false) R.string.hns_beta_off else R.string.hns_unavailable
        LifecycleEventEffect(Lifecycle.Event.ON_STOP) { onDismiss() }
        AlertDialog(
            onDismissRequest = onDismiss,
            text = { Text(stringResource(message)) },
            confirmButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.common_close)) } },
        )
        return
    }

    val calls = LocalHnsCalls.current
    HnsPrompt(name, { enabled == true && allowed() }, onDismiss, onOpen, saved) { root, url, clock ->
        HnsResolver.resolveWith(root, url, clock, calls)
    }
}

@Composable
internal fun HnsPrompt(
    name: String,
    allowed: () -> Boolean,
    onDismiss: () -> Unit,
    onOpen: (String) -> Unit,
    initialResolver: String = "",
    resolve: suspend (String, HttpUrl, () -> Long) -> HnsDnsLink.Answer,
) {
    val scope = rememberCoroutineScope()
    fun dismiss() {
        scope.cancel()
        onDismiss()
    }
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) { dismiss() }
    // Seed once per prompt. A preference update must never replace the selected resolver mid-visit.
    var input by remember { mutableStateOf(initialResolver) }
    var busy by remember { mutableStateOf(false) }
    var answer by remember { mutableStateOf<HnsDnsLink.Answer?>(null) }
    var problem by remember { mutableStateOf<Problem?>(null) }
    val endpoint = HnsResolver.endpoint(input)
    val current = answer
    // The action changes in place. A second tap meant for lookup must not open IPFS.
    val tap = if (current != null) rememberArmedTapGuard(current) else null

    AlertDialog(
        onDismissRequest = ::dismiss,
        title = { Text(stringResource(R.string.hns_title, name)) },
        text = {
            if (tap != null) RestartsTapGuardInWindow(tap.guard)
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                if (current == null || endpoint == null) {
                    Text(stringResource(R.string.hns_explain))
                    OutlinedTextField(
                        value = input,
                        onValueChange = {
                            input = it.take(513)
                            problem = null
                        },
                        modifier = Modifier.fillMaxWidth(),
                        enabled = !busy,
                        singleLine = true,
                        label = { Text(stringResource(R.string.hns_resolver)) },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false),
                        isError = input.isNotEmpty() && endpoint == null,
                    )
                    problem?.let { Text(stringResource(it.messageId())) }
                } else {
                    Text(stringResource(R.string.hns_disclosure, endpoint.host))
                    Text(stringResource(R.string.hns_content, current.content))
                    tap?.let { ObscuredTapNotice(it) }
                }
            }
        },
        dismissButton = { TextButton(onClick = ::dismiss) { Text(stringResource(R.string.common_cancel)) } },
        confirmButton = {
            TextButton(
                modifier = if (tap == null) Modifier else Modifier.hnsConfirmationPress(tap),
                enabled = endpoint != null && !busy && (tap == null || tap.armed),
                onClick = {
                    if (endpoint == null || busy || current != answer) return@TextButton
                    if (!allowed()) {
                        dismiss()
                        return@TextButton
                    }
                    if (current != null) {
                        if (tap?.guard?.accepts() != true) return@TextButton
                        if (SystemClock.elapsedRealtime() >= current.expiresMs) {
                            answer = null
                            problem = Problem.EXPIRED
                        } else {
                            onOpen("ipfs://" + current.content)
                        }
                    } else {
                        busy = true
                        problem = null
                        scope.launch {
                            try {
                                answer = resolve(name, endpoint, SystemClock::elapsedRealtime)
                            } catch (failure: HnsDnsLink.Failure) {
                                problem = failure.problem
                            } catch (_: IOException) {
                                problem = Problem.UNAVAILABLE
                            } finally {
                                busy = false
                            }
                        }
                    }
                },
            ) {
                Text(stringResource(when {
                    busy -> R.string.hns_looking_up
                    current != null -> R.string.hns_open
                    else -> R.string.hns_lookup
                }))
            }
        },
    )
}

/** A burst aimed at Look up must stop before the new action can arm. */
internal fun Modifier.hnsConfirmationPress(tap: ArmedTapGuard): Modifier =
    restartsTapGuard(tap.guard).protectedPress(tap)

private fun Problem.messageId() = when (this) {
    Problem.UNAVAILABLE -> R.string.hns_outage
    Problem.REFUSED -> R.string.hns_refused
    Problem.INVALID -> R.string.hns_invalid_reply
    Problem.UNCONFIRMED -> R.string.hns_unconfirmed
    Problem.MISSING -> R.string.hns_missing
    Problem.UNSUPPORTED -> R.string.hns_unsupported
    Problem.CONFLICT -> R.string.hns_conflict
    Problem.EXPIRED -> R.string.hns_expired
}
