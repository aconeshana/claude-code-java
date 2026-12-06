/**
 * Settings reads and application-owned write ports shared by renderers, dialogs, the REPL, and
 * every feature, so none of them has to depend on the {@code /config} feature to read a setting.
 */
package com.claudecode.ui.settings;
