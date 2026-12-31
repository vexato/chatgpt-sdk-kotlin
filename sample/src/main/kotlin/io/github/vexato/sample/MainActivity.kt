package io.github.vexato.sample

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.vexato.chatgpt.ChatGPTClient

class MainActivity : ComponentActivity() {
    private val vm by viewModels<DemoViewModel>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            OrbitSampleTheme {
                val screen by vm.state.collectAsStateWithLifecycle()
                Orbit(screen, vm, { vm.signIn(this@MainActivity) }) {
                    try {
                        startActivity(Intent(Intent.ACTION_VIEW, ChatGPTClient.USAGE_URL.toUri()))
                    } catch (_: android.content.ActivityNotFoundException) {
                        vm.report("No browser available.")
                    }
                }
            }
        }
    }
}

private val OrbitLightColorScheme =
    lightColorScheme(
        primary = Color(0xFF0061A4),
        onPrimary = Color(0xFFFFFFFF),
        primaryContainer = Color(0xFFD1E4FF),
        onPrimaryContainer = Color(0xFF001D36),
        secondary = Color(0xFF535F70),
        onSecondary = Color(0xFFFFFFFF),
        secondaryContainer = Color(0xFFD7E3F7),
        onSecondaryContainer = Color(0xFF101C2B),
        tertiary = Color(0xFF7A5900),
        onTertiary = Color(0xFFFFFFFF),
        tertiaryContainer = Color(0xFFFFDEA1),
        onTertiaryContainer = Color(0xFF261900),
        error = Color(0xFFBA1A1A),
        onError = Color(0xFFFFFFFF),
        errorContainer = Color(0xFFFFDAD6),
        onErrorContainer = Color(0xFF410002),
    )

private val OrbitDarkColorScheme =
    darkColorScheme(
        primary = Color(0xFF9ECAFF),
        onPrimary = Color(0xFF003258),
        primaryContainer = Color(0xFF00497D),
        onPrimaryContainer = Color(0xFFD1E4FF),
        secondary = Color(0xFFBBC7DB),
        onSecondary = Color(0xFF253140),
        secondaryContainer = Color(0xFF3B4858),
        onSecondaryContainer = Color(0xFFD7E3F7),
        tertiary = Color(0xFFF3BF48),
        onTertiary = Color(0xFF402D00),
        tertiaryContainer = Color(0xFF5D4200),
        onTertiaryContainer = Color(0xFFFFDEA1),
        error = Color(0xFFFFB4AB),
        onError = Color(0xFF690005),
        errorContainer = Color(0xFF93000A),
        onErrorContainer = Color(0xFFFFDAD6),
    )

@Composable
private fun OrbitSampleTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit,
) {
    MaterialTheme(
        colorScheme = if (darkTheme) OrbitDarkColorScheme else OrbitLightColorScheme,
        content = content,
    )
}

@Composable
private fun Orbit(s: Screen, vm: DemoViewModel, connect: () -> Unit, usage: () -> Unit) {
    var consent by remember { mutableStateOf(false) }
    var erase by remember { mutableStateOf(false) }
    val focus = LocalFocusManager.current
    val idle = s.work == null
    val colors = MaterialTheme.colorScheme
    Scaffold { inset ->
        Column(
            Modifier.fillMaxSize()
                .padding(inset)
                .imePadding()
                .verticalScroll(rememberScrollState()),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Column(
                Modifier.widthIn(max = 640.dp).fillMaxWidth().padding(22.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                Text(
                    "Orbit",
                    style = MaterialTheme.typography.displaySmall,
                    modifier = Modifier.semantics { heading() },
                )
                Text("Independent Kotlin SDK sample", color = colors.onSurfaceVariant)
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    FilterChip(
                        !s.live,
                        { vm.mode(false) },
                        { Text("Offline demo") },
                        enabled = idle,
                    )
                    FilterChip(
                        s.live,
                        { if (!s.live) consent = true },
                        { Text("Experimental") },
                        enabled = idle,
                    )
                }
                Surface(shape = MaterialTheme.shapes.large, color = colors.primaryContainer) {
                    Column(
                        Modifier.fillMaxWidth().padding(18.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            if (!s.live) "Local simulation"
                            else if (s.session?.planEnabled == true) "Using ChatGPT plan"
                            else "Experimental sign-in",
                            style = MaterialTheme.typography.titleMedium,
                        )
                        Text(
                            when {
                                !s.live ->
                                    "Try streaming without an account. Nothing is sent to OpenAI."
                                s.session == null ->
                                    "Android loopback support is unverified. Connect only an eligible account."
                                !s.session.planEnabled ->
                                    "Plan access was not granted. Sign out and select Review permissions to authorize again."
                                else ->
                                    "Prompts go to OpenAI and can use your allowance or credits."
                            }
                        )
                        if (s.live) TextButton(onClick = usage) { Text("Manage usage") }
                    }
                }
                if (s.work != null) LinearProgressIndicator(Modifier.fillMaxWidth())
                s.message?.let {
                    Text(
                        it,
                        color = colors.error,
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    )
                }
                if (s.session == null) {
                    if (s.accounts.isNotEmpty())
                        Picker(
                            "Account",
                            s.selected?.label ?: "New connection",
                            s.accounts.map { it.label } + "New connection",
                            idle,
                        ) {
                            vm.selectAccount(s.accounts.getOrNull(it))
                        }
                    if (s.live && s.selected != null && idle) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(
                                s.consent,
                                vm::consent,
                                Modifier.semantics { contentDescription = "Review permissions" },
                            )
                            Text("Ask to review permissions again")
                        }
                    }
                    if (s.live && s.message != null && idle && s.accounts.isNotEmpty()) {
                        TextButton(vm::signOut) { Text("Sign out saved session") }
                    }
                    if (s.work == Work.Login) OutlinedButton(vm::cancel) { Text("Cancel sign-in") }
                    else
                        Button(connect, Modifier.fillMaxWidth(), enabled = idle) {
                            Text(if (s.live) "Continue with ChatGPT" else "Start demo")
                        }
                    if (s.live && (s.accounts.isNotEmpty() || s.message != null))
                        TextButton({ erase = true }, enabled = idle) {
                            Text("Forget local accounts")
                        }
                } else {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            s.session.account.label,
                            Modifier.weight(1f),
                            style = MaterialTheme.typography.titleMedium,
                        )
                        TextButton(vm::signOut, enabled = idle) { Text("Sign out") }
                    }
                    if (!s.live || s.session.planEnabled) {
                        Picker(
                            "Model",
                            s.model?.name ?: "Select a model",
                            s.models.map { it.name },
                            idle,
                        ) {
                            vm.selectModel(s.models[it])
                        }
                        if (s.live)
                            TextButton(vm::reload, enabled = idle) { Text("Refresh models") }
                        OutlinedTextField(
                            s.prompt,
                            vm::prompt,
                            Modifier.fillMaxWidth(),
                            enabled = idle,
                            minLines = 3,
                            maxLines = 7,
                            label = { Text("Message") },
                            placeholder = { Text("Type a message…") },
                        )
                        if (s.work == Work.Stream)
                            OutlinedButton(vm::cancel, Modifier.fillMaxWidth()) {
                                Text("Cancel generation")
                            }
                        else
                            Button(
                                {
                                    focus.clearFocus()
                                    vm.send()
                                },
                                Modifier.fillMaxWidth(),
                                enabled = idle && s.model != null && s.prompt.isNotBlank(),
                            ) {
                                Text("Send")
                            }
                        if (s.answer.isNotEmpty()) {
                            HorizontalDivider()
                            Text(
                                if (s.work == Work.Stream) "Receiving…" else "Response",
                                style = MaterialTheme.typography.titleMedium,
                            )
                            SelectionContainer { Text(s.answer) }
                        }
                    }
                }
            }
        }
    }
    if (consent)
        AlertDialog(
            onDismissRequest = { consent = false },
            title = { Text("Connect a real account?") },
            text = {
                Text(
                    "Only for eligible free, local open-source use. Android support is unverified. Your browser opens OpenAI for consent. This app encrypts your account ID and tokens on this device. Sign out to remove tokens. Your prompts go to OpenAI and may use your ChatGPT plan or credits. No analytics or automatic requests for text."
                )
            },
            confirmButton = {
                TextButton({
                    consent = false
                    vm.mode(true)
                }) {
                    Text("Enable experiment")
                }
            },
            dismissButton = { TextButton({ consent = false }) { Text("Cancel") } },
        )
    if (s.welcome)
        AlertDialog(
            onDismissRequest = vm::dismissWelcome,
            title = { Text("You’re using your ChatGPT plan") },
            text = {
                Text(
                    "Eligible requests use your plan or credits. Review limits under Manage usage."
                )
            },
            confirmButton = { TextButton(vm::dismissWelcome) { Text("Got it") } },
        )
    if (erase)
        AlertDialog(
            onDismissRequest = { erase = false },
            title = { Text("Forget all local accounts?") },
            text = {
                Text("This clears local data. Disconnect the app separately in ChatGPT settings.")
            },
            confirmButton = {
                TextButton({
                    erase = false
                    vm.forget()
                }) {
                    Text("Forget")
                }
            },
            dismissButton = { TextButton({ erase = false }) { Text("Cancel") } },
        )
}

@Composable
private fun Picker(
    label: String,
    current: String,
    items: List<String>,
    enabled: Boolean,
    choose: (Int) -> Unit,
) {
    var open by remember { mutableStateOf(false) }
    Box {
        OutlinedButton(
            { open = true },
            Modifier.fillMaxWidth(),
            enabled = enabled && items.isNotEmpty(),
        ) {
            Text("$label · $current ▾")
        }
        DropdownMenu(open, { open = false }) {
            items.forEachIndexed { index, title ->
                DropdownMenuItem(
                    { Text(title) },
                    {
                        open = false
                        choose(index)
                    },
                )
            }
        }
    }
}
