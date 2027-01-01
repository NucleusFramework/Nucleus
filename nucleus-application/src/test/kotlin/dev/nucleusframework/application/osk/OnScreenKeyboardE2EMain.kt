package dev.nucleusframework.application.osk

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.rememberWindowState
import dev.nucleusframework.application.DecoratedWindow
import dev.nucleusframework.application.nucleusApplication
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Process-level fixture of `scripts/on-screen-keyboard-wayland-e2e.py` (#1133).
 * The driver knows the layout below; every change of a field goes to stdout.
 * Commands come on stdin: `set <field> <text>`, `selectAll value`, `focus value`.
 */
fun main(args: Array<String>) {
    fun log(message: String) {
        println("[e2e] $message")
        System.out.flush()
    }
    nucleusApplication(args, enableSingleInstance = false) {
        DecoratedWindow(
            onCloseRequest = ::exitApplication,
            state = rememberWindowState(size = DpSize(900.dp, 460.dp)),
            title = "osk-e2e",
        ) {
            var value by remember { mutableStateOf(TextFieldValue("")) }
            var password by remember { mutableStateOf("") }
            val state = remember { TextFieldState() }
            val area = remember { TextFieldState() }
            val focus = remember { FocusRequester() }
            Box(Modifier.fillMaxSize().background(Color.LightGray)) {
                BasicTextField(value, { value = it }, Modifier.focusRequester(focus).field(60.dp, 40.dp))
                Box(
                    Modifier
                        .offset(500.dp, 60.dp)
                        .size(100.dp, 40.dp)
                        .background(Color.Blue)
                        .clickable { log("button") },
                )
                BasicTextField(state, Modifier.field(120.dp, 40.dp))
                BasicTextField(
                    password,
                    { password = it },
                    Modifier.field(180.dp, 40.dp),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    visualTransformation = PasswordVisualTransformation(),
                )
                BasicTextField(area, Modifier.field(240.dp, 160.dp))
            }
            LaunchedEffect(Unit) {
                snapshotFlow { value }.collect { log("value=${it.text}|${it.composition != null}") }
            }
            LaunchedEffect(Unit) { snapshotFlow { state.text.toString() }.collect { log("state=$it|") } }
            LaunchedEffect(Unit) { snapshotFlow { password }.collect { log("password=$it|") } }
            LaunchedEffect(Unit) { snapshotFlow { area.text.toString() }.collect { log("area=$it|") } }
            LaunchedEffect(Unit) {
                while (true) {
                    val line = withContext(Dispatchers.IO) { readlnOrNull() } ?: break
                    val (command, field, text) = (line.split(" ", limit = 3) + listOf("", "")).take(3)
                    when (command) {
                        "set" ->
                            when (field) {
                                "value" -> value = TextFieldValue(text, TextRange(text.length))
                                "password" -> password = text
                                "state" -> state.edit { replace(0, length, text) }
                            }
                        "selectAll" -> value = value.copy(selection = TextRange(0, value.text.length))
                        "focus" -> focus.requestFocus()
                    }
                    log("done $line")
                }
            }
        }
    }
}

private fun Modifier.field(
    top: Dp,
    height: Dp,
): Modifier = offset(40.dp, top).size(400.dp, height).background(Color.White)
