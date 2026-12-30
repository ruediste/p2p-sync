package com.github.ruediste.p2psync.adddevice;

/** Ends the attempt to add a device. */
final class AttemptEndedException extends Exception {
    private static final long serialVersionUID = 1L;

    final AddDeviceProblem problem;

    AttemptEndedException(AddDeviceProblem problem) {
        super(problem.text);
        this.problem = problem;
    }
}
