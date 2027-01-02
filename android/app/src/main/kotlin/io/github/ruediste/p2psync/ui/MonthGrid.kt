package io.github.ruediste.p2psync.ui

import android.text.format.DateFormat
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.github.ruediste.p2psync.photo.PhotoStore
import com.github.ruediste.p2psync.photo.PhotoTimeline
import io.github.ruediste.p2psync.R
import java.time.YearMonth
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.coroutines.launch

/** For example "December 2026". */
@Composable
private fun monthFormatter(): DateTimeFormatter {
    val locale = Locale.getDefault()
    return remember(locale) { DateTimeFormatter.ofPattern(DateFormat.getBestDateTimePattern(locale, "yyyyMMMM"), locale) }
}

/** The index in the grid. There is a single item before the months, and each one has a header. */
internal fun headerIndex(timeline: PhotoTimeline, month: YearMonth): Int? {
    val index = timeline.months().indexOfFirst { it.month() == month }
    return if (index < 0) null else 1 + index + timeline.months()[index].start()
}

/**
 * Photos grouped by month. The header of the first visible month remains at the top, pressing one
 * offers to go to another month.
 *
 * @param top shown above the photos, scrolls with them
 */
@Composable
fun MonthGrid(timeline: PhotoTimeline, state: LazyGridState, modifier: Modifier, top: @Composable () -> Unit,
    photo: @Composable (PhotoStore.Position) -> Unit) {
    val formatter = monthFormatter()
    val scope = rememberCoroutineScope()
    var choosing by rememberSaveable { mutableStateOf(false) }
    LazyVerticalGrid(GridCells.Adaptive(CELL_SIZE), modifier, state,
        horizontalArrangement = Arrangement.spacedBy(2.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        item("top", span = { GridItemSpan(maxLineSpan) }, contentType = "top") { top() }
        for (month in timeline.months()) {
            stickyHeader(month.month().toString(), contentType = "month") {
                val several = timeline.months().size > 1
                Text(month.month().format(formatter) + if (several) " ▾" else "",
                    Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.background)
                        .clickable(several, stringResource(R.string.go_to_month)) { choosing = true }
                        .semantics { heading() }.testTag("month").padding(horizontal = 16.dp, vertical = 12.dp),
                    style = MaterialTheme.typography.titleMedium)
            }
            items(timeline.photos().subList(month.start(), month.start() + month.count()),
                key = { it.original().toString() }, contentType = { "photo" }) { photo(it) }
        }
    }
    if (choosing)
        AlertDialog(onDismissRequest = { choosing = false }, title = { Text(stringResource(R.string.go_to_month)) },
            text = {
                LazyColumn {
                    items(timeline.months(), key = { it.month().toString() }) { month ->
                        ListItem({ Text(month.month().format(formatter)) }, Modifier.clickable {
                            choosing = false
                            headerIndex(timeline, month.month())?.let { scope.launch { state.scrollToItem(it) } }
                        }.testTag("goToMonth"), supportingContent = {
                            Text(pluralStringResource(R.plurals.album_photos, month.count(), month.count()))
                        })
                    }
                }
            },
            confirmButton = { TextButton(onClick = { choosing = false }) { Text(stringResource(R.string.cancel)) } })
}
