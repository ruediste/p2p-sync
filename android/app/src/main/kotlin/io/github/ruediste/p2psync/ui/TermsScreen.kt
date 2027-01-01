package io.github.ruediste.p2psync.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.github.ruediste.p2psync.terms.LegalTexts
import io.github.ruediste.p2psync.R

/**
 * Shown until the user has accepted the terms of use. Nothing else can be used before.
 *
 * @param changed whether an earlier version has been accepted
 */
@Composable
fun TermsScreen(changed: Boolean) {
    val ui = LocalUi.current
    val text = remember { LegalTexts.TERMS.text() }
    Scaffold(snackbarHost = { SnackbarHost(ui.snackbars) }) { padding ->
        Column(Modifier.padding(padding).padding(16.dp).fillMaxSize(), Arrangement.spacedBy(12.dp)) {
            Text(stringResource(R.string.terms), style = MaterialTheme.typography.headlineMedium)
            Text(stringResource(if (changed) R.string.terms_changed else R.string.terms_accept_text))
            Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState())) { Text(text) }
            Button(onClick = { ui.run(R.string.save_failed) { ui.device.terms.accept() } }) {
                Text(stringResource(R.string.terms_accept))
            }
        }
    }
}
