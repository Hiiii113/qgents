package qg.qgent.sandbox.execution.handler;

import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import qg.qgent.harness.tool.ToolOutput;
import qg.qgent.sandbox.exception.SandboxException;

import java.io.BufferedReader;
import java.io.IOException;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;

import static org.springframework.http.HttpStatus.UNPROCESSABLE_ENTITY;

/**
 * 流式读取 UTF-8 文件原文，按行数或字节数先到者截断，并给出可继续前进的读取位置。
 */
@Component
@RequiredArgsConstructor
public class FileReadTool {
    public static final int DEFAULT_MAX_LINES = 2000;
    public static final int MAX_LINES = 2000;
    public static final int MAX_BYTES = 50 * 1024;

    private final RepositoryFileResolver files;

    /**
     * 读取文件原文窗口；startLine 从 1 开始，byteOffset 为 startLine 内的 0 起始 UTF-8 字节偏移。
     */
    public ToolOutput read(Path workspace, String path, int startLine, int lineCount, int byteOffset) {
        validateArguments(path, startLine, lineCount, byteOffset);
        Path file = files.resolveExisting(workspace, path);
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
            throw new SandboxException(
                UNPROCESSABLE_ENTITY, "TOOL_PATH_INVALID", "Target path is not a regular file");
        }
        try (BufferedReader buffered = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            TokenReader reader = new TokenReader(buffered);
            if (!reader.hasMore()) {
                return ToolOutput.ok(
                    startLine == 1 && byteOffset == 0 ? "" : "[End of file: file is empty.]");
            }
            int skippedLines = skipLines(reader, startLine - 1);
            if (skippedLines < startLine - 1 || !reader.hasMore()) {
                String unit = skippedLines == 1 ? "line" : "lines";
                return ToolOutput.ok(
                    "[End of file: requested startLine="
                        + startLine
                        + ", but file has "
                        + skippedLines
                        + " "
                        + unit
                        + ".]");
            }
            SkipLineResult skipped = skipLineBytes(reader, byteOffset);
            if (skipped.reachedLineEnd()) {
                if (reader.hasMore()) {
                    return ToolOutput.ok(
                        "[Reached end of line "
                            + startLine
                            + " at byteOffset="
                            + byteOffset
                            + ". Continue with startLine="
                            + (startLine + 1)
                            + ".]");
                }
                return ToolOutput.ok(
                    "[End of file: byteOffset="
                        + byteOffset
                        + " is at or past the end of line "
                        + startLine
                        + ".]");
            }
            return readWindow(reader, startLine, lineCount, skipped.skippedBytes());
        } catch (SandboxException exception) {
            throw exception;
        } catch (CharacterCodingException exception) {
            throw new SandboxException(
                UNPROCESSABLE_ENTITY, "TOOL_PATH_INVALID", "File is not valid UTF-8");
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("File read interrupted", exception);
        } catch (IOException exception) {
            throw new IllegalStateException("Failed to read UTF-8 file: " + exception.getMessage(), exception);
        }
    }

    private static void validateArguments(String path, int startLine, int lineCount, int byteOffset) {
        if (path == null || path.isBlank() || path.length() > 1024) {
            throw new IllegalArgumentException("Invalid path");
        }
        if (startLine < 1) {
            throw new IllegalArgumentException("startLine must be >= 1");
        }
        if (lineCount < 1 || lineCount > MAX_LINES) {
            throw new IllegalArgumentException("lineCount must be between 1 and " + MAX_LINES);
        }
        if (byteOffset < 0) {
            throw new IllegalArgumentException("byteOffset must be >= 0");
        }
    }

    private static int skipLines(TokenReader reader, int linesToSkip)
        throws IOException, InterruptedException {
        int completed = 0;
        int ops = 0;
        while (completed < linesToSkip && reader.hasMore()) {
            boolean sawAny = false;
            while (true) {
                checkInterrupted(++ops);
                Token token = reader.next();
                if (token == null) {
                    if (sawAny) completed++;
                    return completed;
                }
                sawAny = true;
                if (token.newline()) {
                    completed++;
                    break;
                }
            }
        }
        return completed;
    }

    private static SkipLineResult skipLineBytes(TokenReader reader, int byteOffset)
        throws IOException, InterruptedException {
        int skipped = 0;
        int ops = 0;
        while (skipped < byteOffset) {
            checkInterrupted(++ops);
            Token token = reader.next();
            if (token == null || token.newline()) {
                return new SkipLineResult(skipped, true);
            }
            skipped += token.bytes();
        }
        return new SkipLineResult(skipped, !reader.hasMore());
    }

    private static ToolOutput readWindow(
        TokenReader reader, int startLine, int lineCount, int startByteOffset)
        throws IOException, InterruptedException {
        StringBuilder output = new StringBuilder();
        StringBuilder lineBuf = new StringBuilder();
        int outputBytes = 0;
        int linesCompleted = 0;
        int currentLine = startLine;
        int lastCompletedLine = startLine - 1;
        boolean truncatedByBytes = false;
        boolean truncatedMidLine = false;
        int nextByteOffset = startByteOffset;
        int ops = 0;

        while (linesCompleted < lineCount && reader.hasMore()) {
            lineBuf.setLength(0);
            int lineBytes = 0;
            while (true) {
                checkInterrupted(++ops);
                Token token = reader.next();
                if (token == null) {
                    break;
                }
                if (outputBytes + lineBytes + token.bytes() > MAX_BYTES) {
                    if (linesCompleted > 0) {
                        truncatedByBytes = true;
                    } else {
                        // 首行本身超出 50 KiB 时按完整码点切分，保证续读位置严格前进。
                        output.append(lineBuf);
                        nextByteOffset = startByteOffset + lineBytes;
                        truncatedByBytes = true;
                        truncatedMidLine = true;
                    }
                    break;
                }
                token.appendTo(lineBuf);
                lineBytes += token.bytes();
                if (token.newline()) {
                    break;
                }
            }
            if (truncatedByBytes) {
                break;
            }
            output.append(lineBuf);
            outputBytes += lineBytes;
            linesCompleted++;
            lastCompletedLine = currentLine++;
        }

        if (truncatedMidLine) {
            appendNotice(
                output,
                "[Output truncated at 50 KiB limit (line "
                    + startLine
                    + ", bytes "
                    + startByteOffset
                    + "-"
                    + nextByteOffset
                    + "). Continue with startLine="
                    + startLine
                    + ", byteOffset="
                    + nextByteOffset
                    + ".]");
        } else if (truncatedByBytes) {
            String range =
                startLine == lastCompletedLine
                    ? "line " + startLine
                    : "lines " + startLine + "-" + lastCompletedLine;
            appendNotice(
                output,
                "[Output truncated at 50 KiB limit ("
                    + range
                    + "). Continue with startLine="
                    + (lastCompletedLine + 1)
                    + ".]");
        } else if (linesCompleted == lineCount && reader.hasMore()) {
            appendNotice(
                output,
                "[Output truncated at line "
                    + lastCompletedLine
                    + " ("
                    + lineCount
                    + "-line limit). Continue with startLine="
                    + (lastCompletedLine + 1)
                    + ".]");
        }
        return ToolOutput.ok(output.toString());
    }

    private static void appendNotice(StringBuilder output, String notice) {
        if (!output.isEmpty() && output.charAt(output.length() - 1) != '\n') {
            output.append('\n');
        }
        output.append(notice);
    }

    private static void checkInterrupted(int ops) throws InterruptedException {
        if ((ops & 4095) == 0 && Thread.currentThread().isInterrupted()) {
            throw new InterruptedException();
        }
    }

    private record SkipLineResult(int skippedBytes, boolean reachedLineEnd) {
    }

    private record Token(int codePoint, String text, int bytes, boolean newline) {
        void appendTo(StringBuilder builder) {
            if (text != null) {
                builder.append(text);
            } else {
                builder.appendCodePoint(codePoint);
            }
        }
    }

    /**
     * 按完整 Unicode 码点与原子换行符（\r\n / \n / \r）读取，避免截断多字节字符、代理对或 CRLF。
     */
    private static final class TokenReader {
        private static final Token LF = new Token('\n', "\n", 1, true);
        private static final Token CR = new Token('\r', "\r", 1, true);
        private static final Token CRLF = new Token('\n', "\r\n", 2, true);

        private final BufferedReader reader;
        private int peeked = -2;

        TokenReader(BufferedReader reader) {
            this.reader = reader;
        }

        boolean hasMore() throws IOException {
            return peekChar() != -1;
        }

        Token next() throws IOException {
            int first = readChar();
            if (first == -1) {
                return null;
            }
            if (first == '\n') {
                return LF;
            }
            if (first == '\r') {
                if (peekChar() == '\n') {
                    readChar();
                    return CRLF;
                }
                return CR;
            }
            if (Character.isHighSurrogate((char) first)) {
                int second = readChar();
                if (second != -1 && Character.isLowSurrogate((char) second)) {
                    int cp = Character.toCodePoint((char) first, (char) second);
                    return new Token(cp, null, 4, false);
                }
                throw new CharacterCodingException();
            }
            return new Token(first, null, utf8Bytes(first), false);
        }

        private int readChar() throws IOException {
            if (peeked != -2) {
                int value = peeked;
                peeked = -2;
                return value;
            }
            return reader.read();
        }

        private int peekChar() throws IOException {
            if (peeked == -2) {
                peeked = reader.read();
            }
            return peeked;
        }

        private static int utf8Bytes(int codePoint) {
            if (codePoint <= 0x7F) return 1;
            if (codePoint <= 0x7FF) return 2;
            return 3;
        }
    }
}
