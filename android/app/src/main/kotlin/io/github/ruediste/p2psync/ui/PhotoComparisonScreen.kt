package io.github.ruediste.p2psync.ui

import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts.PickMultipleVisualMedia
import androidx.activity.result.contract.ActivityResultContracts.PickVisualMedia
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.github.ruediste.p2psync.photo.BlindTest
import com.github.ruediste.p2psync.photo.BlindTest.Answer
import com.github.ruediste.p2psync.photo.BlindTest.Question
import com.github.ruediste.p2psync.photo.BlindTest.Summary
import com.github.ruediste.p2psync.photo.JpegReduction.Outcome
import com.github.ruediste.p2psync.photo.PhotoComparisonAppCtrl
import com.github.ruediste.p2psync.photo.PhotoComparisonAppCtrl.ComparedPhoto
import com.github.ruediste.p2psync.photo.PhotoComparisonAppCtrl.Problem
import com.github.ruediste.p2psync.photo.PhotoQuality
import com.github.ruediste.p2psync.photo.PhotoService.PhotoFile
import com.github.ruediste.p2psync.photo.PhotoSource
import io.github.ruediste.p2psync.R
import java.io.File
import java.util.Random
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update

/** Keeps the results when the screen is rotated. They are deleted when leaving the comparison. */
class PhotoComparisonModel(private val ui: Ui) : ViewModel() {
    private val mutableVersion = MutableStateFlow(0)
    val version: StateFlow<Int> = mutableVersion
    var comparison by mutableStateOf<PhotoComparisonAppCtrl?>(null)
        private set
    private var test: BlindTest? = null

    /** `null` while no test is running. */
    var question by mutableStateOf<Question?>(null)
        private set
    var answered = 0
        private set
    var questions = 0
        private set

    /** The result of the last test. */
    var summary by mutableStateOf<List<Summary>>(emptyList())

    fun start(source: PhotoSource, current: PhotoQuality, files: List<PhotoFile>) {
        if (comparison != null)
            return
        val parent = File(ui.app.cacheDir, "photo-comparison")
        // remains if the process was stopped
        parent.deleteRecursively()
        val directory = File(parent, System.nanoTime().toString())
        directory.mkdirs()
        comparison = PhotoComparisonAppCtrl(source, directory.toPath()).apply {
            changed.addListener { mutableVersion.update { it + 1 } }
            if (current.isOwnTarget)
                setOwnTarget(current)
            if (files.isNotEmpty())
                add(files)
        }
    }

    fun startTest() {
        test = BlindTest(checkNotNull(comparison).pairs(), Random())
        summary = emptyList()
        showQuestion()
    }

    fun answer(answer: Answer, zoom: Int) {
        test?.answer(answer, zoom)
        showQuestion()
    }

    private fun showQuestion() {
        val current = test ?: return
        answered = current.answered()
        questions = current.count()
        question = current.question()
        if (question == null)
            endTest()
    }

    fun endTest() {
        summary = test?.summary().orEmpty()
        test = null
        question = null
    }

    fun close() {
        comparison?.close()
        comparison = null
        test = null
        question = null
        summary = emptyList()
    }

    override fun onCleared() = close()
}

/** The source which can reduce photos, `null` if this phone cannot do it. */
fun reducingSource(ui: Ui): PhotoSource? = ui.device.photoContents.source()?.takeIf { it.reduction().isPresent }

@Composable
fun qualityName(quality: PhotoQuality): String = when (quality) {
    PhotoQuality.BEST -> stringResource(R.string.quality_best)
    PhotoQuality.NO_VISIBLE_DIFFERENCE -> stringResource(R.string.quality_no_difference)
    PhotoQuality.UNLESS_ENLARGED -> stringResource(R.string.quality_unless_enlarged)
    else -> stringResource(R.string.quality_own_number, quality.targetScore())
}

/** Asks for the score of an own target. */
@Composable
fun OwnTargetDialog(initial: PhotoQuality?, confirm: String, onDismiss: () -> Unit, onConfirm: (PhotoQuality) -> Unit) {
    var text by rememberSaveable { mutableStateOf(initial?.targetScore()?.toString().orEmpty()) }
    val target = PhotoQuality.parseTarget(text).orElse(null)
    AlertDialog(onDismissRequest = onDismiss, title = { Text(stringResource(R.string.quality_own)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(text, { text = it }, Modifier.testTag("ownTarget"), singleLine = true,
                    isError = text.isNotEmpty() && target == null,
                    label = { Text(stringResource(R.string.quality_own_range, PhotoQuality.MIN_SCORE, PhotoQuality.MAX_SCORE)) },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
                Muted(stringResource(R.string.quality_own_help))
            }
        },
        confirmButton = {
            TextButton(onClick = { target?.let(onConfirm) }, Modifier.testTag("ownTargetConfirm"), enabled = target != null) { Text(confirm) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } })
}

/**
 * Compares photos of the user with their reduced versions, before choosing the quality. The photos are not added to the
 * library.
 *
 * @param files compared from the beginning, the user can choose others
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun PhotoComparisonScreen(source: PhotoSource, current: PhotoQuality, onBack: () -> Unit, files: List<PhotoFile> = emptyList(),
    onChosen: (PhotoQuality) -> Unit) {
    val ui = LocalUi.current
    val model = viewModel { PhotoComparisonModel(ui) }
    LaunchedEffect(model) { model.start(source, current, files) }
    val leave = {
        model.close()
        onBack()
    }
    BackHandler { if (model.question != null) model.endTest() else leave() }
    val picker = rememberLauncherForActivityResult(PickMultipleVisualMedia()) { uris ->
        if (uris.isNotEmpty())
            ui.run(R.string.photos_not_read) {
                val picked = uris.map { sharedFile(ui, it) }
                model.comparison?.add(picked)
            }
    }
    val choosePhotos = { picker.launch(PickVisualMediaRequest(PickVisualMedia.ImageOnly)) }
    val version by model.version.collectAsStateWithLifecycle()
    var index by rememberSaveable { mutableStateOf(0) }
    var score by rememberSaveable { mutableStateOf(PhotoQuality.NO_VISIBLE_DIFFERENCE.targetScore()) }
    var zoom by rememberSaveable { mutableStateOf(1) }
    var sideBySide by rememberSaveable { mutableStateOf(false) }
    var entering by rememberSaveable { mutableStateOf(false) }
    DetailScreen(stringResource(R.string.compare_quality), { if (model.question != null) model.endTest() else leave() }) { padding ->
        val comparison = model.comparison ?: return@DetailScreen
        // read again after each change
        val photos = remember(version) { comparison.photos() }
        if (photos.isEmpty()) {
            ScrollColumn(padding) {
                Text(stringResource(R.string.compare_help))
                Button(onClick = choosePhotos) { Text(stringResource(R.string.choose_photos)) }
            }
            return@DetailScreen
        }
        val qualities = remember(version) { comparison.qualities() }
        val quality = qualities.find { it.targetScore() == score } ?: qualities.first()
        val question = model.question
        BoxWithConstraints(Modifier.padding(padding).fillMaxSize()) {
            // the remaining part is for the photo, also with a large font
            val maxControls = maxHeight * MAX_CONTROLS
            Column(Modifier.fillMaxSize().padding(horizontal = 16.dp), Arrangement.spacedBy(4.dp)) {
                // the current choices are always visible, and there is more space for the photo than with one button for each
                FlowRow(Modifier.fillMaxWidth(), Arrangement.spacedBy(8.dp)) {
                    if (question == null)
                        ChoiceMenu(qualityName(quality), "compareMenu") { close ->
                            for (choice in qualities)
                                Choice(qualityName(choice), "compare${choice.targetScore()}", choice == quality) {
                                    score = choice.targetScore()
                                    close()
                                }
                            Choice(stringResource(R.string.quality_own_enter), "compareOwn", false) {
                                entering = true
                                close()
                            }
                        }
                    ChoiceMenu("${zoom * 100}%", "zoomMenu") { close ->
                        for (factor in listOf(1, 2, 4))
                            Choice("${factor * 100}%", "zoom$factor", zoom == factor) {
                                zoom = factor
                                close()
                            }
                    }
                    ChoiceMenu(stringResource(if (sideBySide) R.string.side_by_side else R.string.swap_in_place), "viewMenu") { close ->
                        Choice(stringResource(R.string.swap_in_place), "swapInPlace", !sideBySide) {
                            sideBySide = false
                            close()
                        }
                        Choice(stringResource(R.string.side_by_side), "sideBySide", sideBySide) {
                            sideBySide = true
                            close()
                        }
                    }
                }
                val photo = photos[if (question != null) question.pair().photo() else index.coerceIn(photos.indices)]
                val shownQuality = question?.pair()?.quality() ?: quality
                val result = photo.versions()[shownQuality]
                Box(Modifier.weight(1f).fillMaxWidth(), Alignment.Center) {
                    if (result != null && result.isReduced) {
                        val first = stringResource(if (question == null) R.string.original else if (sideBySide) R.string.left else R.string.first)
                        val second = if (question == null) stringResource(R.string.reduced_to, shownQuality.targetScore())
                            else stringResource(if (sideBySide) R.string.right else R.string.second)
                        // the position remains when changing the target, except in a test
                        ComparisonView(ComparedVersions(photo, result, question?.originalFirst() ?: true, first, second),
                            question ?: photo.id(), zoom, sideBySide, Modifier.fillMaxSize())
                    } else
                        Muted(reason(photo, result?.outcome(), comparison.isRunning), Modifier.testTag("notCompared"))
                }
                if (question != null)
                    Test(model, sideBySide, zoom, Modifier.heightIn(max = maxControls).verticalScroll(rememberScrollState()))
                else
                    Column(Modifier.heightIn(max = maxControls).verticalScroll(rememberScrollState()).padding(bottom = 8.dp), Arrangement.spacedBy(4.dp)) {
                        Results(comparison, photo, quality, model.summary)
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            if (photos.size > 1)
                                OutlinedButton(onClick = { index = (index + 1) % photos.size }) { Text(stringResource(R.string.next_photo)) }
                            OutlinedButton(onClick = choosePhotos) { Text(stringResource(R.string.more_photos)) }
                            OutlinedButton(onClick = model::startTest, Modifier.testTag("blindTest"), remember(version) { comparison.pairs().isNotEmpty() }) {
                                Text(stringResource(R.string.blind_test))
                            }
                            Button(onClick = {
                                model.close()
                                onChosen(quality)
                            }, Modifier.testTag("useQuality")) { Text(stringResource(R.string.use_quality)) }
                        }
                    }
            }
        }
        if (entering)
            OwnTargetDialog(qualities.find { it.isOwnTarget }, stringResource(R.string.compare), { entering = false }) {
                entering = false
                comparison.setOwnTarget(it)
                score = it.targetScore()
            }
    }
}

/** How much of the height can be used by the controls below the photo. The others are reached by scrolling. */
private const val MAX_CONTROLS = .45f

@Composable
private fun saving(original: Long, reduced: Long): String {
    val ui = LocalUi.current
    return stringResource(R.string.space_saved, size(ui.app, original), size(ui.app, reduced),
        PhotoComparisonAppCtrl.saving(original, reduced))
}

/** The sizes, the progress, and the result of the last test. */
@Composable
private fun Results(comparison: PhotoComparisonAppCtrl, photo: ComparedPhoto, quality: PhotoQuality, summary: List<Summary>) {
    for (line in summary)
        Text(stringResource(R.string.blind_test_result, line.quality().targetScore(), line.zoom() * 100, line.right(),
            line.wrong(), line.cannotTell()), Modifier.testTag("blindTestResult"))
    photo.versions()[quality]?.takeIf { it.isReduced }?.let {
        Text(saving(photo.size(), it.size()), Modifier.testTag("spaceSaved"))
        if (photo.isConverted)
            Muted(stringResource(R.string.compared_converted))
    }
    val total = comparison.total(quality)
    if (total.photos() > 1)
        Muted(pluralStringResource(R.plurals.all_photos_saved, total.photos(), total.photos(), saving(total.original(), total.reduced())))
    if (comparison.isRunning || comparison.isIncomplete)
        ComparisonProgress(comparison)
    else
        Muted(stringResource(R.string.comparison_not_added))
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Test(model: PhotoComparisonModel, sideBySide: Boolean, zoom: Int, modifier: Modifier) =
    Column(modifier.padding(bottom = 8.dp), Arrangement.spacedBy(4.dp)) {
        Text(stringResource(R.string.which_is_original, model.answered + 1, model.questions), Modifier.testTag("blindTestQuestion"))
        if (!sideBySide)
            Muted(stringResource(R.string.tap_to_swap))
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = { model.answer(Answer.FIRST, zoom) }, Modifier.testTag("answerFirst")) {
                Text(stringResource(if (sideBySide) R.string.left else R.string.first))
            }
            OutlinedButton(onClick = { model.answer(Answer.SECOND, zoom) }) {
                Text(stringResource(if (sideBySide) R.string.right else R.string.second))
            }
            OutlinedButton(onClick = { model.answer(Answer.CANNOT_TELL, zoom) }, Modifier.testTag("answerCannotTell")) {
                Text(stringResource(R.string.cannot_tell))
            }
            TextButton(onClick = model::endTest) { Text(stringResource(R.string.end_test)) }
        }
    }

/** Why there is nothing to compare. */
@Composable
private fun reason(photo: ComparedPhoto, outcome: Outcome?, running: Boolean): String = stringResource(when {
    photo.problem() == Problem.UNSUPPORTED -> R.string.compare_unsupported
    photo.problem() == Problem.FAILED -> R.string.compare_failed
    photo.problem() != null -> R.string.compare_unreadable
    outcome == null -> if (running) R.string.reducing_photo else R.string.not_reduced_yet
    outcome == Outcome.NOT_ENOUGH_SAVED -> R.string.unchanged_saving
    outcome == Outcome.ALREADY_REDUCED -> R.string.unchanged_already
    outcome == Outcome.NEVER_REDUCED -> R.string.unchanged_never
    outcome == Outcome.INCOMPLETE -> R.string.unchanged_incomplete
    outcome == Outcome.TOO_SMALL -> R.string.unchanged_small
    outcome == Outcome.TOO_LARGE -> R.string.unchanged_large
    outcome == Outcome.TARGET_NOT_REACHED -> R.string.unchanged_target
    else -> R.string.unchanged_failed
})
