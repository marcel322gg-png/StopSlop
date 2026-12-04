/*
 * Copyright 2026 Hushfeed contributors
 * https://github.com/SysAdminDoc/hushfeed
 *
 * Built on icysymmetra/tiktok-patches-for-morphe (GPL-3.0).
 */
package app.morphe.extension.tiktok.feedfilter;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * Bounded reader for AOSP debuggerd Tombstone protobuf fields defined in
 * system/core debuggerd/proto/tombstone.proto at de173eae2f54be6cb480b74acb2b5940e7cf4e95.
 * Raw trace data never leaves this parser.
 */
final class StopSlopNativeTombstone {
    private static final int MAX_TRACE_BYTES = 4 * 1024 * 1024;
    private static final int MAX_STRING_BYTES = 512;
    private static final int MAX_FRAMES = 10;
    private static final int MAX_CAUSES = 4;

    private StopSlopNativeTombstone() { }

    static String parse(InputStream input, int expectedPid, int expectedUid) {
        if (input == null) return "NATIVE_TRACE_UNAVAILABLE";
        try {
            byte[] bytes = new byte[MAX_TRACE_BYTES];
            int total = 0;
            int emptyReads = 0;
            while (total < bytes.length) {
                int count = input.read(bytes, total, bytes.length - total);
                if (count < 0) return total == 0 ? "NATIVE_TRACE_EMPTY" : parse(bytes, total, expectedPid, expectedUid);
                if (count == 0) {
                    if (++emptyReads > 16) return "NATIVE_TRACE_TRUNCATED_OR_UNREADABLE";
                    continue;
                }
                emptyReads = 0;
                total += count;
            }
            if (input.read() != -1) return "NATIVE_TRACE_TOO_LARGE";
            return parse(bytes, total, expectedPid, expectedUid);
        } catch (OutOfMemoryError lowMemory) {
            return "NATIVE_TRACE_PARSE_LOW_MEMORY";
        } catch (IOException | RuntimeException malformed) {
            return "NATIVE_TRACE_TRUNCATED_OR_UNREADABLE";
        } finally {
            try { input.close(); } catch (IOException ignored) { }
        }
    }

    private static String parse(byte[] bytes, int length, int expectedPid, int expectedUid) {
        try {
            Reader reader = new Reader(bytes, 0, length);
            int pid = 0, uid = 0, tid = 0, arch = -1, pageSize = 0;
            boolean archKnown = false, is16Kb = false, is16KbKnown = false, pageSizeKnown = false;
            Signal signal = new Signal();
            ThreadInfo crashingThread = null;
            List<String> causes = new ArrayList<>();
            while (reader.hasNext()) {
                int tag = reader.readTag();
                int field = tag >>> 3;
                switch (field) {
                    case 1: arch = (int) reader.readVarintField(tag); archKnown = true; break;
                    case 5: pid = (int) reader.readVarintField(tag); break;
                    case 6: tid = (int) reader.readVarintField(tag); break;
                    case 7: uid = (int) reader.readVarintField(tag); break;
                    case 10: signal = parseSignal(reader.readMessageField(tag)); break;
                    case 15:
                        if (causes.size() < MAX_CAUSES) {
                            String cause = parseCause(reader.readMessageField(tag));
                            if (!cause.isEmpty()) causes.add(cause);
                        } else reader.skipField(tag);
                        break;
                    case 16: {
                        Reader entry = reader.readMessageField(tag);
                        int key = 0;
                        ThreadInfo value = null;
                        while (entry.hasNext()) {
                            int entryTag = entry.readTag();
                            int entryField = entryTag >>> 3;
                            if (entryField == 1) key = (int) entry.readVarintField(entryTag);
                            else if (entryField == 2) value = parseThread(entry.readMessageField(entryTag));
                            else entry.skipField(entryTag);
                        }
                        if (key == tid && value != null && value.id == tid) crashingThread = value;
                        break;
                    }
                    case 22: pageSize = (int) reader.readVarintField(tag); pageSizeKnown = true; break;
                    case 23: is16Kb = reader.readVarintField(tag) != 0; is16KbKnown = true; break;
                    default: reader.skipField(tag);
                }
            }
            if (pid != expectedPid || uid != expectedUid || tid <= 0) return "NATIVE_TOMBSTONE_IDENTITY_MISMATCH";
            StringBuilder result = new StringBuilder(1024);
            result.append("native_trace=parsed; tombstone_pid=").append(pid)
                    .append("; tombstone_tid=").append(tid)
                    .append("; arch=").append(archKnown ? architecture(arch) : "UNKNOWN")
                    .append("; signal=").append(signal.name).append('/')
                    .append(signal.number).append("; signal_code=").append(signal.codeName)
                    .append('/').append(signal.code)
                    .append("; crashing_thread=").append(crashingThread == null ? "unavailable"
                            : safe(crashingThread.name, 48));
            if (crashingThread == null || crashingThread.frames.isEmpty()) {
                result.append("; frames=unavailable");
            } else {
                result.append("; frames=");
                for (int i = 0; i < crashingThread.frames.size(); i++) {
                    if (i > 0) result.append('|');
                    Frame frame = crashingThread.frames.get(i);
                    result.append(i).append(':').append(safe(frame.function, 120))
                            .append('@').append(frame.library)
                            .append("+0x").append(Long.toHexString(frame.offset))
                            .append("#").append(frame.buildId);
                }
            }
            result.append("; causes=").append(causes.isEmpty() ? "none" : join(causes))
                    .append("; page_size=").append(pageSizeKnown ? pageSize : "unknown")
                    .append("; has_been_16kb_mode=").append(is16KbKnown ? Boolean.toString(is16Kb) : "unknown")
                    .append("; tombstone_bytes=").append(length);
            return result.toString();
        } catch (IOException | RuntimeException malformed) {
            return "NATIVE_TRACE_MALFORMED";
        }
    }

    private static Signal parseSignal(Reader reader) throws IOException {
        Signal value = new Signal();
        while (reader.hasNext()) {
            int tag = reader.readTag();
            switch (tag >>> 3) {
                case 1: value.number = (int) reader.readVarintField(tag); break;
                case 2: value.name = reader.readStringField(tag, MAX_STRING_BYTES); break;
                case 3: value.code = (int) reader.readVarintField(tag); break;
                case 4: value.codeName = reader.readStringField(tag, MAX_STRING_BYTES); break;
                default: reader.skipField(tag);
            }
        }
        return value;
    }

    private static String parseCause(Reader reader) throws IOException {
        String memory = "";
        while (reader.hasNext()) {
            int tag = reader.readTag();
            if ((tag >>> 3) == 2) memory = parseMemoryError(reader.readMessageField(tag));
            else reader.skipField(tag); // Do not retain arbitrary human_readable cause text.
        }
        return memory;
    }

    private static String parseMemoryError(Reader reader) throws IOException {
        int tool = 0, type = 0;
        while (reader.hasNext()) {
            int tag = reader.readTag();
            if ((tag >>> 3) == 1) tool = (int) reader.readVarintField(tag);
            else if ((tag >>> 3) == 2) type = (int) reader.readVarintField(tag);
            else reader.skipField(tag);
        }
        return (tool == 1 ? "SCUDO" : tool == 0 ? "GWP_ASAN" : "MEMORY_TOOL_" + tool)
                + "/" + memoryErrorType(type);
    }

    private static String memoryErrorType(int type) {
        switch (type) {
            case 1: return "USE_AFTER_FREE";
            case 2: return "DOUBLE_FREE";
            case 3: return "INVALID_FREE";
            case 4: return "BUFFER_OVERFLOW";
            case 5: return "BUFFER_UNDERFLOW";
            default: return "UNKNOWN";
        }
    }

    private static ThreadInfo parseThread(Reader reader) throws IOException {
        ThreadInfo thread = new ThreadInfo();
        while (reader.hasNext()) {
            int tag = reader.readTag();
            switch (tag >>> 3) {
                case 1: thread.id = (int) reader.readVarintField(tag); break;
                case 2: thread.name = reader.readStringField(tag, MAX_STRING_BYTES); break;
                case 4:
                    if (thread.frames.size() < MAX_FRAMES) thread.frames.add(parseFrame(reader.readMessageField(tag)));
                    else reader.skipField(tag);
                    break;
                default: reader.skipField(tag);
            }
        }
        return thread;
    }

    private static Frame parseFrame(Reader reader) throws IOException {
        Frame frame = new Frame();
        String fileName = "";
        while (reader.hasNext()) {
            int tag = reader.readTag();
            switch (tag >>> 3) {
                case 1: frame.relativePc = reader.readVarintField(tag); break;
                case 4: frame.function = reader.readStringField(tag, MAX_STRING_BYTES); break;
                case 5: frame.offset = reader.readVarintField(tag); break;
                case 6: fileName = reader.readStringField(tag, MAX_STRING_BYTES); break;
                case 8: frame.buildId = reader.readStringField(tag, MAX_STRING_BYTES); break;
                default: reader.skipField(tag);
            }
        }
        frame.library = safe(basename(fileName), 80);
        frame.function = safe(frame.function.isEmpty() ? "<unknown>" : frame.function, 120);
        frame.buildId = safe(frame.buildId.isEmpty() ? "unknown" : frame.buildId, 80);
        if (frame.offset == 0) frame.offset = frame.relativePc;
        return frame;
    }

    private static String basename(String value) {
        if (value == null) return "unknown";
        int slash = Math.max(value.lastIndexOf('/'), value.lastIndexOf('\\'));
        return slash >= 0 ? value.substring(slash + 1) : value;
    }

    private static String architecture(int value) {
        switch (value) {
            case 0: return "ARM32";
            case 1: return "ARM64";
            case 2: return "X86";
            case 3: return "X86_64";
            case 4: return "RISCV64";
            case 5: return "NONE";
            default: return "UNKNOWN";
        }
    }

    private static String safe(String value, int max) {
        if (value == null || value.isEmpty()) return "unknown";
        StringBuilder out = new StringBuilder(Math.min(value.length(), max));
        for (int i = 0; i < value.length() && out.length() < max; i++) {
            char c = value.charAt(i);
            out.append((c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z')
                    || (c >= '0' && c <= '9') || c == '_' || c == '.' || c == '-' || c == '+' || c == ':' ? c : '_');
        }
        return out.toString();
    }

    private static String join(List<String> values) {
        StringBuilder out = new StringBuilder();
        for (String value : values) {
            if (out.length() > 0) out.append(',');
            out.append(value);
        }
        return out.toString();
    }

    private static final class Signal {
        int number;
        int code;
        String name = "UNKNOWN";
        String codeName = "UNKNOWN";
    }

    private static final class ThreadInfo {
        int id;
        String name = "UNKNOWN";
        final List<Frame> frames = new ArrayList<>();
    }

    private static final class Frame {
        String function = "";
        String library = "unknown";
        String buildId = "unknown";
        long offset;
        long relativePc;
    }

    private static final class Reader {
        final byte[] data;
        final int end;
        int position;
        Reader(byte[] data, int start, int end) { this.data = data; this.position = start; this.end = end; }
        boolean hasNext() { return position < end; }
        int readTag() throws IOException {
            long tag = readVarint();
            if (tag <= 0 || tag > Integer.MAX_VALUE) throw new IOException("invalid protobuf tag");
            return (int) tag;
        }
        long readVarintField(int tag) throws IOException {
            if ((tag & 7) != 0) throw new IOException("wrong protobuf wire type");
            return readVarint();
        }
        String readStringField(int tag, int maxBytes) throws IOException {
            Reader child = readMessageField(tag);
            int count = child.end - child.position;
            int read = Math.min(count, maxBytes);
            String value = new String(data, child.position, read, StandardCharsets.UTF_8);
            child.position = child.end;
            return value;
        }
        Reader readMessageField(int tag) throws IOException {
            if ((tag & 7) != 2) throw new IOException("wrong protobuf wire type");
            long length = readVarint();
            if (length < 0 || length > end - position) throw new IOException("invalid protobuf length");
            int start = position;
            position += (int) length;
            return new Reader(data, start, position);
        }
        void skipField(int tag) throws IOException {
            switch (tag & 7) {
                case 0: readVarint(); return;
                case 1: advance(8); return;
                case 2:
                    long length = readVarint();
                    if (length < 0 || length > end - position) throw new IOException("invalid protobuf length");
                    position += (int) length;
                    return;
                case 5: advance(4); return;
                default: throw new IOException("unsupported protobuf wire type");
            }
        }
        private void advance(int count) throws IOException {
            if (count < 0 || count > end - position) throw new IOException("truncated protobuf");
            position += count;
        }
        private long readVarint() throws IOException {
            long result = 0;
            for (int shift = 0; shift < 64; shift += 7) {
                if (position >= end) throw new IOException("truncated protobuf varint");
                int value = data[position++] & 0xff;
                if (shift == 63 && (value & 0xfe) != 0) throw new IOException("overlong protobuf varint");
                result |= (long) (value & 0x7f) << shift;
                if ((value & 0x80) == 0) return result;
            }
            throw new IOException("overlong protobuf varint");
        }
    }
}
