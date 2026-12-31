package com.github.ruediste.p2psync.photo;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

import javax.swing.JFileChooser;
import javax.swing.JOptionPane;
import javax.swing.Timer;

import com.github.ruediste.p2psync.photo.PhotoService.AddObserver;
import com.github.ruediste.p2psync.photo.PhotoService.AddResult;
import com.github.ruediste.p2psync.photo.PhotoService.PhotoFile;
import com.github.ruediste.p2psync.profile.ProfileActions;
import com.github.ruediste.p2psync.ui.Background;
import com.github.ruediste.p2psync.ui.Theme;

/** Copies files of the computer into a library. The files are not changed. */
final class PhotoImporter {
    private final ProfileActions actions;

    PhotoImporter(ProfileActions actions) {
        this.actions = actions;
    }

    /** A file on the computer. */
    private record DiskFile(Path path, long size, long modifiedAt) implements PhotoFile {
        @Override
        public String name() {
            return path.getFileName().toString();
        }

        @Override
        public InputStream open() throws IOException {
            return Files.newInputStream(path);
        }
    }

    /** All files in the directories, except for the hidden ones. */
    static List<PhotoFile> find(List<Path> selected) throws IOException {
        var result = new ArrayList<PhotoFile>();
        for (var start : selected) {
            Files.walkFileTree(start, new SimpleFileVisitor<>() {
                private boolean isHidden(Path path) {
                    return !path.equals(start) && path.getFileName().toString().startsWith(".");
                }

                @Override
                public FileVisitResult preVisitDirectory(Path directory, BasicFileAttributes attributes) {
                    return isHidden(directory) ? FileVisitResult.SKIP_SUBTREE : FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) throws IOException {
                    // a link which was selected is followed, others could lead to the same files again
                    var target = file.equals(start) ? Files.readAttributes(file, BasicFileAttributes.class) : attributes;
                    if (target.isRegularFile() && !isHidden(file))
                        result.add(new DiskFile(file, target.size(), target.lastModifiedTime().toMillis()));
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFileFailed(Path file, IOException error) throws IOException {
                    if (file.equals(start))
                        throw error;
                    return FileVisitResult.CONTINUE;
                }
            });
        }
        return result;
    }

    private record Imported(List<AddResult> results, Set<String> missingLibraries) {
        int count(AddResult... wanted) {
            var set = Set.of(wanted);
            return (int) results.stream().filter(set::contains).count();
        }
    }

    void importFiles(PhotoCollection photos) {
        var chooser = new JFileChooser();
        chooser.setDialogTitle("Import photos and videos");
        chooser.setFileSelectionMode(JFileChooser.FILES_AND_DIRECTORIES);
        chooser.setMultiSelectionEnabled(true);
        if (chooser.showDialog(actions.frame(), "Import") != JFileChooser.APPROVE_OPTION)
            return;
        var selected = java.util.Arrays.stream(chooser.getSelectedFiles()).map(java.io.File::toPath).toList();
        var dialog = new ProgressDialog(actions.frame(), "Importing", "importProgress", "Looking for files …");
        // converting a video can take long
        var cancelConversion = new Timer(200, event -> {
            if (dialog.isCancelled() && actions.device.photoContents.source() instanceof DesktopPhotoSource source)
                source.cancelConversion();
        });
        cancelConversion.start();
        Background.run(() -> {
            var files = find(selected);
            var missing = new TreeSet<String>();
            var results = actions.device.photos.add(photos, files, true, new AddObserver() {
                @Override
                public void progress(int added, boolean waiting) {
                    dialog.show(waiting ? added + " of " + files(files.size()) + ". Waiting for another device to store them …"
                            : added + " of " + files(files.size()));
                }

                @Override
                public boolean isCancelled() {
                    return dialog.isCancelled();
                }

                @Override
                public void missingLibraries(Set<String> libraries) {
                    missing.addAll(libraries);
                }
            });
            return new Imported(results, missing);
        }, result -> {
            cancelConversion.stop();
            dialog.dispose();
            if (!dialog.isCancelled())
                report(result, photos.isLibrary() ? "library" : "album");
        }, error -> {
            cancelConversion.stop();
            dialog.dispose();
            actions.reportError("Could not import the files", error);
        });
        dialog.setVisible(true);
    }

    private static String files(int count) {
        return count == 1 ? "1 file" : count + " files";
    }

    private void report(Imported imported, String place) {
        var lines = new ArrayList<String>();
        int added = imported.count(AddResult.ADDED);
        int present = imported.count(AddResult.PRESENT);
        int missing = imported.count(AddResult.MISSING_LIBRARY);
        int unsupported = imported.count(AddResult.UNSUPPORTED);
        int unreadable = imported.count(AddResult.UNREADABLE, AddResult.FAILED);
        int noSpace = imported.count(AddResult.NO_SPACE);
        lines.add("<b>" + files(added) + " imported.</b>");
        if (present > 0)
            lines.add(files(present) + (present == 1 ? " was" : " were") + " already in the " + place + ".");
        if (missing > 0) {
            lines.add(files(missing) + " could not be imported, as something is not installed on this computer:");
            for (String library : imported.missingLibraries)
                lines.add("&nbsp;&nbsp;• " + Theme.escape(library));
            lines.add("Install it and import the files again.");
        }
        if (unsupported > 0)
            lines.add(files(unsupported) + (unsupported == 1 ? " has" : " have") + " a format which is not supported.");
        if (unreadable > 0)
            lines.add(files(unreadable) + " could not be read.");
        if (noSpace > 0)
            lines.add("There is not enough space for " + files(noSpace) + ".");
        JOptionPane.showMessageDialog(actions.frame(), "<html>" + String.join("<br>", lines) + "</html>", "Importing",
                missing + unsupported + unreadable + noSpace == 0 ? JOptionPane.INFORMATION_MESSAGE
                        : JOptionPane.WARNING_MESSAGE);
    }
}
