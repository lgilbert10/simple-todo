package uk.lauragilbert.todo

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.SwipeToDismissBox
import androidx.compose.material3.SwipeToDismissBoxValue
import androidx.compose.material3.Text
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.material3.rememberSwipeToDismissBoxState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.time.LocalDate
import java.time.format.DateTimeFormatter

data class WorkItem(val key: String, val text: String, val client: String, val due: String) {
    val color get() = Math.floorMod(client.lowercase().hashCode(), Palette.size)

    fun toJson(): JSONObject = JSONObject().put("key", key).put("text", text).put("client", client).put("due", due)

    companion object {
        fun from(o: JSONObject) = WorkItem(o.getString("key"), o.getString("text"), o.optString("client"), o.optString("due"))
        fun list(json: String): List<WorkItem> {
            val arr = JSONArray(json)
            return (0 until arr.length()).map { from(arr.getJSONObject(it)) }
        }
    }
}

class EaUnauthorized : Exception()

/** Talks to the EA's Work API. Ticking off here ticks off the client action in the EA. */
object Ea {
    val configured get() = BuildConfig.EA_URL.isNotBlank()

    fun call(method: String, path: String, token: String?, body: JSONObject? = null): String {
        val conn = URL(BuildConfig.EA_URL.trimEnd('/') + path).openConnection() as HttpURLConnection
        try {
            conn.requestMethod = method
            conn.connectTimeout = 15_000
            conn.readTimeout = 30_000
            conn.setRequestProperty("Accept", "application/json")
            if (token != null) conn.setRequestProperty("Authorization", "Bearer $token")
            if (body != null) {
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/json")
                conn.outputStream.use { it.write(body.toString().toByteArray()) }
            }
            val code = conn.responseCode
            if (code == 401) throw EaUnauthorized()
            if (code !in 200..299) throw java.io.IOException("EA said $code")
            return conn.inputStream.bufferedReader().use { it.readText() }
        } finally {
            conn.disconnect()
        }
    }
}

fun dueLabel(due: String): String {
    val d = runCatching { LocalDate.parse(due.take(10)) }.getOrNull() ?: return ""
    val today = LocalDate.now()
    return when {
        d.isBefore(today) -> "Overdue, " + d.format(DateTimeFormatter.ofPattern("d MMM"))
        d == today -> "Today"
        d == today.plusDays(1) -> "Tomorrow"
        else -> d.format(DateTimeFormatter.ofPattern("EEE d MMM"))
    }
}

@Composable
fun WorkRow(item: WorkItem, modifier: Modifier = Modifier, onDone: () -> Unit) {
    val latestDone by rememberUpdatedState(onDone)
    val state = rememberSwipeToDismissBoxState(
        confirmValueChange = {
            if (it != SwipeToDismissBoxValue.Settled) latestDone()
            true
        },
        positionalThreshold = { it * 0.35f },
    )
    val shape = RoundedCornerShape(18.dp)
    SwipeToDismissBox(
        state = state,
        modifier = modifier,
        backgroundContent = {
            val active = state.targetValue != SwipeToDismissBoxValue.Settled
            val iconScale by animateFloatAsState(if (active) 1.15f else 0.85f, label = "icon")
            Box(
                Modifier
                    .fillMaxSize()
                    .clip(shape)
                    .background(if (state.dismissDirection == SwipeToDismissBoxValue.Settled) Color.Transparent else SlateLight)
                    .padding(horizontal = 24.dp),
                contentAlignment = if (state.dismissDirection == SwipeToDismissBoxValue.EndToStart)
                    Alignment.CenterEnd else Alignment.CenterStart,
            ) {
                if (state.dismissDirection != SwipeToDismissBoxValue.Settled) Icon(
                    Icons.Rounded.Check,
                    contentDescription = "Done",
                    tint = Palette[item.color],
                    modifier = Modifier.scale(iconScale),
                )
            }
        },
    ) {
        Surface(shape = shape, color = Palette[item.color], modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(horizontal = 20.dp, vertical = 14.dp)) {
                Text(item.text, fontSize = 17.sp, fontWeight = FontWeight.Medium, color = SlateInk)
                val due = dueLabel(item.due)
                Text(
                    listOf(item.client, due).filter { it.isNotBlank() }.joinToString(" · "),
                    fontSize = 13.sp,
                    fontWeight = if (due.startsWith("Overdue") || due == "Today") FontWeight.Bold else FontWeight.Normal,
                    color = SlateInk.copy(alpha = 0.7f),
                )
            }
        }
    }
}

@Composable
fun LinkPane(error: String, busy: Boolean, onLink: (String) -> Unit) {
    var password by remember { mutableStateOf("") }
    val focusManager = LocalFocusManager.current
    fun submit() {
        focusManager.clearFocus()
        if (password.isNotBlank()) onLink(password)
    }
    Column(
        Modifier.fillMaxSize().padding(32.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            "Show your client actions from your EA here",
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.size(16.dp))
        TextField(
            value = password,
            onValueChange = { password = it },
            placeholder = { Text("EA password") },
            singleLine = true,
            visualTransformation = PasswordVisualTransformation(),
            shape = RoundedCornerShape(28.dp),
            colors = TextFieldDefaults.colors(
                focusedIndicatorColor = Color.Transparent,
                unfocusedIndicatorColor = Color.Transparent,
                focusedContainerColor = MaterialTheme.colorScheme.surfaceContainerHighest,
                unfocusedContainerColor = MaterialTheme.colorScheme.surfaceContainerHighest,
            ),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Done),
            keyboardActions = KeyboardActions(onDone = { submit() }),
            modifier = Modifier.fillMaxWidth(),
        )
        Spacer(Modifier.size(12.dp))
        Button(onClick = { submit() }, enabled = password.isNotBlank() && !busy) {
            Text(if (busy) "Linking…" else "Link")
        }
        if (error.isNotBlank()) {
            Spacer(Modifier.size(12.dp))
            Text(error, color = Palette[1], style = MaterialTheme.typography.bodyMedium)
        }
    }
}
