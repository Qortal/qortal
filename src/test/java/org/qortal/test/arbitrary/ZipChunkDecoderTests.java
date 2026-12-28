package org.qortal.test.arbitrary;

import org.apache.commons.lang3.reflect.FieldUtils;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.qortal.arbitrary.ArbitraryDataFile;
import org.qortal.arbitrary.ArbitraryDataFileChunk;
import org.qortal.arbitrary.ArbitraryDataWriter;
import org.qortal.arbitrary.misc.Service;
import org.qortal.arbitrary.stream.ChunkFiles;
import org.qortal.arbitrary.stream.ZipChunkDecoder;
import org.qortal.arbitrary.stream.ZipDirectory;
import org.qortal.arbitrary.stream.ZipMediaDecoder;
import org.qortal.data.transaction.ArbitraryTransactionData.Compression;
import org.qortal.data.transaction.ArbitraryTransactionData.Method;
import org.qortal.settings.Settings;
import org.qortal.test.common.Common;
import org.qortal.test.common.PublishedVideo;

import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Random;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/** Any part of really published videos that are in the zip as they are, with no other chunks than those that have it. */
public class ZipChunkDecoderTests extends Common {

    private static final int CHUNK_SIZE = ArbitraryDataFile.CHUNK_SIZE;
    private static final long NOW = 1_700_000_000_000L;
    /** What is in the zip before the video. */
    private static final int HEADERS_LENGTH = 53 + 30 + "data/My video.mp4".length();

    @Rule
    public TemporaryFolder folder = new TemporaryFolder();

    private final Random random = new Random(1);
    private String oldDataPath;
    private String oldTempDataPath;

    private byte[] video;
    private SecretKey key;
    private ChunkFiles chunks;
    private int fileStart;
    private final List<Path> chunkPaths = new ArrayList<>();
    private final List<byte[]> chunkBytes = new ArrayList<>();
    private Path file;

    @Before
    public void beforeTest() throws Exception {
        oldDataPath = (String) FieldUtils.readField(Settings.getInstance(), "dataPath", true);
        oldTempDataPath = (String) FieldUtils.readField(Settings.getInstance(), "tempDataPath", true);
        setPaths(folder.newFolder("data").getPath(), folder.newFolder("temp").getPath());
        file = folder.newFile("decoded").toPath();
    }

    @After
    public void afterTest() throws Exception {
        setPaths(oldDataPath, oldTempDataPath);
    }

    private static void setPaths(String dataPath, String tempDataPath) throws IllegalAccessException {
        FieldUtils.writeField(Settings.getInstance(), "dataPath", dataPath, true);
        FieldUtils.writeField(Settings.getInstance(), "tempDataPath", tempDataPath, true);
    }

    @Test
    public void testAnyPositionNeedsOnlyItsChunks() throws Exception {
        publish(2_000_000);
        assertEquals(4, chunks.getCount());
        List<Integer> positions = new ArrayList<>(List.of(0, 1, video.length - 1, video.length - 17));
        for (int chunk = 1; chunk < 4; chunk++) {
            // What has this position in the encrypted zip is 16 bytes earlier in the zip
            int border = chunk * CHUNK_SIZE - 16 - HEADERS_LENGTH;
            for (int difference : new int[] {-17, -16, -1, 0, 1, 15, 16, 17, 1000}) {
                positions.add(border + difference);
            }
        }
        for (int position : positions) {
            int inEncryptedZip = 16 + HEADERS_LENGTH + position;
            int chunk = inEncryptedZip / CHUNK_SIZE;
            // The first block of a chunk is decrypted with the one before it
            boolean isInFirstBlock = chunk > 0 && inEncryptedZip % CHUNK_SIZE < 16;
            assertPosition(position, isInFirstBlock ? List.of(chunk - 1, chunk) : List.of(chunk));
        }
    }

    /** That it needs exactly these chunks. */
    private void assertPosition(int position, List<Integer> needed) throws Exception {
        String message = "Position " + position;
        for (int missing : needed) {
            ZipChunkDecoder decoder = createDecoder();
            for (int i = 0; i < chunks.getCount(); i++) {
                putBack(i);
            }
            Files.delete(chunkPaths.get(missing));
            assertEquals(message, missing, decoder.getNeededChunk(position));
            assertFalse(message, decoder.decode(position, NOW));
            assertEquals(message, 0, decoder.getAvailable(position));
            assertEquals(message, 0, Files.size(file));
        }

        ZipChunkDecoder decoder = createDecoder();
        removeChunks();
        for (int i : needed) {
            putBack(i);
        }
        int chunk = needed.get(needed.size() - 1);
        assertTrue(message, decoder.decode(position, NOW));
        assertEquals(message, chunk, decoder.getNeededChunk(position));
        assertEquals(message, chunks.getCount() - needed.get(0), decoder.getEndChunkCount(position));
        int end = Math.min((chunk + 1) * CHUNK_SIZE - 16 - HEADERS_LENGTH, video.length);
        assertEquals(message, end - position, decoder.getAvailable(position));
        assertWritten(position, end);

        // And nothing else. Without the chunk before it, the first 16 bytes of a chunk aren't there
        int start = Math.max(0, chunk * CHUNK_SIZE - 16 - HEADERS_LENGTH + (needed.size() == 1 && chunk > 0 ? 16 : 0));
        assertEquals(message, end - start, decoder.getAvailable(start));
        assertWritten(start, end);
        assertArrayEquals(message, new byte[start], Arrays.copyOf(Files.readAllBytes(file), start));
        for (int other : new int[] {start - 1, end}) {
            if (other >= 0 && other < video.length) {
                assertEquals(message, 0, decoder.getAvailable(other));
            }
        }
    }

    @Test
    public void testFirstBlockOfAChunkComesLater() throws Exception {
        publish(2_000_000);
        int border = 2 * CHUNK_SIZE - 16 - HEADERS_LENGTH;
        ZipChunkDecoder decoder = createDecoder();
        Files.delete(chunkPaths.get(1));
        assertTrue(decoder.decode(border + 100, NOW));
        assertFalse(decoder.decode(border, NOW));
        assertEquals("What is there stays", CHUNK_SIZE - 16, decoder.getAvailable(border + 16));

        putBack(1);
        assertTrue(decoder.decode(border, NOW));
        assertEquals(CHUNK_SIZE, decoder.getAvailable(border));
        assertWritten(border, border + CHUNK_SIZE);
    }

    @Test
    public void testWaitingForAChunkReadsNothing() throws Exception {
        // A player that has read chunk 1 waits at the first byte of chunk 2, and looks for it ten times a second
        publish(2_000_000);
        int border = 2 * CHUNK_SIZE - 16 - HEADERS_LENGTH;
        chunks = spy(chunks);
        ZipChunkDecoder decoder = createDecoder();
        Files.delete(chunkPaths.get(2));
        assertFalse(decoder.decode(border, NOW));
        verify(chunks, never()).read(anyInt(), anyLong());
        assertFalse(decoder.decodeEnd(border - 1, NOW));
        assertFalse(decoder.decodeEnd(border - 1, NOW));
        verify(chunks, times(1)).read(anyInt(), anyLong());

        putBack(2);
        assertTrue(decoder.decode(border, NOW));
        assertWritten(border, border + CHUNK_SIZE);
    }

    @Test
    public void testEnd() throws Exception {
        // The last chunk has the last bytes of the video and the zip's directory, only a part of the directory, or only the padding
        int directoryLength = 51 + 46 + "data/My video.mp4".length() + 22;
        int border = CHUNK_SIZE * 2 - 16 - HEADERS_LENGTH;
        for (int length = border - directoryLength - 20; length < border + 40; length += 7) {
            publish(length);
            for (int position : new int[] {length - 1, length - 20, length - 1000, 0}) {
                int first = (HEADERS_LENGTH + position) / CHUNK_SIZE;
                ZipChunkDecoder decoder = createDecoder();
                assertEquals(chunks.getCount() - first, decoder.getEndChunkCount(position));

                // Not without the first one of these
                Files.delete(chunkPaths.get(first));
                assertFalse(decoder.decodeEnd(position, NOW));
                removeChunks();
                for (int i = first; i < chunks.getCount(); i++) {
                    putBack(i);
                }
                assertTrue(decoder.decodeEnd(position, NOW));
                assertWritten(position, length);
            }
        }
    }

    @Test
    public void testDamagedChunkIsNeverWritten() throws Exception {
        publish(2_000_000);
        ZipChunkDecoder decoder = createDecoder();
        int border = 2 * CHUNK_SIZE - 16 - HEADERS_LENGTH;
        for (int damaged : new int[] {1, 2}) {
            byte[] bytes = chunkBytes.get(damaged).clone();
            bytes[CHUNK_SIZE - 1] ^= 1;
            Files.write(chunkPaths.get(damaged), bytes);
            long now = System.currentTimeMillis();
            assertFalse(decoder.decode(border, now));
            assertTrue("It may still be written", Files.exists(chunkPaths.get(damaged)));
            assertFalse(decoder.decode(border, now + 60_000));
            assertFalse("Has to be requested again", Files.exists(chunkPaths.get(damaged)));
            assertEquals(0, decoder.getAvailable(border));
            assertEquals(0, Files.size(file));
            putBack(damaged);
        }
        assertTrue(decoder.decode(border, NOW));
        assertWritten(border, border + CHUNK_SIZE);
    }

    @Test
    public void testChunksInAnyOrder() throws Exception {
        for (int i = 0; i < 10; i++) {
            publish(3_000_000 + random.nextInt(CHUNK_SIZE));
            ZipChunkDecoder decoder = createDecoder();
            removeChunks();
            List<Integer> order = new ArrayList<>();
            for (int j = 0; j < chunks.getCount(); j++) {
                order.add(j);
            }
            Collections.shuffle(order, random);
            for (int chunk : order) {
                putBack(chunk);
                for (int j = 0; j < 50; j++) {
                    int position = random.nextInt(video.length);
                    if (decoder.getAvailable(position) > 0 || decoder.decode(position, NOW)) {
                        assertWritten(position, position + (int) decoder.getAvailable(position));
                    }
                }
            }
            assertTrue(decoder.decodeEnd(0, NOW));
            assertWritten(0, video.length);
        }
    }

    private void publish(int length) throws Exception {
        video = PublishedVideo.createMp4(length, 1000, true);
        Path source = Files.createTempDirectory(folder.getRoot().toPath(), "source").resolve("My video.mp4");
        Files.write(source, video);
        ArbitraryDataWriter writer = new ArbitraryDataWriter(source, "alice", Service.VIDEO, "clip", Method.PUT, Compression.ZIP,
                null, null, null, null);
        writer.save();
        ArbitraryDataFile published = writer.getArbitraryDataFile();
        key = new SecretKeySpec(published.getSecret(), "AES");
        chunks = new ChunkFiles(null, published.getChunkHashes(), published.size());
        chunkPaths.clear();
        chunkBytes.clear();
        for (byte[] hash : published.getChunkHashes()) {
            Path path = ArbitraryDataFileChunk.fromHash(hash, null).getFilePath();
            chunkPaths.add(path);
            chunkBytes.add(Files.readAllBytes(path));
        }
        try (ZipMediaDecoder decoder = new ZipMediaDecoder(ZipDirectory.read(chunks, key, NOW), key)) {
            decoder.decode(chunkBytes.get(0), OutputStream.nullOutputStream());
            fileStart = decoder.getFileStart();
        }
        assertEquals(HEADERS_LENGTH, fileStart);
    }

    /** With all chunks there, and nothing written. */
    private ZipChunkDecoder createDecoder() throws Exception {
        for (int i = 0; i < chunks.getCount(); i++) {
            putBack(i);
        }
        Files.write(file, new byte[0]);
        return new ZipChunkDecoder(chunks, key, fileStart, video.length, file);
    }

    private void removeChunks() throws Exception {
        for (Path path : chunkPaths) {
            Files.deleteIfExists(path);
        }
    }

    private void putBack(int index) throws Exception {
        Files.createDirectories(chunkPaths.get(index).getParent());
        Files.write(chunkPaths.get(index), chunkBytes.get(index));
    }

    private void assertWritten(int start, int end) throws Exception {
        assertTrue(end > start);
        byte[] written = Files.readAllBytes(file);
        // The build takes this file later, which has to end where the video does
        assertTrue("The end of the zip was written too", written.length <= video.length);
        assertTrue("Other bytes from " + start + " to " + end, end <= written.length && Arrays.equals(video, start, end, written, start, end));
    }

}
