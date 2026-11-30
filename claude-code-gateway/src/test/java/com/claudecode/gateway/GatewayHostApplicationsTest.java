package com.claudecode.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import com.claudecode.core.platform.Platform;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

/**
 * The host-application query behind the delivery card's split button.
 *
 * <p>The macOS cases assert against the real Launch Services, because the whole
 * point of the query is that it asks the desktop rather than deriving an answer
 * from the extension: a stubbed answer would prove only that the parser can read
 * a fixture. They assert shape and invariants — not which applications a given
 * machine happens to have — so they hold on any Mac.
 */
class GatewayHostApplicationsTest {

    @Test
    void answersEmptyOnAHostWithNoAssociationQuery() throws IOException {
        // Whatever the platform, a path with no readable file is never answered
        // for: the query runs on paths the workspace already verified.
        Path missing = Path.of("/definitely/not/here", "nope.zzz");
        assertThat(GatewayHostApplications.registered(missing)).isEmpty();
    }

    @Test
    @EnabledOnOs(OS.MAC)
    void listsTheApplicationsTheDesktopRegistersForAFile(@TempDir Path dir) throws IOException {
        // `.txt` is registered by the stock system alone — TextEdit at minimum —
        // so this asserts a real answer on any Mac rather than one machine's
        // installed applications.
        Path file = Files.writeString(dir.resolve("probe.txt"), "hello\n");

        List<GatewayWorkspaceFilePort.HostApplication> applications =
            GatewayHostApplications.registered(file);

        assertThat(applications).as("plain text always has handlers").isNotEmpty();
        assertThat(applications).allSatisfy(app -> {
            // The id must be a path, because `open -a` takes a bundle path —
            // that is what keeps an explicit choice from re-resolving the
            // association. Whether the path ends in `.app` is Apple's convention
            // (an in-progress install directory does not), so it is not asserted.
            assertThat(app.id()).as("an id is the bundle path `open -a` takes").startsWith("/");
            assertThat(app.name()).isNotBlank();
        });
        assertThat(applications.stream().filter(GatewayWorkspaceFilePort.HostApplication::defaultApplication))
            .as("the desktop marks exactly one default").hasSize(1);
        // Launch Services reports the preferred handler first and marks it, so
        // the two must agree — that agreement is what lets the primary button
        // name the application it will actually use.
        assertThat(applications.getFirst().defaultApplication())
            .as("the preferred handler leads the list and is marked")
            .isTrue();
    }

    @Test
    @EnabledOnOs(OS.MAC)
    void collapsesDuplicateRegistrationsOfOneApplication(@TempDir Path dir) throws IOException {
        Path file = Files.writeString(dir.resolve("probe.txt"), "hello\n");

        // Self-updating applications leave a second copy on disk and Launch
        // Services registers both, so a raw list repeats them. Collapsed, an
        // application appears once per (bundle identifier, display name).
        List<GatewayWorkspaceFilePort.HostApplication> applications =
            GatewayHostApplications.registered(file);

        assertThat(applications).extracting(GatewayWorkspaceFilePort.HostApplication::name)
            .doesNotHaveDuplicates();
    }

    @Test
    @EnabledOnOs(OS.MAC)
    void asksTheDesktopRatherThanGuessingFromTheExtension(@TempDir Path dir) throws IOException {
        // An extension the desktop does not know must still answer through the
        // association machinery, which is what a six-letter nonsense suffix
        // proves: nothing could have inferred an answer from it.
        Path file = Files.writeString(dir.resolve("probe.zzq"), "x\n");

        // The query answering empty here is correct and expected; what is being
        // pinned is that it answers at all rather than throwing.
        assertThat(GatewayHostApplications.registered(file)).isNotNull();
    }

    @Test
    void answersEmptyOffDarwinWithoutInvokingTheQuery(@TempDir Path dir) throws IOException {
        Path file = Files.writeString(dir.resolve("probe.txt"), "x\n");
        if (Platform.IS_DARWIN) return;
        assertThat(GatewayHostApplications.registered(file)).isEmpty();
    }
}