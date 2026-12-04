package com.claudecode.permissions;

/** Observer for a {@link PermissionGate}'s effective permission-mode changes. */
@FunctionalInterface
public interface PermissionModeListener {

    /** Called with the gate's new effective mode after it changed. */
    void onModeChanged(PermissionMode mode);
}