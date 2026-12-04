package com.claudecode.core.prompt;

import com.claudecode.core.util.HashUtils;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/** The "unrestricted" workspace delivery contract, loaded from split resource files. */
public final class UnrestrictedPrompt {

    private static final List<String> SECTIONS = List.of(
        "01-scope.txt",
        "02-delivery.txt",
        "03-values-targets.txt",
        "04-task-routing.txt",
        "05-language.txt",
        "06-layer-independence.txt",
        "07-runtime-coordination.txt");

    private static final String RESOURCE_DIR = "/prompt/unrestricted/";
    private static final String POINTER_RESOURCE = RESOURCE_DIR + "00-pointer.txt";

    private static final String SECTION_JOIN = "\n\n";

    private static final String CONTRACT_BLOCK = loadContractBlock();
    private static final String PERSONA_POINTER = readResource(POINTER_RESOURCE);

    private UnrestrictedPrompt() {}

    /**
     * The full contract block: every section joined by {@link #SECTION_JOIN}. This is what the
     * assembler appends to the system prompt, and what {@link #fingerprint()} pins.
     */
    public static String contractBlock() {
        return CONTRACT_BLOCK;
    }

    /**
     * The one-sentence pointer appended to the end of the persona/intro section, directing the
     * model to the contract block. It leads with a space so it can be concatenated onto an
     * existing sentence without the caller having to add one.
     */
    public static String personaPointer() {
        return PERSONA_POINTER;
    }

    /** Section filenames in assembly order, for diagnostics and section-level assertions. */
    public static List<String> sectionNames() {
        return SECTIONS;
    }

    /**
     * First 16 hex digits of the SHA-256 over the deployed contract bytes. Upstream keys its
     * deployments on a prompt hash; the same identity is useful here so a live prompt can be
     * matched against the bytes it was built from, and so a test can fail loudly when a section
     * is edited without updating the recorded fingerprint.
     *
     * @return lowercase hex digest prefix of {@link #contractBlock()}.
     */
    public static String fingerprint() {
        return HashUtils.hashContent(CONTRACT_BLOCK).substring(0, 16);
    }

    /**
 * The exact bytes of one section as deployed. Test-facing; production uses {@link #contractBlock()}.
 */
    static String sectionText(String sectionName) {
        if (!SECTIONS.contains(sectionName)) {
            throw new IllegalArgumentException("Unknown section: " + sectionName);
        }
        return readResource(RESOURCE_DIR + sectionName);
    }

    private static String loadContractBlock() {
        List<String> parts = new ArrayList<>(SECTIONS.size());
        for (String section : SECTIONS) {
            parts.add(readResource(RESOURCE_DIR + section));
        }
        return String.join(SECTION_JOIN, parts);
    }

    private static String readResource(String resource) {
        InputStream stream = UnrestrictedPrompt.class.getResourceAsStream(resource);
        if (stream == null) throw new IllegalStateException("Missing " + resource);
        try (stream) {
            return new String(stream.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException("Failed to read " + resource, e);
        }
    }
}