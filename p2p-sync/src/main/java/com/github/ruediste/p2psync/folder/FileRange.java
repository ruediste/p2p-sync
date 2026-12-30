package com.github.ruediste.p2psync.folder;



/** A range of a file which is written by an operation. */
public record FileRange(long offset, long length) {
}
