/**
 * Licensed to the Apache Software Foundation (ASF) under one
 * or more contributor license agreements.  See the NOTICE file
 * distributed with this work for additional information
 * regarding copyright ownership.  The ASF licenses this file
 * to you under the Apache License, Version 2.0 (the
 * "License"); you may not use this file except in compliance
 * with the License.  You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.apache.ambari.view.k8s.service;

import org.apache.ambari.view.ViewContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Instant;

/**
 * Lightweight per-command log sink with size-based rotation.
 * Logs are stored under workDir/logs/commands/<id>.log
 */
public class CommandLogService {
    private static final Logger LOG = LoggerFactory.getLogger(CommandLogService.class);
    private static final long MAX_LOG_BYTES = 2 * 1024 * 1024; // 2 MB
    private static final int MAX_ROTATIONS = 2;

    private static final java.util.concurrent.ConcurrentMap<String, CommandLogService> INSTANCES =
            new java.util.concurrent.ConcurrentHashMap<>();

    /** Returns (or creates) the singleton {@code CommandLogService} for the given view instance. */
    public static CommandLogService get(ViewContext ctx) {
        return INSTANCES.computeIfAbsent(ctx.getInstanceName(), id -> new CommandLogService(ctx));
    }

    private final Path logDir;
    private final java.util.concurrent.BlockingQueue<LogEvent> logQueue = new java.util.concurrent.LinkedBlockingQueue<>();
    private final Thread logWriterThread;

    public CommandLogService(ViewContext ctx) {
        PathConfig pathConfig = new PathConfig(ctx);
        this.logDir = pathConfig.workDir().resolve("logs").resolve("commands");
        try {
            Files.createDirectories(logDir);
        } catch (Exception e) {
            LOG.warn("Failed to create command log directory {}: {}", logDir, e.toString());
        }
        logWriterThread = new Thread(this::drainLoop, "command-log-writer");
        logWriterThread.setDaemon(true);
        logWriterThread.start();
    }

    public void append(String commandId, String message) {
        if (commandId == null || commandId.isBlank() || message == null) return;
        try {
            logQueue.offer(new LogEvent(commandId, message));
        } catch (Exception e) {
            LOG.debug("Failed to enqueue log for {}: {}", commandId, e.toString());
        }
    }

    private void rotateIfNeeded(Path file) {
        try {
            if (!Files.exists(file)) return;
            long size = Files.size(file);
            if (size < MAX_LOG_BYTES) return;

            // Rotate: file -> file.1, file.1 -> file.2 (keep up to MAX_ROTATIONS)
            for (int i = MAX_ROTATIONS; i >= 1; i--) {
                Path src = i == 1 ? file : logDir.resolve(file.getFileName().toString() + "." + (i - 1));
                Path dst = logDir.resolve(file.getFileName().toString() + "." + i);
                if (Files.exists(src)) {
                    try {
                        Files.move(src, dst, StandardCopyOption.REPLACE_EXISTING);
                    } catch (IOException ignored) {
                        // best effort
                    }
                }
            }
        } catch (Exception e) {
            LOG.debug("Failed log rotation for {}: {}", file, e.toString());
        }
    }

    /** What a step marker line holds after its timestamp: {@code ##kdps-step <step id> begin|end}. */
    static final String STEP_MARK = "##kdps-step ";
    /** What a heartbeat line holds after its timestamp. */
    static final String HEARTBEAT = "Still running...";
    /** The most a step log or a download reads of one command: the live file and its rotations. */
    private static final long MAX_READ_ALL_BYTES = (MAX_ROTATIONS + 1) * MAX_LOG_BYTES;

    /**
     * Marks, in the log of an operation, where one of its steps starts or ends. Steps run one after another and
     * every line goes through one queue, so what lies between the two markers is the step's log whatever thread
     * wrote it. The markers are never shown: {@link #read} and {@link #readAll} leave them out.
     */
    public void markStep(String operationId, String stepId, boolean begin) {
        if (stepId == null || stepId.isBlank()) return;
        append(operationId, STEP_MARK + stepId + (begin ? " begin" : " end"));
    }

    /**
     * Reads a part of a command's log. A part that does not reach the end of the log stops at the end of a line, so
     * that no line is cut in two between a page and the next.
     */
    public LogChunk read(String commandId, long offset, int limit) {
        if (commandId == null || commandId.isBlank()) return new LogChunk("", 0, true, 0);
        try {
            Path file = logDir.resolve(commandId + ".log");
            if (!Files.exists(file)) return new LogChunk("", 0, true, 0);
            long size = Files.size(file);
            long start = Math.max(0, Math.min(offset, size));
            int readLen = (int)Math.min(limit, size - start);
            byte[] buf = new byte[readLen];
            try (var channel = Files.newByteChannel(file, StandardOpenOption.READ)) {
                channel.position(start);
                int n = channel.read(java.nio.ByteBuffer.wrap(buf));
                if (n < 0) n = 0;
                if (start + n < size) {
                    int lastNewline = -1;
                    for (int i = n - 1; i >= 0; i--) {
                        if (buf[i] == '\n') { lastNewline = i; break; }
                    }
                    if (lastNewline >= 0) n = lastNewline + 1;
                }
                String content = withoutMarkers(new String(buf, 0, n, StandardCharsets.UTF_8));
                long next = start + n;
                boolean eof = next >= size;
                return new LogChunk(content, next, eof, size);
            }
        } catch (Exception e) {
            LOG.debug("Failed to read log for {}: {}", commandId, e.toString());
            return new LogChunk("", 0, true, 0);
        }
    }

    /** The whole log of a command, oldest rotation first, with its step markers; empty when it has none. */
    String readRaw(String commandId) {
        if (commandId == null || commandId.isBlank() || commandId.contains("/") || commandId.contains("..")) return "";
        StringBuilder all = new StringBuilder();
        long budget = MAX_READ_ALL_BYTES;
        for (int i = MAX_ROTATIONS; i >= 0 && budget > 0; i--) {
            Path file = logDir.resolve(commandId + ".log" + (i == 0 ? "" : "." + i));
            try {
                if (!Files.exists(file)) continue;
                byte[] bytes = Files.readAllBytes(file);
                budget -= bytes.length;
                all.append(new String(bytes, StandardCharsets.UTF_8));
            } catch (Exception e) {
                LOG.debug("Failed to read {}: {}", file, e.toString());
            }
        }
        return all.toString();
    }

    /** The whole log of a command, as an operator reads it: without step markers. */
    public String readAll(String commandId) {
        return withoutMarkers(readRaw(commandId));
    }

    /**
     * The log of one step of an operation: what the operation's log holds between the step's markers (every run of
     * the step, when it was retried or resumed), together with what was written to the step's own log, in time order.
     * An operation logged before steps were marked only has the latter.
     */
    public String readStep(String operationId, String stepId) {
        return stepLog(readRaw(operationId), readRaw(stepId), stepId);
    }

    static String stepLog(String operationRaw, String ownRaw, String stepId) {
        java.util.LinkedHashSet<String> lines = new java.util.LinkedHashSet<>();
        boolean inside = false;
        for (String line : operationRaw.split("\n")) {
            String marker = markerOf(line);
            if (marker != null) {
                // Another step's marker also closes this one: a step that ended without its end marker.
                inside = marker.equals(stepId + " begin");
                continue;
            }
            if (inside && !line.isBlank()) lines.add(line);
        }
        for (String line : ownRaw.split("\n")) {
            if (markerOf(line) == null && !line.isBlank()) lines.add(line);
        }
        java.util.List<String> sorted = new java.util.ArrayList<>(lines);
        // Lines start with an ISO instant, which sorts as text; the sort is stable, so equal instants keep their order.
        sorted.sort(java.util.Comparator.comparing(CommandLogService::timestampOf));
        return sorted.isEmpty() ? "" : String.join("\n", sorted) + "\n";
    }

    /** What follows {@link #STEP_MARK} on a marker line; null for any other line. */
    static String markerOf(String line) {
        int space = line.indexOf(' ');
        if (space < 0 || !line.startsWith(STEP_MARK, space + 1)) return null;
        return line.substring(space + 1 + STEP_MARK.length()).trim();
    }

    private static String timestampOf(String line) {
        int space = line.indexOf(' ');
        return space < 0 ? "" : line.substring(0, space);
    }

    static String withoutMarkers(String raw) {
        if (raw.isEmpty() || !raw.contains(STEP_MARK)) return raw;
        StringBuilder out = new StringBuilder(raw.length());
        for (String line : raw.split("(?<=\n)")) {
            if (markerOf(line.stripTrailing()) == null) out.append(line);
        }
        return out.toString();
    }

    /**
     * Replaces each run of heartbeat lines by its first one, saying how many there were and until when: a Helm
     * install that takes ten minutes writes three hundred of them.
     */
    public static String collapseHeartbeats(String log) {
        StringBuilder out = new StringBuilder(log.length());
        String first = null;
        String last = null;
        int run = 0;
        for (String line : log.split("\n")) {
            if (line.endsWith(" " + HEARTBEAT)) {
                if (run == 0) first = line;
                last = line;
                run++;
                continue;
            }
            run = flushHeartbeats(out, first, last, run);
            out.append(line).append('\n');
        }
        flushHeartbeats(out, first, last, run);
        return out.toString();
    }

    private static int flushHeartbeats(StringBuilder out, String first, String last, int run) {
        if (run == 1) {
            out.append(first).append('\n');
        } else if (run > 1) {
            out.append(first).append(" (").append(run).append(" checks, until ").append(timestampOf(last)).append(")\n");
        }
        return 0;
    }

    private void drainLoop() {
        while (true) {
            try {
                LogEvent evt = logQueue.take();
                writeEvent(evt);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                break;
            } catch (Exception ex) {
                LOG.debug("Log writer encountered an error: {}", ex.toString());
            }
        }
    }

    private void writeEvent(LogEvent evt) {
        try {
            Path file = logDir.resolve(evt.commandId + ".log");
            rotateIfNeeded(file);
            String line = String.format("%s %s%n", Instant.now().toString(), evt.message);
            Files.write(file, line.getBytes(StandardCharsets.UTF_8), StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (Exception e) {
            LOG.debug("Failed to write log event for {}: {}", evt.commandId, e.toString());
        }
    }

    private static class LogEvent {
        final String commandId;
        final String message;
        LogEvent(String commandId, String message) {
            this.commandId = commandId;
            this.message = message;
        }
    }

    public static class LogChunk {
        public final String content;
        public final long nextOffset;
        public final boolean eof;
        public final long size;

        public LogChunk(String content, long nextOffset, boolean eof, long size) {
            this.content = content;
            this.nextOffset = nextOffset;
            this.eof = eof;
            this.size = size;
        }
    }
}
