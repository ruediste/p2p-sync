package com.github.ruediste.p2psync.photo.decoder;

import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemoryLayout;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;

import com.github.ruediste.p2psync.photo.PhotoSource.MissingLibraryException;

/** A library installed on the computer, called by the foreign function API. */
final class NativeLibrary {
    static final ValueLayout.OfInt INT = ValueLayout.JAVA_INT;
    static final ValueLayout.OfLong LONG = ValueLayout.JAVA_LONG;
    static final ValueLayout.OfFloat FLOAT = ValueLayout.JAVA_FLOAT;
    static final MemoryLayout POINTER = ValueLayout.ADDRESS;
    private static final Linker LINKER = Linker.nativeLinker();

    private final SymbolLookup lookup;

    private NativeLibrary(SymbolLookup lookup) {
        this.lookup = lookup;
    }

    /**
     * @param description tells the user what to install
     * @param names       of the versions which can be used
     */
    static NativeLibrary load(String description, String... names) throws MissingLibraryException {
        for (String name : names) {
            try {
                return new NativeLibrary(SymbolLookup.libraryLookup(name, Arena.global()));
            } catch (IllegalArgumentException e) {
                // not installed
            }
        }
        throw new MissingLibraryException(description);
    }

    /** @param result {@code null} for functions without a result */
    MethodHandle function(String name, MemoryLayout result, MemoryLayout... arguments) {
        return LINKER.downcallHandle(lookup.findOrThrow(name), result == null ? FunctionDescriptor.ofVoid(arguments)
                : FunctionDescriptor.of(result, arguments));
    }

    /** Only throws unchecked exceptions, as native functions do not throw any. */
    static Object call(MethodHandle function, Object... arguments) {
        try {
            return function.invokeWithArguments(arguments);
        } catch (RuntimeException | Error e) {
            throw e;
        } catch (Throwable e) {
            throw new IllegalStateException(e);
        }
    }

    static int callInt(MethodHandle function, Object... arguments) {
        return (int) call(function, arguments);
    }

    static MemorySegment callPointer(MethodHandle function, Object... arguments) {
        return (MemorySegment) call(function, arguments);
    }

    static boolean isNull(MemorySegment pointer) {
        return pointer.address() == 0;
    }
}
