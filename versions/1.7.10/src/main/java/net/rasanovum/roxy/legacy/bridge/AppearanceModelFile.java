package net.rasanovum.roxy.legacy.bridge;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.zip.CRC32;

/** One checksummed append log for the derived appearance models of a world. */
final class AppearanceModelFile implements AutoCloseable {

    private static final int MAGIC = 0x52415031; // RAP1
    private static final int HEADER_BYTES = 28;
    private static final int MAX_RECORDS = 1 << 20; // Voxy's state palette limit
    private static final int BUFFER_SIZE = 64 * 1024;
    private final Path path;
    private final long minimumCompactionBytes;
    private final Map<UUID, Record> records = new HashMap<UUID, Record>();
    private FileChannel channel, lockChannel;
    private FileLock writerLock;
    private boolean writable, checked, incompleteTail;
    private long end, liveBytes;

    private static final class Record {

        final long start;
        final int length, crc;

        Record(long start, int length, int crc) {
            this.start = start;
            this.length = length;
            this.crc = crc;
        }
    }

    AppearanceModelFile(Path path) {
        this(path, 32L * 1024 * 1024);
    }

    AppearanceModelFile(Path path, long minimumCompactionBytes) {
        this.path = path;
        this.minimumCompactionBytes = minimumCompactionBytes;
    }

    synchronized byte[] get(UUID key) throws IOException {
        open(false);
        Record record = records.get(key);
        if (record == null) return null;
        byte[] data = new byte[record.length];
        ByteBuffer buffer = ByteBuffer.wrap(data);
        while (buffer.hasRemaining())
            if (channel.read(buffer, record.start + HEADER_BYTES + buffer.position()) < 0) return null;
        return checksum(data) == record.crc ? data : null;
    }

    synchronized void append(Map<UUID, byte[]> batch) throws IOException {
        if (batch.isEmpty()) return;
        open(true);
        // Write one contiguous buffer. Windows can implement gathering writes as a native write per buffer.
        int bytes = 0;
        for (byte[] data : batch.values()) {
            if (data.length == 0 || data.length > ObservedModelStore.MAX_FILE_BYTES)
                throw new IOException("Invalid appearance model length");
            bytes = Math.addExact(bytes, HEADER_BYTES + data.length);
        }
        ByteBuffer buffer = ByteBuffer.allocate(bytes);
        Map<UUID, Record> added = new HashMap<UUID, Record>();
        long next = end;
        for (Map.Entry<UUID, byte[]> entry : batch.entrySet()) {
            UUID key = entry.getKey();
            byte[] data = entry.getValue();
            int crc = checksum(data);
            buffer.putInt(MAGIC)
                .putInt(data.length)
                .putLong(key.getMostSignificantBits())
                .putLong(key.getLeastSignificantBits())
                .putInt(crc)
                .put(data);
            added.put(key, new Record(next, data.length, crc));
            next += HEADER_BYTES + data.length;
        }
        int count = records.size();
        for (UUID key : added.keySet()) if (!records.containsKey(key)) count++;
        if (count > MAX_RECORDS) throw new IOException("Appearance model palette is full");
        // A failed append can be retried at the same offset. No lookup points to an incomplete record.
        if (incompleteTail) channel.truncate(end);
        channel.position(end);
        incompleteTail = true;
        buffer.flip();
        while (buffer.hasRemaining()) channel.write(buffer);
        incompleteTail = false;
        end = next;
        for (Map.Entry<UUID, Record> entry : added.entrySet()) remember(entry.getKey(), entry.getValue());
        if (end - liveBytes > Math.max(minimumCompactionBytes, liveBytes)) try {
            compact();
        } catch (IOException failure) {
            org.apache.logging.log4j.LogManager.getLogger("Roxy")
                .debug("Unable to compact appearance models", failure);
        }
    }

    private void open(boolean write) throws IOException {
        if (channel != null && (!write || writable)) return;
        if (!write && checked) return;
        if (!write && !Files.isRegularFile(path)) {
            checked = true;
            return;
        }
        if (write && writerLock == null) {
            Files.createDirectories(path.getParent());
            // Use a separate lock file so readers can still open the data file on Windows.
            lockChannel = FileChannel.open(
                path.resolveSibling("appearance-models.lock"),
                StandardOpenOption.CREATE,
                StandardOpenOption.WRITE);
            try {
                writerLock = lockChannel.tryLock();
                if (writerLock == null) throw new IOException("Appearance model cache has another writer");
            } finally {
                if (writerLock == null) lockChannel.close();
            }
        }
        if (channel != null) {
            channel.close();
            channel = null;
            checked = false;
        }
        channel = write
            ? FileChannel.open(path, StandardOpenOption.CREATE, StandardOpenOption.READ, StandardOpenOption.WRITE)
            : FileChannel.open(path, StandardOpenOption.READ);
        try {
            scan();
            writable = write;
            checked = true;
        } catch (IOException | RuntimeException error) {
            channel.close();
            channel = null;
            checked = false;
            throw error;
        }
    }

    private void scan() throws IOException {
        records.clear();
        end = liveBytes = 0;
        long size = channel.size();
        channel.position(0);
        // The stream borrows the channel, which remains open for positional reads after the scan.
        DataInputStream in = new DataInputStream(
            new BufferedInputStream(Channels.newInputStream(channel), BUFFER_SIZE));
        byte[] scratch = new byte[BUFFER_SIZE];
        CRC32 crc = new CRC32();
        while (size - end >= HEADER_BYTES) {
            if (in.readInt() != MAGIC) break;
            int length = in.readInt();
            UUID key = new UUID(in.readLong(), in.readLong());
            int expected = in.readInt();
            if (length <= 0 || length > ObservedModelStore.MAX_FILE_BYTES || length > size - end - HEADER_BYTES) break;
            crc.reset();
            for (int left = length; left > 0;) {
                int n = Math.min(left, scratch.length);
                in.readFully(scratch, 0, n);
                crc.update(scratch, 0, n);
                left -= n;
            }
            if ((int) crc.getValue() == expected) {
                if (records.size() == MAX_RECORDS && !records.containsKey(key))
                    throw new IOException("Invalid appearance palette");
                remember(key, new Record(end, length, expected));
            }
            end += HEADER_BYTES + length;
        }
        incompleteTail = end < size;
    }

    private void remember(UUID key, Record record) {
        Record previous = records.put(key, record);
        if (previous != null) liveBytes -= HEADER_BYTES + previous.length;
        liveBytes += HEADER_BYTES + record.length;
    }

    private static int checksum(byte[] data) {
        CRC32 crc = new CRC32();
        crc.update(data);
        return (int) crc.getValue();
    }

    private void compact() throws IOException {
        // Rewrite only when obsolete records exceed both the live data and 32 MiB. Preserve the old log
        // unless the new one can be published atomically; an interrupted copy remains a disposable temp file.
        Path temporary = path.resolveSibling("appearance-models.compacting");
        try {
            try (FileChannel out = FileChannel.open(
                temporary,
                StandardOpenOption.CREATE,
                StandardOpenOption.WRITE,
                StandardOpenOption.TRUNCATE_EXISTING)) {
                for (Record record : records.values()) {
                    long offset = record.start, remaining = HEADER_BYTES + record.length;
                    while (remaining != 0) {
                        long written = channel.transferTo(offset, remaining, out);
                        if (written == 0) throw new IOException("Unable to compact appearance model");
                        offset += written;
                        remaining -= written;
                    }
                }
                out.force(false);
            }
            channel.close();
            channel = null;
            checked = false;
            try {
                Files.move(temporary, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException unsupported) {
                // The original log is still valid on this filesystem.
            }
            open(true);
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    @Override
    public synchronized void close() throws IOException {
        try {
            if (channel != null && writable) channel.force(false);
        } finally {
            try {
                if (channel != null) channel.close();
            } finally {
                if (lockChannel != null) lockChannel.close();
                channel = null;
                writerLock = null;
                writable = false;
                checked = false;
                records.clear();
            }
        }
    }
}
