package io.github.ruediste.p2psync.ui

import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import com.github.ruediste.p2psync.sync.SyncWindowRules
import io.github.ruediste.p2psync.R
import io.github.ruediste.p2psync.background.SyncScheduler
import java.time.Duration

/** Asks once whether to synchronize in the background. Nothing runs there without it. */
@Composable
fun BackgroundQuestion() {
    val ui = LocalUi.current
    fun decide(interval: Duration?) {
        ui.app.settings.syncInterval = interval
        SyncScheduler.schedule(ui.app)
    }
    Scaffold { padding ->
        ScrollColumn(padding) {
            Text(stringResource(R.string.background_question), style = MaterialTheme.typography.headlineMedium)
            Text(stringResource(R.string.background_question_text))
            Muted(stringResource(R.string.background_question_change))
            Button(onClick = { decide(SyncWindowRules.INTERVALS.first()) }) {
                Text(stringResource(R.string.background_accept))
            }
            OutlinedButton(onClick = { decide(null) }) { Text(stringResource(R.string.background_decline)) }
        }
    }
}
