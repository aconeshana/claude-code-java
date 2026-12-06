/**
 * REPL features. Each subpackage is one feature that owns its views and controllers and exposes
 * them through a {@link com.claudecode.ui.lanterna.features.ReplFeature} facade.
 *
 * <p>A feature never imports a sibling feature. Code two features share lives here, next to
 * {@code ReplFeature}, or in a neutral package such as {@code com.claudecode.ui.settings};
 * {@code ReplFeatureArchitectureTest} enforces this.
 */
package com.claudecode.ui.lanterna.features;
