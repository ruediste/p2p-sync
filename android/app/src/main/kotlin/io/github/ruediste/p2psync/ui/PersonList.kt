package io.github.ruediste.p2psync.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import com.github.ruediste.p2psync.contact.PersonSearch
import io.github.ruediste.p2psync.R
import kotlinx.coroutines.launch

/**
 * A list of people with a search field above it. The people can change at any time, the search text
 * remains.
 *
 * @param people `null` while reading
 * @param name as it is displayed, this is what is searched
 * @param emptyText shown if there is nobody at all
 * @param footer shown below the people
 */
@Composable
fun <T> PersonList(people: List<T>?, key: (T) -> String, name: (T) -> String, emptyText: String, onAddContact: () -> Unit,
    modifier: Modifier = Modifier, contentPadding: PaddingValues = PaddingValues(), footer: LazyListScope.() -> Unit = {},
    row: @Composable (T) -> Unit) {
    var text by rememberSaveable { mutableStateOf("") }
    if (people == null)
        return
    val found = remember(people, text) { PersonSearch(text).filter(people) { name(it) } }
    val scroll = rememberLazyListState()
    val scope = rememberCoroutineScope()
    Column(modifier.fillMaxSize()) {
        if (people.isNotEmpty() || text.isNotEmpty())
            OutlinedTextField(text, {
                text = it
                scope.launch { scroll.scrollToItem(0) }
            }, Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp).testTag("searchPeople"),
                label = { Text(stringResource(R.string.search)) }, singleLine = true,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search))
        LazyColumn(Modifier.weight(1f), scroll, contentPadding) {
            items(found, key = key) { person ->
                row(person)
                HorizontalDivider()
            }
            if (found.isEmpty())
                item {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Muted(if (people.isEmpty()) emptyText else stringResource(R.string.nobody_found))
                        OutlinedButton(onClick = onAddContact) { Text(stringResource(R.string.add_contact)) }
                    }
                }
            footer()
        }
    }
}
