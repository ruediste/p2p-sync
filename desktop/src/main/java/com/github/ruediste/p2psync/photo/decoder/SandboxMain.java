package com.github.ruediste.p2psync.photo.decoder;

import static com.github.ruediste.p2psync.photo.decoder.NativeLibrary.INT;
import static com.github.ruediste.p2psync.photo.decoder.NativeLibrary.LONG;
import static com.github.ruediste.p2psync.photo.decoder.NativeLibrary.POINTER;

import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemoryLayout;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.StructLayout;
import java.lang.foreign.ValueLayout;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;

/**
 * Restricts itself and is then replaced by another program, which inherits the
 * restrictions: Landlock limits the access to files, seccomp prevents connections to
 * other programs, and the memory is limited. The restrictions only apply to the current
 * thread, so this cannot be done by the program itself.
 */
public final class SandboxMain {
    /** Landlock is not supported by the kernel, or not enabled. */
    static final int NOT_SUPPORTED = 3;

    private static final Linker LINKER = Linker.nativeLinker();
    private static final StructLayout ERRNO = Linker.Option.captureStateLayout();

    // of Landlock, the same for all architectures
    private static final int LANDLOCK_CREATE_RULESET = 444;
    private static final int LANDLOCK_ADD_RULE = 445;
    private static final int LANDLOCK_RESTRICT_SELF = 446;
    private static final long EXECUTE = 1;
    private static final long WRITE_FILE = 1 << 1;
    private static final long READ_FILE = 1 << 2;
    private static final long READ_DIRECTORY = 1 << 3;
    /** Everything known by the first version. */
    private static final long ACCESS_1 = (1 << 13) - 1;
    private static final long REFER = 1 << 13;
    private static final long TRUNCATE = 1 << 14;
    private static final long DEVICE_CONTROL = 1 << 15;
    private static final long NETWORK = 3;
    /** Abstract sockets and signals. */
    private static final long SCOPE = 3;

    private static final int SET_NO_NEW_PRIVILEGES = 38;
    private static final int SET_SECCOMP = 22;
    private static final int SECCOMP_FILTER = 2;
    private static final int LIMIT_DATA = 2;
    private static final int LIMIT_CORE = 4;
    private static final long MAX_DATA_BYTES = 4L << 30;

    private static final List<String> READABLE = List.of("/usr", "/lib", "/lib64", "/bin", "/etc", "/nix/store",
            "/gnu/store", "/proc", "/sys/devices/system/cpu", "/sys/fs/cgroup");
    private static final List<String> DEVICES = List.of("/dev/null", "/dev/zero", "/dev/random", "/dev/urandom");

    private SandboxMain() {
    }

    private static final class SystemCallException extends RuntimeException {
        private static final long serialVersionUID = 1L;

        SystemCallException(String name, int error) {
            super(name + " failed with error " + error);
        }
    }

    /**
     * @param args the directory which can be changed, the number of other paths which can be
     *             read, these paths, and then the program with its arguments
     */
    public static void main(String[] args) {
        int paths = Integer.parseInt(args[1]);
        var readable = Arrays.asList(args).subList(2, 2 + paths);
        var command = Arrays.asList(args).subList(2 + paths, args.length);
        try (var arena = Arena.ofConfined()) {
            int version = version(arena);
            if (version < 1)
                System.exit(NOT_SUPPORTED);
            limit(arena, LIMIT_DATA, MAX_DATA_BYTES);
            limit(arena, LIMIT_CORE, 0);
            call(arena, "prctl", 1, SET_NO_NEW_PRIVILEGES, 1L, 0L, 0L, 0L);
            restrictFiles(arena, version, Path.of(args[0]), readable);
            restrictConnections(arena);
            execute(arena, command);
        }
    }

    // ------------------------------------------------------------------
    // System calls
    // ------------------------------------------------------------------

    private static long call(Arena arena, String function, int fixedArguments, Object... arguments) {
        long result = tryCall(arena, function, fixedArguments, arguments);
        if (result < 0)
            throw new SystemCallException(function + " " + arguments[0], errno);
        return result;
    }

    private static int errno;

    private static long tryCall(Arena arena, String function, int fixedArguments, Object... arguments) {
        var layouts = Arrays.stream(arguments).map(argument -> argument instanceof Integer ? INT
                : argument instanceof Long ? LONG : POINTER).toArray(MemoryLayout[]::new);
        boolean isLong = function.equals("syscall");
        var descriptor = FunctionDescriptor.of(isLong ? LONG : INT, layouts);
        var state = arena.allocate(ERRNO);
        var options = arguments.length > fixedArguments
                ? new Linker.Option[] { Linker.Option.captureCallState("errno"),
                        Linker.Option.firstVariadicArg(fixedArguments) }
                : new Linker.Option[] { Linker.Option.captureCallState("errno") };
        var handle = LINKER.downcallHandle(LINKER.defaultLookup().findOrThrow(function), descriptor, options);
        var all = new Object[arguments.length + 1];
        all[0] = state;
        System.arraycopy(arguments, 0, all, 1, arguments.length);
        long result = ((Number) NativeLibrary.call(handle, all)).longValue();
        errno = state.get(INT, ERRNO.byteOffset(MemoryLayout.PathElement.groupElement("errno")));
        return result;
    }

    private static void limit(Arena arena, int resource, long value) {
        var limit = arena.allocate(LONG, 2);
        limit.setAtIndex(LONG, 0, value);
        limit.setAtIndex(LONG, 1, value);
        call(arena, "setrlimit", 2, resource, limit);
    }

    private static void execute(Arena arena, List<String> command) {
        var arguments = arena.allocate(POINTER.byteSize() * (command.size() + 1), 8);
        for (int i = 0; i < command.size(); i++)
            arguments.setAtIndex(ValueLayout.ADDRESS, i, arena.allocateFrom(command.get(i)));
        call(arena, "execv", 2, arena.allocateFrom(command.get(0)), arguments);
    }

    // ------------------------------------------------------------------
    // Landlock
    // ------------------------------------------------------------------

    private static int version(Arena arena) {
        return (int) tryCall(arena, "syscall", 1, (long) LANDLOCK_CREATE_RULESET, MemorySegment.NULL, 0L, 1L);
    }

    private static void restrictFiles(Arena arena, int version, Path directory, List<String> readable) {
        long handled = ACCESS_1 | (version >= 2 ? REFER : 0) | (version >= 3 ? TRUNCATE : 0)
                | (version >= 5 ? DEVICE_CONTROL : 0);
        var attributes = arena.allocate(LONG, 3);
        attributes.setAtIndex(LONG, 0, handled);
        attributes.setAtIndex(LONG, 1, version >= 4 ? NETWORK : 0);
        attributes.setAtIndex(LONG, 2, version >= 6 ? SCOPE : 0);
        // the size tells the kernel which fields are known
        long size = version >= 6 ? 24 : version >= 4 ? 16 : 8;
        int rules = (int) call(arena, "syscall", 1, (long) LANDLOCK_CREATE_RULESET, attributes, size, 0L);
        for (String path : READABLE)
            allow(arena, rules, Path.of(path), EXECUTE | READ_FILE | READ_DIRECTORY);
        for (String path : readable)
            allow(arena, rules, Path.of(path), EXECUTE | READ_FILE | READ_DIRECTORY);
        for (String path : DEVICES)
            allow(arena, rules, Path.of(path), READ_FILE | WRITE_FILE);
        allow(arena, rules, directory, handled & ~EXECUTE);
        call(arena, "syscall", 1, (long) LANDLOCK_RESTRICT_SELF, (long) rules, 0L);
    }

    private static void allow(Arena arena, int rules, Path path, long access) {
        if (!Files.exists(path))
            return;
        int pathOnly = 0x200000; // O_PATH
        int file = (int) call(arena, "open", 2, arena.allocateFrom(path.toString()), pathOnly);
        var rule = arena.allocate(12, 8);
        rule.set(LONG, 0, Files.isDirectory(path) ? access : access & (EXECUTE | READ_FILE | WRITE_FILE));
        rule.set(INT, 8, file);
        call(arena, "syscall", 1, (long) LANDLOCK_ADD_RULE, (long) rules, 1L, rule, 0L);
        call(arena, "close", 1, file);
    }

    // ------------------------------------------------------------------
    // Seccomp
    // ------------------------------------------------------------------

    /**
     * Landlock does not limit the access to the sockets of other programs, which could start
     * programs outside of the sandbox.
     */
    private static void restrictConnections(Arena arena) {
        boolean x86 = System.getProperty("os.arch").equals("amd64");
        if (!x86 && !System.getProperty("os.arch").equals("aarch64"))
            System.exit(NOT_SUPPORTED);
        int architecture = x86 ? 0xC000003E : 0xC00000B7;
        int socket = x86 ? 41 : 198;
        int load = 0x20;
        int jumpEqual = 0x15;
        int jumpGreaterOrEqual = 0x35;
        int result = 0x06;
        int allow = 0x7FFF0000;
        int refuse = 0x00050000 | 13; // EACCES
        int kill = 0x80000000;
        // code, distance if true, distance if false, value
        int[][] program = { { load, 0, 0, 4 }, // the architecture
                { jumpEqual, 1, 0, architecture }, { result, 0, 0, kill }, //
                { load, 0, 0, 0 }, // the number of the system call
                { jumpGreaterOrEqual, 3, 0, 0x40000000 }, // another way to call them on x86
                { jumpEqual, 2, 0, socket }, //
                { jumpEqual, 1, 0, 425 }, // io_uring_setup, which could be used instead
                { result, 0, 0, allow }, { result, 0, 0, refuse } };
        var instructions = arena.allocate(8L * program.length, 8);
        for (int i = 0; i < program.length; i++) {
            instructions.set(ValueLayout.JAVA_SHORT, 8L * i, (short) program[i][0]);
            instructions.set(ValueLayout.JAVA_BYTE, 8L * i + 2, (byte) program[i][1]);
            instructions.set(ValueLayout.JAVA_BYTE, 8L * i + 3, (byte) program[i][2]);
            instructions.set(INT, 8L * i + 4, program[i][3]);
        }
        var filter = arena.allocate(16, 8);
        filter.set(ValueLayout.JAVA_SHORT, 0, (short) program.length);
        filter.set(ValueLayout.ADDRESS, 8, instructions);
        call(arena, "prctl", 1, SET_SECCOMP, (long) SECCOMP_FILTER, filter);
    }
}
