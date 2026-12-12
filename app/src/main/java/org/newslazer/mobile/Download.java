package org.newslazer.mobile;

import java.io.IOException;
import java.io.OutputStream;
import java.util.zip.CRC32;
import java.util.zip.CheckedOutputStream;

public final class Download {
    private Download() {}

    @FunctionalInterface
    public interface Fetch {
        /** Writes a dot-unstuffed NNTP article body to the supplied stream. */
        void get(String messageId, OutputStream out) throws IOException;
    }

    @FunctionalInterface
    public interface Progress {
        void done(int completed) throws IOException;
    }

    /**
     * Writes one NZB file to a caller-owned staging stream. Publish the result
     * after this method succeeds, since a validation failure may leave partial data.
     */
    public static void run(Nzb.Entry entry, Fetch fetch, OutputStream out, Progress progress)
            throws IOException {
        if (entry.segments.isEmpty()) {
            throw new IOException("The NZB file entry contains no segments.");
        }

        CRC32 fileCrc = new CRC32();
        CheckedOutputStream file = new CheckedOutputStream(out, fileCrc);
        long bytesWritten = 0;
        long fileSize = -1;
        long expectedCrc = -1;
        String filename = null;
        int completed = 0;
        int segmentCount = entry.segments.size();
        for (String messageId : entry.segments) {
            Yenc part = new Yenc(file);
            fetch.get(messageId, part);
            part.finish();

            if (completed == 0) {
                fileSize = part.totalSize();
                filename = part.filename();
            } else if (fileSize != part.totalSize() || !filename.equals(part.filename())) {
                throw new IOException("The downloaded segments describe different files.");
            }

            if (part.begin() - 1 != bytesWritten || part.end() > fileSize) {
                throw new IOException("The downloaded segments have a gap or overlap.");
            }
            bytesWritten = part.end();

            long partFileCrc = part.fileCrc32();
            if (partFileCrc != -1) {
                if (expectedCrc != -1 && expectedCrc != partFileCrc) {
                    throw new IOException("The downloaded segments disagree on the file checksum.");
                }
                expectedCrc = partFileCrc;
            }

            completed++;
            if (completed == segmentCount) {
                if (bytesWritten != fileSize) {
                    throw new IOException("The downloaded file is incomplete.");
                }
                if (expectedCrc != -1 && expectedCrc != fileCrc.getValue()) {
                    throw new IOException("The downloaded file checksum does not match.");
                }
            } else if (bytesWritten == fileSize) {
                throw new IOException("The NZB lists additional segments after the end of the file.");
            }
            progress.done(completed);
        }
    }
}
