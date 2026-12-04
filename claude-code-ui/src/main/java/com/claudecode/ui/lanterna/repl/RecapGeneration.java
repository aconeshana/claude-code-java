package com.claudecode.ui.lanterna.repl;

import com.claudecode.core.message.Message;

import java.util.List;

/**
 * Generation boundary for the focus-driven away-summary trigger. Implemented
 * by the composition root (backed by the model-facing away-summary service);
 * the UI module must not depend on model-facing services directly.
 */
public interface RecapGeneration {

    /** Generates a recap for the given conversation, or {@code null}. */
    String generate(List<Message> messages);
}