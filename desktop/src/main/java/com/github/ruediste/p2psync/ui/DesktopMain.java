package com.github.ruediste.p2psync.ui;

import java.awt.GraphicsEnvironment;
import java.io.IOException;
import java.net.NetworkInterface;
import java.net.SocketException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import com.github.ruediste.p2psync.device.Device;
import com.github.ruediste.p2psync.photo.DesktopPhotoSource;
import com.github.ruediste.p2psync.device.NetworkConfig;
import com.github.ruediste.p2psync.storage.NewerVersionException;
import com.github.ruediste.p2psync.ui.driver.SwingDriveServer;

import javax.swing.JOptionPane;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Starts the single-window desktop application and the SwingDrive bridge. */
public final class DesktopMain {
    private static final Logger LOG = LoggerFactory.getLogger(DesktopMain.class);
    private static final int DEFAULT_DRIVE_PORT = 9222;
    private static final String DEFAULT_DEVICE_DB = "device.db";

    private DesktopMain() {
    }

    public static void main(String[] args) {
        Options options;
        try {
            options = parse(args);
        } catch (IllegalArgumentException error) {
            System.err.println(error.getMessage());
            printUsage();
            System.exit(2);
            return;
        }
        if (options == null)
            return;

        LogFile.start(options.deviceDb());
        LOG.info("Started using Java {}", Runtime.version().feature());
        // including those of the user interface
        Thread.setDefaultUncaughtExceptionHandler((thread, error) -> LOG.error("An error was not handled", error));

        Device device = new Device();
        DesktopPhotoSource photoSource = DesktopPhotoSource.create();
        device.photoContents.setSource(photoSource);
        var migration = new MigrationWindow();
        device.migrating.addListener(migration::show);
        try {
            device.start(options.deviceDb());
        } catch (RuntimeException error) {
            migration.close();
            System.err.println("Could not open the device database " + options.deviceDb() + ": " + error);
            LOG.error("Could not open the device database", error);
            if (error instanceof NewerVersionException && !GraphicsEnvironment.isHeadless())
                JOptionPane.showMessageDialog(null, error.getMessage(), "P2P Sync", JOptionPane.ERROR_MESSAGE);
            device.close();
            System.exit(1);
            return;
        }

        migration.close();

        AtomicReference<SwingDriveServer> drive = new AtomicReference<>();
        AtomicReference<DesktopApp> desktopApp = new AtomicReference<>();
        AtomicBoolean stopping = new AtomicBoolean();
        Runnable cleanup = () -> {
            if (!stopping.compareAndSet(false, true))
                return;
            SwingDriveServer server = drive.getAndSet(null);
            if (server != null) {
                try {
                    server.close();
                } catch (RuntimeException error) {
                    System.err.println("Could not stop SwingDrive: " + error.getMessage());
                }
            }
            DesktopApp app = desktopApp.getAndSet(null);
            if (app != null)
                app.dispose();
            // ends conversions, which would delay closing the device
            photoSource.close();
            try {
                device.close();
            } catch (RuntimeException error) {
                System.err.println("Could not close the device: " + error.getMessage());
            }
        };
        Runtime.getRuntime().addShutdownHook(new Thread(cleanup, "p2p-sync-shutdown-hook"));

        DesktopApp app = new DesktopApp(device, () -> {
            Thread shutdown = new Thread(() -> {
                try {
                    cleanup.run();
                } finally {
                    System.exit(0);
                }
            }, "p2p-sync-shutdown");
            shutdown.setDaemon(false);
            shutdown.start();
        }, DesktopMain::isConnected);
        desktopApp.set(app);

        if (options.drivePort() != null) {
            try {
                SwingDriveServer server = SwingDriveServer.start(options.drivePort(), app::frame,
                        app::saveInput);
                drive.set(server);
                System.out.println("SwingDrive: http://127.0.0.1:" + server.port() + "/");
            } catch (IOException error) {
                System.err.println("Could not start SwingDrive on port " + options.drivePort() + ": "
                        + error.getMessage());
                cleanup.run();
                System.exit(1);
                return;
            }
        }

        app.showWindow();

        // the folders page shows if this fails
        Thread.ofPlatform().daemon().name("p2p-sync-mount").start(() -> {
            try {
                app.folderMount.start();
            } catch (RuntimeException error) {
                if (!stopping.get())
                    System.err.println("Could not mount the folders: " + error);
            }
        });

        if (options.network()) {
            // starting the discovery takes a moment
            Thread.ofPlatform().daemon().name("p2p-sync-network-start").start(() -> {
                try {
                    device.startNetwork(NetworkConfig.localNetwork());
                } catch (RuntimeException error) {
                    if (!stopping.get()) {
                        System.err.println("Could not start the network: " + error.getMessage());
                        app.reportStatus("Could not start the network: " + error.getMessage());
                    }
                }
            });
        }
    }

    /** Whether there is an address other devices could reach. */
    private static boolean isConnected() {
        try {
            return NetworkInterface.networkInterfaces().filter(network -> {
                try {
                    return network.isUp() && !network.isLoopback();
                } catch (SocketException e) {
                    return false;
                }
            }).flatMap(NetworkInterface::inetAddresses).anyMatch(address -> !address.isLinkLocalAddress());
        } catch (SocketException e) {
            return false;
        }
    }

    private record Options(Integer drivePort, String deviceDb, boolean network) {
    }

    private static Options parse(String[] args) {
        Integer drivePort = null;
        String deviceDb = null;
        boolean network = true;
        for (int index = 0; index < args.length; index++) {
            String argument = args[index];
            if (argument.equals("-h") || argument.equals("--help")) {
                printUsage();
                return null;
            }
            if (argument.equals("--drive") || argument.equals("--drive-port")) {
                if (index + 1 < args.length && isPort(args[index + 1])) {
                    drivePort = parsePort(args[++index]);
                } else if (argument.equals("--drive")) {
                    drivePort = DEFAULT_DRIVE_PORT;
                } else {
                    throw new IllegalArgumentException("--drive-port requires a port number");
                }
            } else if (argument.startsWith("--drive=") || argument.startsWith("--drive-port=")) {
                drivePort = parsePort(argument.substring(argument.indexOf('=') + 1));
            } else if (argument.equals("--no-network")) {
                network = false;
            } else if (argument.startsWith("-")) {
                throw new IllegalArgumentException("Unknown option " + argument);
            } else if (deviceDb == null) {
                deviceDb = argument;
            } else {
                throw new IllegalArgumentException("Unexpected argument " + argument);
            }
        }
        return new Options(drivePort, deviceDb == null ? DEFAULT_DEVICE_DB : deviceDb, network);
    }

    private static boolean isPort(String value) {
        try {
            parsePort(value);
            return true;
        } catch (IllegalArgumentException error) {
            return false;
        }
    }

    private static int parsePort(String value) {
        try {
            int port = Integer.parseInt(value);
            if (port < 0 || port > 65535)
                throw new NumberFormatException();
            return port;
        } catch (NumberFormatException error) {
            throw new IllegalArgumentException("Invalid port: " + value);
        }
    }

    private static void printUsage() {
        System.out.println("""
                Usage: p2p-sync [options] [DEVICE_DB]

                DEVICE_DB                Device database file (default device.db)

                --no-network           Do not connect to other devices

                Development server options:
                  --drive[=PORT]       Start the SwingDrive UI/web bridge (default 9222)
                  --drive-port PORT    Start the SwingDrive UI/web bridge on PORT (0 = random)
                  -h, --help           Show this help
                """);
    }
}
