package qg.qgent.sandbox.execution.output;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class CommandOutputTest {
    @TempDir Path root;

    @Test
    void readsHugeSingleLineWithoutLosingRemainingBytes() throws Exception {
        Files.writeString(root.resolve("stdout"), "x".repeat(80000));
        StringBuilder combined = new StringBuilder();
        long offset = 0;
        for (int i = 0; i < 5; i++) {
            var result = CommandOutput.read(root, "stdout", offset, 16000);
            combined.append(result.text());
            offset = result.nextOffset();
        }
        assertThat(combined).hasToString("x".repeat(80000));
        assertThat(offset).isEqualTo(80000);
    }

    @Test
    void utf8PageBoundariesAndAppendedPartialLineRemainReadable() throws Exception {
        Files.writeString(root.resolve("stdout"), "汉汉");
        var first = CommandOutput.read(root, "stdout", 0, 4);
        assertThat(first.text()).isEqualTo("汉");
        assertThat(first.nextOffset()).isEqualTo(3L);
        var second = CommandOutput.read(root, "stdout", 3, 4);
        assertThat(second.text()).isEqualTo("汉");
        assertThat(second.nextOffset()).isEqualTo(6L);
        Files.writeString(root.resolve("stdout"), "字", java.nio.file.StandardOpenOption.APPEND);
        var third = CommandOutput.read(root, "stdout", 6, 4);
        assertThat(third.text()).isEqualTo("字");
        assertThat(third.nextOffset()).isEqualTo(9L);
    }

    @Test
    void diagnosticTailRetainsFinalErrorAndReportsTruncation() throws Exception {
        Files.writeString(root.resolve("stderr"), "x".repeat(60_000) + "\nfinal error");
        var result = CommandOutput.tail(root, "stderr");
        assertThat(result.truncated()).isTrue();
        assertThat(result.text()).endsWith("final error");
        assertThat(result.text().getBytes(StandardCharsets.UTF_8).length)
            .isLessThanOrEqualTo(CommandOutput.MAX_TAIL_BYTES);
    }

    @Test
    void tailEnforcesLineLimitAndKeepsFinal2000Lines() throws Exception {
        StringBuilder lines = new StringBuilder();
        for (int i = 1; i <= 2050; i++) {
            lines.append("line-").append(i).append('\n');
        }
        Files.writeString(root.resolve("stdout"), lines.toString());

        var result = CommandOutput.tail(root, "stdout");
        assertThat(result.truncated()).isTrue();
        assertThat(CommandOutput.lineCount(result.text())).isEqualTo(2000);
        assertThat(result.text()).startsWith("line-51\n").endsWith("line-2050\n");
    }

    @Test
    void tailDoesNotTruncateAtExact2000LinesWithinByteBudget() throws Exception {
        StringBuilder lines = new StringBuilder();
        for (int i = 1; i <= 2000; i++) {
            lines.append("L").append(i).append('\n');
        }
        Files.writeString(root.resolve("stdout"), lines.toString());

        var result = CommandOutput.tail(root, "stdout");
        assertThat(result.truncated()).isFalse();
        assertThat(CommandOutput.lineCount(result.text())).isEqualTo(2000);
        assertThat(result.text()).startsWith("L1\n").endsWith("L2000\n");
    }

    @Test
    void tailPreservesValidUtf8BoundariesAcrossMultibyteCharacters() throws Exception {
        String cjk = "汉".repeat(20_000); // 60,000 bytes > 51,200
        Files.writeString(root.resolve("stdout"), cjk);

        var cjkTail = CommandOutput.tail(root, "stdout");
        assertThat(cjkTail.truncated()).isTrue();
        assertThat(cjkTail.text().getBytes(StandardCharsets.UTF_8).length)
            .isLessThanOrEqualTo(CommandOutput.MAX_TAIL_BYTES);
        assertThat(cjkTail.text()).doesNotContain("\uFFFD");
        assertThat(cjkTail.text()).isEqualTo("汉".repeat(CommandOutput.MAX_TAIL_BYTES / 3));

        String emoji = "😀".repeat(15_000); // 60,000 bytes > 51,200
        Files.writeString(root.resolve("stderr"), emoji);

        var emojiTail = CommandOutput.tail(root, "stderr");
        assertThat(emojiTail.truncated()).isTrue();
        assertThat(emojiTail.text().getBytes(StandardCharsets.UTF_8).length)
            .isLessThanOrEqualTo(CommandOutput.MAX_TAIL_BYTES);
        assertThat(emojiTail.text()).doesNotContain("\uFFFD");
        assertThat(emojiTail.text()).isEqualTo("😀".repeat(CommandOutput.MAX_TAIL_BYTES / 4));
    }

    @Test
    void combinedTailEnforcesSharedLineAndByteBudgetWithoutStarvingSmallerStream() throws Exception {
        StringBuilder stdout = new StringBuilder();
        for (int i = 1; i <= 2500; i++) {
            stdout.append("out-").append(i).append('\n');
        }
        Files.writeString(root.resolve("stdout"), stdout.toString());
        Files.writeString(root.resolve("stderr"), "err-1\nerr-2\nerr-3\n");

        var combined = CommandOutput.tail(root);
        assertThat(combined.stdout().truncated()).isTrue();
        assertThat(combined.stderr().truncated()).isFalse();
        assertThat(combined.stderr().text()).isEqualTo("err-1\nerr-2\nerr-3\n");
        assertThat(CommandOutput.lineCount(combined.stdout().text())
                + CommandOutput.lineCount(combined.stderr().text()))
            .isEqualTo(CommandOutput.MAX_TAIL_LINES);
        assertThat(combined.stdout().text()).startsWith("out-504\n").endsWith("out-2500\n");

        // Both streams exceed half the byte budget -> each gets half, combined <= 50 KiB.
        Files.writeString(root.resolve("stdout"), "a".repeat(40_000) + "OUT_END");
        Files.writeString(root.resolve("stderr"), "b".repeat(40_000) + "ERR_END");
        var split = CommandOutput.tail(root);
        assertThat(split.stdout().truncated()).isTrue();
        assertThat(split.stderr().truncated()).isTrue();
        assertThat(split.stdout().text()).endsWith("OUT_END");
        assertThat(split.stderr().text()).endsWith("ERR_END");
        int totalBytes =
            split.stdout().text().getBytes(StandardCharsets.UTF_8).length
                + split.stderr().text().getBytes(StandardCharsets.UTF_8).length;
        assertThat(totalBytes).isLessThanOrEqualTo(CommandOutput.MAX_TAIL_BYTES);
    }

    @Test
    void fullLogTarStreamsSingleAndDualStreamsAsValidUstarArchive() throws Exception {
        Files.writeString(root.resolve("stdout"), "early-stdout\nlate-stdout");
        Files.writeString(root.resolve("stderr"), "early-stderr\n");

        byte[] tarBytes;
        try (var tar = CommandOutput.openFullLogTar(root, "qgents-cmd-42.log", 10001, 10001)) {
            tarBytes = tar.readAllBytes();
        }
        assertThat(tarBytes.length % 512).isZero();
        String headerName = new String(tarBytes, 0, 17, StandardCharsets.US_ASCII);
        assertThat(headerName).isEqualTo("qgents-cmd-42.log");
        String magic = new String(tarBytes, 257, 5, StandardCharsets.US_ASCII);
        assertThat(magic).isEqualTo("ustar");
        String sizeOctal = new String(tarBytes, 124, 11, StandardCharsets.US_ASCII).trim();
        int payloadSize = Integer.parseInt(sizeOctal, 8);
        String payload = new String(tarBytes, 512, payloadSize, StandardCharsets.UTF_8);
        assertThat(payload)
            .isEqualTo("=== stdout ===\nearly-stdout\nlate-stdout\n=== stderr ===\nearly-stderr\n");
    }

    @Test
    void limitedStreamBoundsMemoryWhilePreservingFullOutputOnDisk() throws Exception {
        Path file = root.resolve("stdout");
        var stream = new CommandOutput.LimitedOutputStream(8, file);
        try (stream) {
            stream.write("first chunk".getBytes(StandardCharsets.UTF_8));
            assertThat(Files.readString(file)).isEqualTo("first chunk");
            stream.write(" then final diagnostic".getBytes(StandardCharsets.UTF_8));
        }
        assertThat(stream.value()).isEqualTo("first ch");
        assertThat(stream.isTruncated()).isTrue();
        assertThat(Files.readString(file)).isEqualTo("first chunk then final diagnostic");
    }

    @Test
    void missingStreamUsesEmptyWindow() {
        assertThat(CommandOutput.read(root, "stdout", 7, 16))
            .isEqualTo(new CommandStreamWindow("", 7, false));
        assertThat(CommandOutput.tail(root, "stderr")).isEqualTo(new CommandTail("", false));
    }
}
