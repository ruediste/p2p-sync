package io.github.ruediste.p2psync.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.github.ruediste.p2psync.BuildConfig
import io.github.ruediste.p2psync.R

/** The version, the privacy policy and the licenses. */
@Composable
fun About() {
    val app = LocalUi.current.app
    var shown by rememberSaveable { mutableStateOf<String?>(null) }
    Section(stringResource(R.string.about)) {
        Muted(stringResource(R.string.version, BuildConfig.VERSION_NAME))
        TextButton(onClick = { shown = "privacy.txt" }) { Text(stringResource(R.string.privacy)) }
        TextButton(onClick = { shown = "licenses.txt" }) { Text(stringResource(R.string.licenses)) }
    }
    val file = shown ?: return
    val text = androidx.compose.runtime.remember(file) { app.assets.open(file).bufferedReader().use { it.readText() } }
    AlertDialog(onDismissRequest = { shown = null },
        text = { Column(Modifier.heightIn(max = 480.dp).verticalScroll(rememberScrollState())) { Text(text) } },
        confirmButton = { TextButton(onClick = { shown = null }) { Text(stringResource(R.string.ok)) } })
}
