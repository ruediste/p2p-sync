package io.github.ruediste.p2psync.ui

import android.content.ActivityNotFoundException
import android.content.Intent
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
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import com.github.ruediste.p2psync.terms.LegalTexts
import io.github.ruediste.p2psync.BuildConfig
import io.github.ruediste.p2psync.R

private const val LICENSES = "licenses.txt"

/** The version, the terms of use, the privacy policy and the licenses. */
@Composable
fun About() {
    val ui = LocalUi.current
    val app = ui.app
    val context = LocalContext.current
    var shown by rememberSaveable { mutableStateOf<String?>(null) }
    Section(stringResource(R.string.about)) {
        Muted(stringResource(R.string.version, BuildConfig.VERSION_NAME))
        TextButton(onClick = { shown = LegalTexts.TERMS.name }) { Text(stringResource(R.string.terms)) }
        TextButton(onClick = { shown = LegalTexts.PRIVACY_POLICY.name }) { Text(stringResource(R.string.privacy)) }
        TextButton(onClick = { shown = LICENSES }) { Text(stringResource(R.string.licenses)) }
    }
    val name = shown ?: return
    // the licenses are not on the web page
    val legal = if (name == LICENSES) null else LegalTexts.valueOf(name)
    val text = remember(name) { legal?.text() ?: app.assets.open(name).bufferedReader().use { it.readText() } }
    AlertDialog(onDismissRequest = { shown = null },
        text = { Column(Modifier.heightIn(max = 480.dp).verticalScroll(rememberScrollState())) { Text(text) } },
        dismissButton = if (legal == null) null else ({
            TextButton(onClick = {
                try {
                    context.startActivity(Intent(Intent.ACTION_VIEW, legal.webPage().toUri()))
                } catch (e: ActivityNotFoundException) {
                    ui.message(ui.text(R.string.no_browser))
                }
            }) { Text(stringResource(R.string.open_web_page)) }
        }),
        confirmButton = { TextButton(onClick = { shown = null }) { Text(stringResource(R.string.ok)) } })
}
