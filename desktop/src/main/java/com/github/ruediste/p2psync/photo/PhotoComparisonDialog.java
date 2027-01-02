package com.github.ruediste.p2psync.photo;

import java.awt.BorderLayout;
import java.awt.Dimension;
import java.awt.GraphicsEnvironment;
import java.awt.Window;
import java.awt.event.KeyEvent;
import java.awt.event.WindowAdapter;
import java.awt.event.WindowEvent;
import java.io.File;
import java.io.IOException;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.function.Consumer;
import java.util.stream.Collectors;

import javax.swing.Box;
import javax.swing.JButton;
import javax.swing.JComboBox;
import javax.swing.JComponent;
import javax.swing.JDialog;
import javax.swing.JFileChooser;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.JProgressBar;
import javax.swing.JTextField;
import javax.swing.KeyStroke;
import javax.swing.SwingUtilities;
import javax.swing.border.EmptyBorder;

import com.github.ruediste.p2psync.photo.BlindTest.Answer;
import com.github.ruediste.p2psync.photo.ComparisonCanvas.Content;
import com.github.ruediste.p2psync.photo.PhotoComparisonAppCtrl.ComparedPhoto;
import com.github.ruediste.p2psync.ui.Background;
import com.github.ruediste.p2psync.ui.Theme;
import com.github.ruediste.p2psync.ui.WrappingRow;
import com.github.ruediste.p2psync.ui.WrappingText;

/**
 * Compares photos of the user with their reduced versions, before choosing the quality. The
 * photos are not added to the library.
 */
final class PhotoComparisonDialog extends JDialog {
    private static final long serialVersionUID = 1L;
    private static final int[] ZOOMS = { 1, 2, 4 };
    /** All controls are visible, and there is enough space for a part of the photo. */
    private static final Dimension MINIMUM = new Dimension(500, 560);
    /** Of the list with the names of the photos. */
    private static final int MAX_NAME_WIDTH = 260;
    private static final int PROGRESS_STEPS = 1000;

    /** @param id which remains selected while the text changes */
    private record Item<T>(T id, String text) {
        @Override
        public String toString() {
            return text;
        }
    }

    private final transient PhotoComparisonAppCtrl comparison;
    private final transient Consumer<PhotoQuality> onChosen;
    private final ComparisonCanvas canvas = new ComparisonCanvas();
    private final JComboBox<Item<Integer>> photo = new JComboBox<>() {
        private static final long serialVersionUID = 1L;

        @Override
        public Dimension getPreferredSize() {
            var size = super.getPreferredSize();
            return new Dimension(Math.min(size.width, MAX_NAME_WIDTH), size.height);
        }
    };
    private final JComboBox<Item<PhotoQuality>> quality = new JComboBox<>();
    private final JComboBox<String> zoom = new JComboBox<>();
    private final JComboBox<String> view = new JComboBox<>(new String[] { "Swap in place", "Side by side" });
    private final JTextField target = Theme.textField(4);
    private final JLabel targetProblem = Theme.muted(" ");
    private final JLabel progress = Theme.muted("Choose photos from this computer. They are only used for comparing.");
    private final JProgressBar progressBar = new JProgressBar(0, PROGRESS_STEPS);
    private final JButton cancel = Theme.secondaryButton("Cancel");
    private final WrappingText text = new WrappingText(Theme.BODY);
    private final JLabel total = Theme.muted(" ");
    private final JButton add = Theme.secondaryButton("Choose photos …");
    private final JPanel choices = new WrappingRow(8);
    private final JPanel answers = new WrappingRow(8);
    private final JButton first = Theme.secondaryButton("First");
    private final JButton second = Theme.secondaryButton("Second");
    private final JButton startTest = Theme.secondaryButton("Blind test");
    private final JButton use = Theme.primaryButton("Use this quality");
    /** {@code null} while no test is running. */
    private transient BlindTest test;
    /** What is shown, to only change the canvas if necessary. */
    private transient Object shown;
    private int shownPhoto = -1;
    private boolean updating;

    /**
     * @param source   has to support reducing photos
     * @param onChosen called on the EDT if the user chooses a quality
     */
    PhotoComparisonDialog(Window owner, PhotoSource source, PhotoQuality current, Consumer<PhotoQuality> onChosen)
            throws IOException {
        super(owner, "Compare the quality");
        comparison = new PhotoComparisonAppCtrl(source, TemporaryDirectory.create(TemporaryDirectory.defaultParent()));
        this.onChosen = onChosen;
        setName("photoComparison");
        setDefaultCloseOperation(DISPOSE_ON_CLOSE);
        addWindowListener(new WindowAdapter() {
            @Override
            public void windowClosed(WindowEvent event) {
                comparison.close();
            }
        });
        if (current.isOwnTarget()) {
            comparison.setOwnTarget(current);
            target.setText(Integer.toString(current.targetScore()));
        }

        add.setName("comparisonAdd");
        add.addActionListener(event -> add());
        photo.setName("comparisonPhoto");
        photo.addActionListener(event -> selectionChanged());
        quality.setName("comparisonQuality");
        quality.addActionListener(event -> selectionChanged());
        for (int factor : ZOOMS)
            zoom.addItem(factor * 100 + "%");
        zoom.setName("comparisonZoom");
        zoom.addActionListener(event -> canvas.setZoom(ZOOMS[zoom.getSelectedIndex()]));
        view.setName("comparisonView");
        view.addActionListener(event -> {
            canvas.setSideBySide(isSideBySide());
            update();
        });
        JPanel top = new WrappingRow(8, add, photo, quality, zoom, view);
        top.setBorder(new EmptyBorder(12, 16, 8, 16));

        canvas.setName("comparisonCanvas");
        text.setName("comparisonText");
        total.setName("comparisonTotal");
        progress.setName("comparisonProgress");
        progressBar.setName("comparisonProgressBar");
        progressBar.setVisible(false);
        cancel.setName("comparisonCancel");
        cancel.setVisible(false);
        cancel.addActionListener(event -> {
            if (comparison.isRunning())
                comparison.cancel();
            else
                comparison.resume();
        });

        addAnswer(first, "comparisonFirst", Answer.FIRST);
        addAnswer(second, "comparisonSecond", Answer.SECOND);
        addAnswer(Theme.secondaryButton("Can't tell"), "comparisonCannotTell", Answer.CANNOT_TELL);
        var end = Theme.ghostButton("End the test");
        end.setName("comparisonEndTest");
        end.addActionListener(event -> endTest());
        answers.add(end);
        answers.setVisible(false);

        use.setName("comparisonUse");
        use.addActionListener(event -> use());
        startTest.setName("comparisonTest");
        startTest.setToolTipText("Find the original without knowing which version you see");
        startTest.addActionListener(event -> startTest());
        target.setName("comparisonTarget");
        target.addActionListener(event -> compareTarget());
        var compareTarget = Theme.secondaryButton("Compare");
        compareTarget.setName("comparisonAddTarget");
        compareTarget.addActionListener(event -> compareTarget());
        targetProblem.setName("comparisonTargetProblem");
        choices.add(use);
        choices.add(startTest);
        // not separated when breaking the line
        JPanel own = Theme.row(4);
        own.add(Theme.muted("Own target:"));
        own.add(target);
        own.add(compareTarget);
        choices.add(own);
        choices.add(targetProblem);

        JPanel progressRow = new WrappingRow(8, progress, cancel);
        JPanel bottom = Theme.column();
        bottom.setBorder(new EmptyBorder(8, 16, 12, 16));
        for (JComponent component : List.of(text, total, progressBar, progressRow, answers, choices)) {
            component.setAlignmentX(LEFT_ALIGNMENT);
            bottom.add(component);
            bottom.add(Box.createVerticalStrut(6));
        }
        JPanel panel = new JPanel(new BorderLayout());
        panel.setBackground(Theme.PAPER);
        panel.add(top, BorderLayout.NORTH);
        panel.add(canvas, BorderLayout.CENTER);
        panel.add(bottom, BorderLayout.SOUTH);
        setContentPane(panel);
        getRootPane().registerKeyboardAction(event -> dispose(), KeyStroke.getKeyStroke(KeyEvent.VK_ESCAPE, 0),
                JComponent.WHEN_IN_FOCUSED_WINDOW);
        update();
        pack();
        setMinimumSize(MINIMUM);
        var screen = GraphicsEnvironment.getLocalGraphicsEnvironment().getMaximumWindowBounds();
        setSize(Math.min(getWidth(), screen.width), Math.min(getHeight(), screen.height));
        setLocationRelativeTo(owner);
        comparison.changed.addListener(event -> SwingUtilities.invokeLater(this::update));
    }

    private void addAnswer(JButton button, String name, Answer answer) {
        button.setName(name);
        button.addActionListener(event -> {
            test.answer(answer, canvas.zoom());
            if (test.question() == null)
                endTest();
            else
                update();
        });
        answers.add(button);
    }

    private boolean isSideBySide() {
        return view.getSelectedIndex() == 1;
    }

    private void add() {
        var chooser = new JFileChooser();
        chooser.setDialogTitle("Choose photos");
        chooser.setMultiSelectionEnabled(true);
        if (chooser.showDialog(this, "Compare") != JFileChooser.APPROVE_OPTION)
            return;
        var selected = Arrays.stream(chooser.getSelectedFiles()).map(File::toPath).toList();
        Background.run(() -> PhotoImporter.find(selected), comparison::add,
                error -> progress.setText("The photos could not be read."));
    }

    private void compareTarget() {
        var own = PhotoQuality.parseTarget(target.getText());
        targetProblem.setText(own.isPresent() ? " "
                : "Enter a number from " + PhotoQuality.MIN_SCORE + " to " + PhotoQuality.MAX_SCORE + ".");
        if (own.isEmpty())
            return;
        comparison.setOwnTarget(own.get());
        update();
        select(quality, own.get());
        selectionChanged();
    }

    private void use() {
        onChosen.accept(selectedQuality());
        dispose();
    }

    // ------------------------------------------------------------------
    // Blind test
    // ------------------------------------------------------------------

    private void startTest() {
        test = new BlindTest(comparison.pairs(), new Random());
        shown = null;
        update();
        canvas.requestFocusInWindow();
    }

    private void endTest() {
        var summary = test.summary();
        test = null;
        shown = null;
        update();
        if (!summary.isEmpty())
            text.setText(summary.stream().map(PhotoTexts::summary).collect(Collectors.joining("\n")));
    }

    // ------------------------------------------------------------------
    // Showing the state
    // ------------------------------------------------------------------

    private static <T> T selected(JComboBox<Item<T>> box) {
        var item = box.getItemAt(box.getSelectedIndex());
        return item == null ? null : item.id;
    }

    private PhotoQuality selectedQuality() {
        return selected(quality);
    }

    private static <T> void select(JComboBox<Item<T>> box, T id) {
        for (int i = 0; i < box.getItemCount(); i++)
            if (box.getItemAt(i).id.equals(id))
                box.setSelectedIndex(i);
    }

    /** Keeps the selection. */
    private static <T> void setItems(JComboBox<Item<T>> box, List<Item<T>> items) {
        boolean unchanged = box.getItemCount() == items.size();
        for (int i = 0; unchanged && i < items.size(); i++)
            unchanged = box.getItemAt(i).equals(items.get(i));
        if (unchanged)
            return;
        T selected = selected(box);
        box.removeAllItems();
        items.forEach(box::addItem);
        if (selected != null)
            select(box, selected);
    }

    private void selectionChanged() {
        if (!updating)
            update();
    }

    private void update() {
        updating = true;
        setItems(photo, comparison.photos().stream().map(value -> new Item<>(value.id(), PhotoTexts.shortName(value.name()))).toList());
        setItems(quality, comparison.qualities().stream().map(value -> new Item<>(value, PhotoTexts.quality(value))).toList());
        updating = false;
        boolean running = comparison.isRunning(), incomplete = comparison.isIncomplete();
        int count = comparison.count();
        if (count > 0)
            progress.setText(running ? activity() + ": " + comparison.completed() + " of " + count + " completed"
                    : incomplete ? "Cancelled, " + comparison.completed() + " of " + count + " completed"
                            : "Nothing is added to your photos.");
        progressBar.setVisible(running);
        progressBar.setValue((int) (PROGRESS_STEPS * comparison.progress()));
        cancel.setText(running ? "Cancel" : "Continue");
        cancel.setVisible(running || incomplete);

        boolean testing = test != null;
        photo.setVisible(count > 0 && !testing);
        for (var component : List.of(add, quality))
            component.setVisible(!testing);
        answers.setVisible(testing);
        choices.setVisible(!testing);
        // showing the sizes would reveal what is compared
        total.setVisible(!testing);
        startTest.setEnabled(!comparison.pairs().isEmpty());
        first.setText(isSideBySide() ? "Left" : "First");
        second.setText(isSideBySide() ? "Right" : "Second");
        if (testing)
            showQuestion();
        else
            showSelected();
    }

    private String activity() {
        var current = comparison.current();
        if (current == null)
            return "Reducing the photos";
        String name = PhotoTexts.shortName(current.name());
        return current.quality() == null ? "Reading " + name
                : "Reducing " + name + " to " + current.quality().targetScore();
    }

    private void showQuestion() {
        var question = test.question();
        var compared = comparison.photos().get(question.pair().photo());
        text.setText("Which one is the original? Question " + (test.answered() + 1) + " of " + test.count()
                + (isSideBySide() ? "" : ". Click the photo or press the space bar to swap."));
        show(compared, question.pair().quality(), question.originalFirst(), isSideBySide() ? "Left" : "First",
                isSideBySide() ? "Right" : "Second", question);
    }

    private void showSelected() {
        var photos = comparison.photos();
        var id = selected(photo);
        var chosen = selectedQuality();
        var sum = comparison.total(chosen);
        total.setText(sum.photos() < 2 ? " "
                : "All " + sum.photos() + " photos: " + PhotoTexts.saving(sum.original(), sum.reduced()));
        if (id == null) {
            text.setText(" ");
            return;
        }
        var compared = photos.get(id);
        photo.setToolTipText(Theme.escape(compared.name()));
        var version = compared.versions().get(chosen);
        text.setText(compared.problem() != null ? PhotoTexts.problem(compared)
                : version == null ? (comparison.isRunning() ? "Reducing this photo …" : "This photo has not been reduced yet.")
                        : !version.isReduced() ? PhotoTexts.unchanged(version.outcome())
                                : PhotoTexts.saving(compared.size(), version.size())
                                        + (compared.isConverted() ? ". Compared with the photo converted to JPEG." : "")
                                        + (isSideBySide() ? "" : ". Click the photo or press the space bar to swap."));
        show(compared, chosen, true, "Original", "Reduced to " + chosen.targetScore(), List.of(id, chosen));
    }

    private void show(ComparedPhoto compared, PhotoQuality chosen, boolean originalFirst, String firstLabel,
            String secondLabel, Object key) {
        var version = compared.versions().get(chosen);
        boolean comparable = version != null && version.isReduced();
        var state = comparable ? List.of(key, firstLabel) : null;
        if (state != null && state.equals(shown))
            return;
        // each question starts at the worst part, which also depends on the quality
        boolean keepPosition = test == null && shown != null && shownPhoto == compared.id();
        canvas.show(comparable ? new Content(compared, version, originalFirst, firstLabel, secondLabel) : null, keepPosition);
        if (comparable)
            shownPhoto = compared.id();
        shown = state;
    }
}
